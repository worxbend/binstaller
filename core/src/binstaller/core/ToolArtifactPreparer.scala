package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest
import binstaller.config.ToolName

import java.nio.file.Path
import scala.util.control.NonFatal

private[core] trait ToolPreparationTracker:
  def onDownloadStarted(toolName: ToolName): Unit
  def onDownloadFinished(toolName: ToolName): Unit
  def onStageCreated(stagedInstall: StagedInstall): Unit

private[core] object ToolPreparationTracker:

  val noop: ToolPreparationTracker = new ToolPreparationTracker:
    def onDownloadStarted(toolName: ToolName): Unit        = ()
    def onDownloadFinished(toolName: ToolName): Unit       = ()
    def onStageCreated(stagedInstall: StagedInstall): Unit = ()

private[core] final case class ToolPrepareOptions(
    appsDir: String,
    verboseOutput: VerboseOutput,
    redactions: SensitiveValueRedactions,
    eventContext: InstallerEventContext,
    forceInstalled: ForceInstalled,
    tracker: ToolPreparationTracker = ToolPreparationTracker.noop
)

private[core] enum PreparedToolResult:

  def tool: ResolvedTool
  def verboseLines: Vector[String]

  case Ready(
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      download: UrlProvenance,
      verboseLines: Vector[String]
  )

  case Skipped(
      tool: ResolvedTool,
      reason: String,
      verboseLines: Vector[String]
  )

  case Failed(
      tool: ResolvedTool,
      error: ToolInstallError,
      verboseLines: Vector[String]
  )

/**
 * Parallelizable preparation phase: downloads artifacts, verifies checksums, evaluates
 * post-download skips, stages binaries/archives, verifies staged executables, applies POSIX modes,
 * and writes installed metadata without touching live install targets or privileged ports.
 */
