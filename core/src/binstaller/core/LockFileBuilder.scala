package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest
import binstaller.config.ToolName

import java.nio.file.InvalidPathException
import java.nio.file.Path

private[core] final case class LockBuildError(toolName: ToolName, message: String)

private[core] object LockFileBuilder:

  def validateOutputPath(path: Path): Either[LockCommandError.InvalidPath, Path] =
    if path == null then Left(LockCommandError.InvalidPath("<null>", "path must not be null"))
    else
      val normalized = path.toAbsolutePath.normalize()
      if PersistedJson.namesFilePath(path, normalized) then Right(normalized)
      else Left(LockCommandError.InvalidPath(path.toString, PersistedJson.pathMustNameFileMessage))

  def parseOutputPath(rawPath: String): Either[LockCommandError.InvalidPath, Path] =
    if rawPath == null then Left(LockCommandError.InvalidPath("<null>", "path must not be null"))
    else if rawPath.isEmpty then
      Left(LockCommandError.InvalidPath(rawPath, PersistedJson.pathMustNameFileMessage))
    else
      val parsed: Either[LockCommandError.InvalidPath, Path] =
        try Right(Path.of(rawPath))
        catch
          case error: InvalidPathException =>
            Left(LockCommandError.InvalidPath(rawPath, Diagnostics.describe(error)))
      parsed.flatMap(validateOutputPath)

  def writeLock(
      prepared: PreparedPlan,
      normalizedPath: Path,
      metadataClient: BinaryMetadataClient,
      lockFileStore: LockFileStore
  ): Either[LockCommandError, LockReport] = build(prepared, metadataClient)
    .left
    .map(error => LockCommandError.InspectionFailed(error.toolName, error.message))
    .flatMap: lockFile =>
      // Absent or unreadable, the old file has nothing to keep and is replaced, as it always was.
      val existing = LockFileStoreOps.load(lockFileStore, normalizedPath).toOption
      val merged   = LockFileMerge.merge(lockFile, existing, prepared.profile.spec.plan)
      LockFileStoreOps
        .save(lockFileStore, normalizedPath, merged.lockFile)
        .left
        .map(LockCommandError.SaveFailed.apply)
        .map(_ => LockReport(normalizedPath, merged.lockFile, merged.keptEntries))

  def inspectMetadata(
      metadataClient: BinaryMetadataClient,
      url: String
  ): Either[BinaryMetadataError, BinaryMetadata] = PortBoundary
    .invoke("binary metadata client", "metadata", BinaryMetadataError(url, _))(
      metadataClient.metadata(url)
    )
    .left.map(normalizeMetadataError(url, _))
    .flatMap(validateMetadata(url, _))

  private def normalizeMetadataError(
      url: String,
      error: BinaryMetadataError
  ): BinaryMetadataError = BinaryMetadataError(
    url = if error.url == null then url else error.url,
    message =
      if error.message == null then "binary metadata client returned null error message"
      else error.message,
    provenance = PortBoundary.normalizeOptionalProvenance(error.provenance)
  )

  private def validateMetadata(
      url: String,
      metadata: BinaryMetadata
  ): Either[BinaryMetadataError, BinaryMetadata] =
    val problem =
      if metadata.provenance == null then Some("binary metadata client returned null provenance")
      else if !PortBoundary.isValidProvenance(metadata.provenance) then
        Some("binary metadata client returned invalid provenance")
      else
        optionProblem(metadata.sizeBytes, "sizeBytes")
          .orElse(optionProblem(metadata.sha256, "sha256"))
    problem.map(BinaryMetadataError(url, _)).toLeft(metadata)

  private def optionProblem(value: Option[?], fieldName: String): Option[String] = value match
    case null       => Some(s"binary metadata client returned null $fieldName")
    case Some(null) => Some(s"binary metadata client returned null $fieldName value")
    case _          => None

  def build(
      prepared: PreparedPlan,
      metadataClient: BinaryMetadataClient
  ): Either[LockBuildError, LockFile] = prepared.plan.tools.foldLeft(
    Right(Vector.empty): Either[LockBuildError, Vector[LockFileTool]]
  ): (collected, tool) =>
    collected.flatMap(tools => toolEntry(tool, metadataClient).map(tools :+ _))
  .map: tools =>
    LockFile(
      LockFile.schemaVersion,
      prepared.profileName,
      prepared.manifestFingerprint,
      tools
    )

  private def toolEntry(
      tool: ResolvedTool,
      metadataClient: BinaryMetadataClient
  ): Either[LockBuildError, LockFileTool] = inspectMetadata(metadataClient, tool.download.url)
    .left
    .map(error =>
      LockBuildError(
        tool.name,
        s"${error.message}${UrlProvenance.redirectSuffix(error.provenance)}"
      )
    )
    .flatMap: metadata =>
      metadata.sha256
        .toRight(LockBuildError(tool.name, "artifact inspection returned no sha256 digest"))
        .flatMap: digest =>
          verifiedChecksum(tool, digest).map: checksum =>
            val (resolvedVersion, versionProvenance, dynamicSource) = versionFields(tool.version)
            LockFileTool(
              name = tool.name,
              resolvedVersion = resolvedVersion,
              versionProvenance = versionProvenance.map(_.withoutRedirectQueries),
              downloadProvenance = metadata.provenance.withoutRedirectQueries,
              sizeBytes = metadata.sizeBytes,
              checksum = Some(checksum),
              dynamicSource = dynamicSource
            )

  private def verifiedChecksum(
      tool: ResolvedTool,
      actual: Sha256Digest
  ): Either[LockBuildError, LockFileChecksum] = tool.download.checksum match
    case None => Right(LockFileChecksum.inspected(ChecksumAlgorithm.Sha256.value, actual.value))
    case Some(configured) if configured.value == actual =>
      Right(LockFileChecksum.fromResolved(configured))
    case Some(configured) => Left(LockBuildError(
        tool.name,
        s"artifact sha256 ${actual.value} does not match declared sha256 ${configured.value}"
      ))

  private def versionFields(
      version: ResolvedVersion
  ): (Option[String], Option[UrlProvenance], Boolean) = version match
    case ResolvedVersion.Concrete(value, provenance) => (Some(value), provenance, false)
    case ResolvedVersion.DynamicLatestUrl(_)         => (None, None, true)
