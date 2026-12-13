package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.Sha256Digest
import binstaller.config.ToolName

import java.nio.file.Path

/** Whether plan or apply should require a compatible lock file. */
enum LockedApplyMode:
  case Enabled, Disabled

/** Helpers for converting CLI flags into locked-apply mode. */
object LockedApplyMode:
  /** Convert a boolean CLI flag into [[LockedApplyMode]]. */
  def fromFlag(value: Boolean): LockedApplyMode = if value then Enabled else Disabled

/** Validated lock metadata visible to plan renderers. */
final case class LockedApplyProvenance(path: Path, tools: Map[ToolName, LockFileTool]):

  /**
   * Pin each tool that the manifest leaves without a checksum to its locked digest.
   *
   * A tool with its own checksum keeps it. Lock validation already proved the locked digest equal,
   * and the tool's own source says where the value came from.
   */
  private[core] def applyTo(prepared: PreparedPlan): PreparedPlan =
    LockedApplyProvenance.overlayLockedChecksums(prepared, path, lockedDigest)

  private def lockedDigest(toolName: ToolName): Option[Sha256Digest] =
    for
      checksum <- tools.get(toolName).flatMap(_.checksum)
      if checksum.algorithm == ChecksumAlgorithm.Sha256.value
      digest <- Sha256Digest.fromString(checksum.value).toOption
    yield digest

/** Helpers for overlaying validated locked checksums onto a prepared plan. */
object LockedApplyProvenance:

  private[core] def overlayLockedChecksums(
      prepared: PreparedPlan,
      lockPath: Path,
      lookup: ToolName => Option[Sha256Digest]
  ): PreparedPlan = prepared.copy(plan = prepared.plan.copy(tools = prepared.plan.tools.map: tool =>
    if tool.download.checksum.nonEmpty then tool
    else
      lookup(tool.name).fold(tool): digest =>
        val checksum = ResolvedChecksum(
          ChecksumAlgorithm.Sha256,
          digest,
          ResolvedChecksumSource.Locked(lockPath)
        )
        tool.copy(download = tool.download.copy(checksum = Some(checksum)))))

/** Validated lock provenance paired with the parsed SHA-256 digests produced during validation. */
private[core] final case class ValidatedLockApply(
    provenance: LockedApplyProvenance,
    digests: Map[ToolName, Sha256Digest]
):

  def applyTo(prepared: PreparedPlan): PreparedPlan =
    LockedApplyProvenance.overlayLockedChecksums(prepared, provenance.path, digests.get)

/** Expected locked-apply gate failure. */
enum LockedApplyError:
  case LockFile(error: LockFileError)
  case Incompatible(path: Path, message: String)

