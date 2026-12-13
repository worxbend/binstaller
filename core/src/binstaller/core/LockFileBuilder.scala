package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest
import binstaller.config.ToolName

import scala.util.control.NonFatal

private[core] final case class LockBuildError(toolName: ToolName, message: String)

private[core] object LockFileBuilder:

  def inspectMetadata(
      metadataClient: BinaryMetadataClient,
      url: String
  ): Either[BinaryMetadataError, BinaryMetadata] =
    try metadataClient.metadata(url)
    catch case NonFatal(error) => Left(BinaryMetadataError(url, Diagnostics.describe(error)))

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
    case None => Right(LockFileChecksum.inspected("sha256", actual.value))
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