private[core] final class ToolArtifactPreparer(
    downloadClient: BinaryDownloadClient,
    fileSystem: InstallFileSystem
):

  private enum PreparedArtifact:
    case Staged(stagedInstall: StagedInstall, provenance: UrlProvenance)
    case Skipped(reason: String)

  def discardOwnedStage(stagedInstall: StagedInstall): Unit =
    InstallStageSupport.discardOwnedStage(fileSystem, stagedInstall)

  def downloadAndStage(
      tool: ResolvedTool,
      options: ToolPrepareOptions
  ): Either[ToolInstallError, (StagedInstall, UrlProvenance)] = downloadAndVerify(tool, options):
    artifact =>
      stageAndPrepare(tool, artifact, options).map(_ -> artifact.provenance)

  def prepareTool(
      tool: ResolvedTool,
      options: ToolPrepareOptions
  ): PreparedToolResult =
    val verbose = ApplyEventAdapter.verboseLines(tool, options.verboseOutput, options.redactions)
    // Nonfatal per-tool failures remain data for continue-on-error and ordered reporting.
    // Cancellation escapes to the enclosing scope, which owns every staged install.
    try
      verbose.foreach(line =>
        options.eventContext.emit(InstallerEvent.LogLine(Some(tool.name), line, _))
      )
      options.eventContext.emit(InstallerEvent.ToolStarted(
        tool.name,
        InstallerPhase.Downloading,
        _
      ))
      prepareDownloadedBinaryOrArchive(tool, options) match
        case Right(PreparedArtifact.Staged(stagedInstall, provenance)) =>
          PreparedToolResult.Ready(tool, stagedInstall, provenance, verbose)
        case Right(PreparedArtifact.Skipped(reason)) =>
          PreparedToolResult.Skipped(tool, reason, verbose)
        case Left(error) => PreparedToolResult.Failed(tool, error, verbose)
    catch
      case NonFatal(error) =>
        val message = Diagnostics.describe(error)
        PreparedToolResult.Failed(
          tool,
          ToolInstallError.StagingFailed(tool.name, message),
          verbose
        )

  private def prepareDownloadedBinaryOrArchive(
      tool: ResolvedTool,
      options: ToolPrepareOptions
  ): Either[ToolInstallError, PreparedArtifact] = downloadAndVerify(tool, options): artifact =>
    if shouldSkipPostDownload(tool, artifact.sha256, options) then
      Right(PreparedArtifact.Skipped(ApplyEventAdapter.alreadyInstalledReason(tool)))
    else
      stageAndPrepare(tool, artifact, options)
        .map(staged => PreparedArtifact.Staged(staged, artifact.provenance))

  private def downloadAndVerify[A](
      tool: ResolvedTool,
      options: ToolPrepareOptions
  )(onVerified: BinaryDownloadArtifact => Either[ToolInstallError, A])
      : Either[ToolInstallError, A] = download(tool, options).flatMap: artifact =>
    // The downloaded temp file must be deleted on every exit, including a throw out of staging or
    // out of an event observer. prepareTool deliberately catches NonFatal and turns such a throw
    // into a Failed result, so without `finally` the throw would skip the discard and silently
    // leave behind a file of up to the download size cap.
    try
      // Integrity is checked before staging/replacement so a bad artifact cannot overwrite a
      // previously working install.
      InstallStageSupport
        .withPhase(tool, InstallerPhase.VerifyingChecksum, options.eventContext)(
          verifyChecksum(tool, artifact.sha256, options.redactions)
        )
        .flatMap(_ => onVerified(artifact))
    finally artifact.discard()

  private def shouldSkipPostDownload(
      tool: ResolvedTool,
      artifactSha256: Sha256Digest,
      options: ToolPrepareOptions
  ): Boolean = options.forceInstalled == ForceInstalled.Disabled &&
    tool.version.isDynamicLatestUrl &&
    tool.download.checksum.isEmpty &&
    InstalledToolProbe.isPostDownloadUpToDate(
      tool,
      artifactSha256,
      fileSystem,
      appsDir = Some(Path.of(options.appsDir))
    )

  private def stageAndPrepare(
      tool: ResolvedTool,
      artifact: BinaryDownloadArtifact,
      options: ToolPrepareOptions
  ): Either[ToolInstallError, StagedInstall] = InstallStageSupport
    .withPhase(tool, InstallerPhase.Staging, options.eventContext)(
      stage(options.appsDir, tool, artifact.path)
    )
    .flatMap: staged =>
      options.tracker.onStageCreated(staged)
      var prepared = false
      try
        val result =
          for
            _ <- prepareStagedInstall(tool, staged, options.eventContext)
            _ <- writeMetadata(tool, staged, artifact.sha256)
          yield staged
        prepared = result.isRight
        result
      finally
        // Covers both Left results and abrupt/cancellation exits during executable verification,
        // mode application, or metadata hashing/writing (including on the synchronous path).
        if !prepared then discardOwnedStage(staged)

  private def writeMetadata(
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      artifactSha256: Sha256Digest
  ): Either[ToolInstallError, Unit] =
    val onFailure   = ToolInstallError.StagingFailed(tool.name, _)
    val installSpec = InstallSpecFingerprint.of(tool)
    InstallStageSupport
      .isolateFileSystemValue(
        valueLabel = "installed metadata",
        onFailure = onFailure,
        mapError = (error: InstallFileSystemError.StagingFailed) =>
          onFailure(InstallStageSupport.nonNullFileSystemMessage(error.message))
      )(
        // Named: both digests share one type, and swapping them would silently break every skip.
        fileSystem.writeInstalledMetadata(
          stagedInstall,
          ResolvedVersion.render(tool.version),
          artifactSha256 = artifactSha256,
          installSpecSha256 = installSpec
        )
      )
      .map(_ => ())

  private def prepareStagedInstall(
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      eventContext: InstallerEventContext
  ): Either[ToolInstallError, Unit] =
    for
      _ <- InstallStageSupport.withPhase(tool, InstallerPhase.VerifyingExecutables, eventContext)(
        InstallStageSupport.verifyExecutablesUnder(tool, stagedInstall.stagingDir, fileSystem)
      )
      _ <- InstallStageSupport.withPhase(tool, InstallerPhase.ApplyingModes, eventContext)(
        applyModes(tool, stagedInstall)
      )
    yield ()

  private def download(
      tool: ResolvedTool,
      options: ToolPrepareOptions
  ): Either[ToolInstallError, BinaryDownloadArtifact] =
    val progressObserver =
      ApplyEventAdapter.downloadProgressObserver(tool, options.eventContext, options.redactions)
    options.tracker.onDownloadStarted(tool.name)
    val raw = PortBoundary.invoke(
      "download client",
      "artifact",
      BinaryDownloadError(tool.download.url, _)
    )(downloadClient.downloadArtifactWithProvenance(tool.download.url, progressObserver))
    // Mark finished before emitting DownloadFailed so an interruption while reporting a failed
    // sibling download cannot also emit a spurious onDownloadCancelled for the same tool.
    // Fatal interruption/cancellation during the download itself escapes above, keeping the tool
    // tracked as active so OrderedToolPreparer emits onDownloadCancelled exclusively for genuinely
    // in-flight downloads.
    options.tracker.onDownloadFinished(tool.name)
    val normalized = raw.left
      .map(normalizeDownloadError(tool.download.url, _))
      .flatMap(validateDownloadArtifact(tool.download.url, _))
    normalized.left.map: error =>
      val safeUrl     = RenderSafety.display(error.url, options.redactions)
      val safeMessage = RenderSafety.display(error.message, options.redactions)
      options.eventContext.emitDownloadFailed(tool.name, safeUrl, safeMessage)
      ToolInstallError.DownloadFailed(
        tool.name,
        safeUrl,
        safeMessage,
        error.provenance
      )

  private def normalizeDownloadError(
      url: String,
      error: BinaryDownloadError
  ): BinaryDownloadError = BinaryDownloadError(
    url = Option(error.url).getOrElse(url),
    message = Option(error.message).getOrElse("download client returned null error message"),
    provenance = PortBoundary.normalizeOptionalProvenance(error.provenance)
  )

  private def validateDownloadArtifact(
      url: String,
      artifact: BinaryDownloadArtifact
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    val problem =
      if artifact.path == null then Some("download client returned null artifact path")
      else if artifact.sha256 == null then Some("download client returned null sha256")
      else if artifact.provenance == null then Some("download client returned null provenance")
      else if !PortBoundary.isValidProvenance(artifact.provenance) then
        Some("download client returned invalid provenance")
      else None
    problem match
      case Some(message) =>
        artifact.discard()
        Left(BinaryDownloadError(url, message))
      case None => Right(artifact)

  private def verifyChecksum(
      tool: ResolvedTool,
      actual: Sha256Digest,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, Unit] = tool.download.checksum match
    case None           => Right(())
    case Some(checksum) => checksum.algorithm match
        case ChecksumAlgorithm.Sha256 =>
          if actual == checksum.value then Right(())
          else
            Left(ToolInstallError.ChecksumMismatch(
              tool.name,
              checksum.value.value,
              actual.value,
              ResolvedChecksum.sourceDescription(checksum, redactions),
              ResolvedChecksum.mismatchSuggestion(checksum)
            ))

  private def stage(
      appsDir: String,
      tool: ResolvedTool,
      artifact: Path
  ): Either[ToolInstallError, StagedInstall] = InstallStageSupport
    .rejectIntermediateSymlinkUnderAppsDir(appsDir, tool, fileSystem)(
      ToolInstallError.StagingFailed(tool.name, _)
    )
    .flatMap: _ =>
      tool.download.archive match
        case Some(archive) => stageArchive(tool, archive, artifact)
        case None          => stageDirectBinary(tool, artifact)

  private def stageArchive(
      tool: ResolvedTool,
      archive: ResolvedArchive,
      artifact: Path
  ): Either[ToolInstallError, StagedInstall] = InstallStageSupport.isolateFileSystemStage(
    ToolInstallError.ArchiveExtractionFailed(tool.name, _)
  ):
    fileSystem.stageArchiveFromFile(
      Path.of(tool.installDir),
      tool.createDirectories,
      archive,
      artifact
    )

  private def stageDirectBinary(
      tool: ResolvedTool,
      artifact: Path
  ): Either[ToolInstallError, StagedInstall] = tool.executables.headOption match
    case None                  => Left(ToolInstallError.MissingExecutable(tool.name, "<none>"))
    case Some(firstExecutable) =>
      InstallStageSupport.isolateFileSystemStage(ToolInstallError.StagingFailed(tool.name, _)):
        fileSystem.stageDirectBinaryFromFile(
          Path.of(tool.installDir),
          tool.createDirectories,
          firstExecutable.path,
          artifact
        )

  private def applyModes(
      tool: ResolvedTool,
      stagedInstall: StagedInstall
  ): Either[ToolInstallError, Unit] =
    val modes = tool.executables.map: executable =>
      ExecutableModeRequest(executable.path, ExecutableInstallMode.fromConfig(executable.mode))

    InstallStageSupport.isolateFileSystemUnit(
      onFailure = ToolInstallError.StagingFailed(tool.name, _),
      mapError = (error: InstallFileSystemError.ModeApplicationFailed) =>
        ToolInstallError.ModeApplicationFailed(
          tool.name,
          Option(error.path).getOrElse("<unknown>"),
          Option(error.mode).getOrElse("<unknown>"),
          InstallStageSupport.nonNullFileSystemMessage(error.message)
        )
    )(fileSystem.applyExecutableModes(stagedInstall, modes))