/** Rendering helpers for locked-apply failures. */
object LockedApplyError:

  /** Render a locked-apply failure into concise user-facing lines. */
  def renderLines(
      error: LockedApplyError,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Vector[String] = error match
    case LockedApplyError.LockFile(lockError) => Vector(LockFileError.render(lockError, redactions))
    case LockedApplyError.Incompatible(path, message) =>
      Vector(RenderSafety.display(s"locked apply refused by $path: $message", redactions))

private[core] object LockedApplyValidator:

  private enum LockedVersion:
    case Concrete(value: String, provenance: Option[UrlProvenance])
    case Dynamic

  private object LockedVersion:

    def parse(toolName: ToolName, tool: LockFileTool): Either[String, LockedVersion] =
      if tool.dynamicSource then
        if tool.resolvedVersion.nonEmpty || tool.versionProvenance.nonEmpty then
          Left(s"tool '$toolName' dynamic lock has unexpected concrete version fields")
        else Right(LockedVersion.Dynamic)
      else
        tool.resolvedVersion match
          case Some(value) => Right(LockedVersion.Concrete(value, tool.versionProvenance))
          case None        => Left(s"tool '$toolName' concrete lock has no resolved version")

  private final case class ValidatedLockedEntry(tool: LockFileTool, version: LockedVersion)

  private final case class LocallyValidatedTool(
      tool: ResolvedTool,
      lockedTool: LockFileTool,
      lockedDigest: Sha256Digest
  )

  def validate(
      prepared: PreparedPlan,
      lockPath: Path,
      lockFileStore: LockFileStore,
      metadataClient: BinaryMetadataClient
  ): Either[LockedApplyError, ValidatedLockApply] =
    val normalized = lockPath.toAbsolutePath.normalize()
    lockFileStore.load(normalized) match
      case Left(error)     => Left(LockedApplyError.LockFile(error))
      case Right(lockFile) => validateLoaded(prepared, normalized, lockFile, metadataClient)

  private def validateLoaded(
      prepared: PreparedPlan,
      path: Path,
      lockFile: LockFile,
      metadataClient: BinaryMetadataClient
  ): Either[LockedApplyError, ValidatedLockApply] =
    validateLockEntries(prepared, lockFile, metadataClient)
      .left.map(LockedApplyError.Incompatible(path, _))
      .map: (entries, digests) =>
        ValidatedLockApply(
          LockedApplyProvenance(path, entries.view.mapValues(_.tool).toMap),
          digests
        )

  private def validateLockEntries(
      prepared: PreparedPlan,
      lockFile: LockFile,
      metadataClient: BinaryMetadataClient
  ): Either[String, (Map[ToolName, ValidatedLockedEntry], Map[ToolName, Sha256Digest])] =
    for
      _       <- checkHeader(prepared, lockFile)
      _       <- checkDuplicateTools(lockFile)
      entries <- parseLockedEntries(lockFile)
      digests <- validateSelectedTools(prepared.plan.tools, entries, metadataClient)
    yield entries -> digests

  private def checkHeader(prepared: PreparedPlan, lockFile: LockFile): Either[String, Unit] =
    schemaProblem(lockFile)
      .orElse(profileProblem(prepared, lockFile))
      .orElse(fingerprintProblem(prepared, lockFile))
      .toLeft(())

  private def schemaProblem(lockFile: LockFile): Option[String] =
    Option.when(lockFile.schemaVersion != LockFile.schemaVersion)(
      s"expected schema version ${LockFile.schemaVersion}, found ${lockFile.schemaVersion}"
    )

  private def profileProblem(prepared: PreparedPlan, lockFile: LockFile): Option[String] =
    Option.when(lockFile.profileName != prepared.profileName)(
      s"expected profile '${prepared.profileName}', found '${lockFile.profileName}'"
    )

  private def fingerprintProblem(prepared: PreparedPlan, lockFile: LockFile): Option[String] =
    Option.when(lockFile.manifestFingerprint != prepared.manifestFingerprint)(
      s"manifest fingerprint changed: expected ${prepared.manifestFingerprint}, " +
        s"found ${lockFile.manifestFingerprint}; rerun `binstaller lock --config <file>`"
    )

  private def checkDuplicateTools(lockFile: LockFile): Either[String, Unit] =
    val duplicates = lockFile.tools.groupBy(_.name).collect:
      case (name, values) if values.size > 1 => name
    duplicates.toVector.map(_.value).sorted.headOption
      .map(name => s"duplicate lock entry for tool '$name'")
      .toLeft(())

  private def parseLockedEntries(
      lockFile: LockFile
  ): Either[String, Map[ToolName, ValidatedLockedEntry]] =
    val builder = Map.newBuilder[ToolName, ValidatedLockedEntry]
    var failure = Option.empty[String]
    val iter    = lockFile.tools.iterator
    while iter.hasNext && failure.isEmpty do
      val tool = iter.next()
      LockedVersion.parse(tool.name, tool) match
        case Right(version) => val _ = builder += (tool.name -> ValidatedLockedEntry(tool, version))
        case Left(message)  => failure = Some(message)
    failure.toLeft(builder.result())

  private def validateSelectedTools(
      tools: Vector[ResolvedTool],
      entries: Map[ToolName, ValidatedLockedEntry],
      metadataClient: BinaryMetadataClient
  ): Either[String, Map[ToolName, Sha256Digest]] =
    for
      // Stage 1: pure local checks for every selected tool before any network GET, so a missing
      // entry or version/URL/checksum mismatch in a later tool fails without downloading earlier
      // multi-hundred-MiB artifacts.
      locallyValidated <- validateSelectedToolsLocally(tools, entries)
      // Stage 2: verify remote download provenance, size, and SHA-256 against the lock file.
      _ <- verifySelectedToolsMetadata(locallyValidated, metadataClient)
    yield locallyValidated.map(item => item.tool.name -> item.lockedDigest).toMap

  private def validateSelectedToolsLocally(
      tools: Vector[ResolvedTool],
      entries: Map[ToolName, ValidatedLockedEntry]
  ): Either[String, Vector[LocallyValidatedTool]] =
    val builder = Vector.newBuilder[LocallyValidatedTool]
    var failure = Option.empty[String]
    val iter    = tools.iterator
    while iter.hasNext && failure.isEmpty do
      val tool = iter.next()
      val step = entries.get(tool.name) match
        case None        => Left(s"missing lock entry for tool '${tool.name}'")
        case Some(entry) => validateToolLocally(tool, entry)
      step match
        case Right(validated) => val _ = builder += validated
        case Left(message)    => failure = Some(message)
    failure.toLeft(builder.result())

  private def validateToolLocally(
      tool: ResolvedTool,
      entry: ValidatedLockedEntry
  ): Either[String, LocallyValidatedTool] =
    for
      lockedChecksum <- requireCompleteProvenance(tool, entry.tool)
      _              <- versionProblem(tool, entry.version).toLeft(())
      lockedDigest   <- parseLockedChecksum(tool, lockedChecksum)
      _              <- checksumMatchProblem(tool, lockedChecksum, lockedDigest).toLeft(())
      _              <- downloadUrlProblem(tool, entry.tool).toLeft(())
    yield LocallyValidatedTool(tool, entry.tool, lockedDigest)

  private def verifySelectedToolsMetadata(
      validatedTools: Vector[LocallyValidatedTool],
      metadataClient: BinaryMetadataClient
  ): Either[String, Unit] = validatedTools.iterator
    .map: item =>
      downloadMetadataProblem(item.tool, item.lockedTool, item.lockedDigest, metadataClient)
    .collectFirst:
      case Left(message) => message
    .toLeft(())

  private def requireCompleteProvenance(
      tool: ResolvedTool,
      lockedTool: LockFileTool
  ): Either[String, LockFileChecksum] =
    if lockedTool.downloadProvenance.initialUrl.trim.isEmpty ||
      lockedTool.downloadProvenance.finalUrl.trim.isEmpty
    then Left(s"tool '${tool.name}' has incomplete download provenance")
    else
      lockedTool.checksum.toRight(
        s"tool '${tool.name}' has no locked sha256 digest; regenerate the lock file"
      )

  private def versionProblem(tool: ResolvedTool, lockedVersion: LockedVersion): Option[String] =
    (tool.version, lockedVersion) match
      case (
            ResolvedVersion.Concrete(value, provenance),
            LockedVersion.Concrete(lockedValue, lockedProvenance)
          ) =>
        if lockedValue != value then
          Some(
            s"tool '${tool.name}' version changed: lock has '$lockedValue', resolved '$value'"
          )
        else provenanceProblem(tool, provenance, lockedProvenance)
      case (ResolvedVersion.DynamicLatestUrl(_), LockedVersion.Dynamic) => None
      case (ResolvedVersion.Concrete(value, _), LockedVersion.Dynamic)  =>
        Some(s"tool '${tool.name}' is missing locked resolved version '$value'")
      case (ResolvedVersion.DynamicLatestUrl(_), _: LockedVersion.Concrete) => Some(
          s"tool '${tool.name}' lock is not marked as a dynamic source"
        )

  private def provenanceProblem(
      tool: ResolvedTool,
      provenance: Option[UrlProvenance],
      lockedProvenance: Option[UrlProvenance]
  ): Option[String] = (provenance, lockedProvenance) match
    case (Some(current), Some(locked))
        if current.withoutRedirectQueries != locked.withoutRedirectQueries =>
      Some(s"tool '${tool.name}' version provenance changed")
    case (Some(_), None) => Some(s"tool '${tool.name}' is missing locked version provenance")
    case (None, Some(_)) => Some(s"tool '${tool.name}' lock has unexpected version provenance")
    case _               => None

  // Checked for every tool, not only for tools without a manifest checksum as it once was: a
  // malformed locked digest is a corrupt lock file whichever way the manifest is written, and
  // parsing it once here lets every later comparison work on the typed Sha256Digest directly.
  private def parseLockedChecksum(
      tool: ResolvedTool,
      actual: LockFileChecksum
  ): Either[String, Sha256Digest] =
    if actual.algorithm != ChecksumAlgorithm.Sha256.value then
      Left(s"tool '${tool.name}' has invalid locked checksum ${render(actual)}")
    else
      Sha256Digest.fromString(actual.value).left.map(_ =>
        s"tool '${tool.name}' has invalid locked checksum ${render(actual)}"
      )

  private def checksumMatchProblem(
      tool: ResolvedTool,
      actual: LockFileChecksum,
      lockedDigest: Sha256Digest
  ): Option[String] = tool.download.checksum.flatMap: expected =>
    val expectedChecksum = LockFileChecksum.fromResolved(expected)
    Option.when(expected.algorithm.value != actual.algorithm || expected.value != lockedDigest)(
      s"tool '${tool.name}' checksum changed: lock has ${render(actual)}, " +
        s"manifest has ${render(expectedChecksum)}"
    )

  private def downloadUrlProblem(tool: ResolvedTool, lockedTool: LockFileTool): Option[String] =
    Option.when(lockedTool.downloadProvenance.initialUrl != tool.download.url)(
      s"tool '${tool.name}' download URL changed: lock has " +
        s"'${lockedTool.downloadProvenance.initialUrl}', resolved '${tool.download.url}'"
    )

  private def downloadMetadataProblem(
      tool: ResolvedTool,
      lockedTool: LockFileTool,
      lockedDigest: Sha256Digest,
      metadataClient: BinaryMetadataClient
  ): Either[String, Unit] = metadataClient.metadata(tool.download.url) match
    case Left(error) => Left(
        s"tool '${tool.name}' download metadata could not be verified for " +
          s"${tool.download.url}: ${error.message}${UrlProvenance.redirectSuffix(error.provenance)}"
      )
    case Right(metadata) => provenanceDriftProblem(tool, lockedTool, metadata)
        .orElse(sizeDriftProblem(tool, lockedTool, metadata))
        .orElse(digestDriftProblem(tool, lockedTool, lockedDigest, metadata))
        .toLeft(())

  private def provenanceDriftProblem(
      tool: ResolvedTool,
      lockedTool: LockFileTool,
      metadata: BinaryMetadata
  ): Option[String] =
    val locked  = lockedTool.downloadProvenance.withoutRedirectQueries
    val current = metadata.provenance.withoutRedirectQueries
    Option.when(current != locked)(
      s"tool '${tool.name}' download provenance changed: lock final URL " +
        s"'${locked.finalUrl}', current final URL '${current.finalUrl}'"
    )

  private def sizeDriftProblem(
      tool: ResolvedTool,
      lockedTool: LockFileTool,
      metadata: BinaryMetadata
  ): Option[String] = (lockedTool.sizeBytes, metadata.sizeBytes) match
    case (Some(expected), Some(actual)) if expected != actual =>
      Some(s"tool '${tool.name}' size changed: lock has $expected bytes, current is $actual bytes")
    case _ => None

  private def digestDriftProblem(
      tool: ResolvedTool,
      lockedTool: LockFileTool,
      lockedDigest: Sha256Digest,
      metadata: BinaryMetadata
  ): Option[String] = metadata.sha256 match
    case Some(actual) if lockedDigest != actual =>
      val renderedExpected = lockedTool.checksum.map(_.value).getOrElse(lockedDigest.value)
      Some(
        s"tool '${tool.name}' sha256 changed: lock has $renderedExpected, " +
          s"current GET has ${actual.value}"
      )
    case None => Some(s"tool '${tool.name}' metadata verification returned no sha256")
    case _    => None

  private def render(checksum: LockFileChecksum): String =
    s"${checksum.algorithm} ${checksum.value}"
