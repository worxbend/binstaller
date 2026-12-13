package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.nio.file.Path
import java.time.Duration
import ox.Ox

private[core] final case class ApplyRunContext(
    policy: ResolvedPolicy,
    redactions: SensitiveValueRedactions,
    verboseOutput: VerboseOutput,
    eventContext: InstallerEventContext,
    applyParallelism: ApplyParallelism,
    forceInstalled: ForceInstalled,
    stateFilePath: Option[String],
    terminalObserver: TerminalToolResult => Either[String, Unit],
    onVerifiedSkip: ResolvedTool => Unit
):
  def withSerializedEvents(using Ox): ApplyRunContext = copy(eventContext = eventContext.serialized)

private[core] final case class RecordedToolSkip(
    line: String,
    transition: VersionTransition
)

private[core] object ApplyEventAdapter:

  def alreadyInstalledReason(tool: ResolvedTool): String =
    s"already installed (${ResolvedVersion.render(tool.version)}, checksum unchanged)"

  def recordSkippedTool(
      tool: ResolvedTool,
      rawReason: String,
      fileSystem: InstallFileSystem,
      redactions: SensitiveValueRedactions,
      stateFilePath: Option[String],
      eventContext: InstallerEventContext
  ): RecordedToolSkip =
    val reason = RenderSafety.display(rawReason, redactions)
    eventContext.emit(InstallerEvent.ToolSkipped(tool.name, reason, stateFilePath, _))
    val line       = RenderSafety.display(s"skipped ${tool.name}: $reason", redactions)
    val transition = VersionTransition.skipped(tool, fileSystem, redactions)
    RecordedToolSkip(line, transition)

  def verboseLines(
      tool: ResolvedTool,
      verboseOutput: VerboseOutput,
      redactions: SensitiveValueRedactions
  ): Vector[String] = verboseOutput match
    case VerboseOutput.Disabled => Vector.empty
    case VerboseOutput.Enabled  =>
      val downloadLine   = s"verbose ${tool.name}: download ${tool.download.url}"
      val extractionLine = tool.download.archive match
        case Some(archive) => Some(
            s"verbose ${tool.name}: extract ${archive.original.archiveType.value} ${tool.download.filename}"
          )
        case None => None
      RenderSafety.displayLines(Vector(downloadLine) ++ extractionLine.toVector, redactions)

  def terminalResult(
      result: Either[ToolInstallError, TerminalToolResult.Completed],
      redactions: SensitiveValueRedactions
  ): TerminalToolResult = result.fold(
    error =>
      TerminalToolResult.Failed(
        error.toolName,
        ToolInstallError.render(error, redactions)
      ),
    identity
  )

  def toolResultEvent(
      result: TerminalToolResult,
      redactions: SensitiveValueRedactions
  )(elapsedTime: Duration): InstallerEvent = result match
    case TerminalToolResult.Completed(toolName, installDir, _) => InstallerEvent.ToolResult(
        toolName,
        ToolResultStatus.Completed,
        Some(RenderSafety.display(installDir, redactions)),
        None,
        elapsedTime
      )
    case TerminalToolResult.Failed(toolName, message) => InstallerEvent.ToolResult(
        toolName,
        ToolResultStatus.Failed,
        None,
        Some(rootCauseSummary(message)),
        elapsedTime
      )

  def transitionForOutcome(
      tool: ResolvedTool,
      previousVersion: Option[String],
      outcome: Either[ToolInstallError, TerminalToolResult.Completed],
      redactions: SensitiveValueRedactions
  ): VersionTransition =
    val targetVersion = VersionTransition.targetVersion(tool, redactions)
    outcome match
      case Right(_) => VersionTransition.forCompleted(tool.name, previousVersion, targetVersion)
      case Left(_)  => VersionTransition(
          tool.name,
          previousVersion,
          targetVersion,
          VersionTransitionOutcome.Failed
        )

  def downloadProgressObserver(
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): BinaryDownloadProgressObserver =
    val version = Some(VersionTransition.targetVersion(tool, redactions))
    new BinaryDownloadProgressObserver:
      def onProgress(progress: BinaryDownloadProgress): Unit =
        val (url, downloadedBytes, totalBytes, status) = progressSnapshot(progress)
        eventContext.emit(elapsedTime =>
          InstallerEvent.DownloadProgress(
            tool.name,
            RenderSafety.display(url, redactions),
            downloadedBytes,
            totalBytes,
            status,
            elapsedTime,
            version
          )
        )

  /** The one thing that actually differs between the three download progress stages. */
  private def progressSnapshot(
      progress: BinaryDownloadProgress
  ): (String, Long, Option[Long], DownloadProgressStatus) = progress match
    case BinaryDownloadProgress.Started(url, totalBytes) =>
      (url, 0L, totalBytes, DownloadProgressStatus.Started)
    case BinaryDownloadProgress.Advanced(url, downloadedBytes, totalBytes) =>
      (url, downloadedBytes, totalBytes, DownloadProgressStatus.Advanced)
    case BinaryDownloadProgress.Finished(url, downloadedBytes, totalBytes) =>
      (url, downloadedBytes, totalBytes, DownloadProgressStatus.Finished)

  private def rootCauseSummary(message: String): String =
    message.linesIterator.nextOption().getOrElse(message)

private[core] final class ToolInstallPipeline(
    downloadClient: BinaryDownloadClient,
    fileSystem: InstallFileSystem,
    commandExecutor: CommandExecutor,
    sudoCredentials: SudoCredentialProvider
):

  def discardOwnedStage(stagedInstall: StagedInstall): Unit =
    try fileSystem.discardStaged(stagedInstall)
    catch case scala.util.control.NonFatal(_) => ()

  // The synchronous path is exactly the parallel prepare + finalize pipeline run inline: prepare
  // downloads/verifies/stages (and discards the artifact + staging on its own failure), then
  // completePreparedTool replaces/verifies/links. Composing them keeps the two paths in lockstep.
  def installSynchronously(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    downloadAndVerify(tool, eventContext, redactions): artifact =>
      stageAndPrepare(tool, artifact, eventContext, _ => ()).map(_ -> artifact.provenance)
    .flatMap:
      case (staged, provenance) =>
        try completePreparedTool(policy, tool, staged, provenance, eventContext, redactions)
        finally discardOwnedStage(staged)

  def prepareTool(
      tool: ResolvedTool,
      context: ApplyRunContext,
      ownStage: StagedInstall => Unit
  ): PreparedToolResult =
    val verbose = ApplyEventAdapter.verboseLines(tool, context.verboseOutput, context.redactions)
    // Nonfatal per-tool failures remain data for continue-on-error and ordered reporting.
    // Cancellation escapes to the enclosing scope, which owns every staged install.
    try
      verbose.foreach(line =>
        context.eventContext.emit(InstallerEvent.LogLine(Some(tool.name), line, _))
      )
      context.eventContext.emit(InstallerEvent.ToolStarted(
        tool.name,
        InstallerPhase.Downloading,
        _
      ))
      prepareDownloadedBinaryOrArchive(tool, context, ownStage) match
        case Right(PreparedArtifact.Staged(stagedInstall, provenance)) =>
          PreparedToolResult.Ready(tool, stagedInstall, provenance, verbose)
        case Right(PreparedArtifact.Skipped(reason)) =>
          PreparedToolResult.Skipped(tool, reason, verbose)
        case Left(error) => PreparedToolResult.Failed(tool, error, verbose)
    catch
      case scala.util.control.NonFatal(error) =>
        val message = Diagnostics.describe(error)
        PreparedToolResult.Failed(
          tool,
          ToolInstallError.StagingFailed(tool.name, message),
          verbose
        )

  def completePreparedTool(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      download: UrlProvenance,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    for
      _ <-
        withPhase(tool, InstallerPhase.ReplacingInstall, eventContext)(replace(tool, stagedInstall))
      _ <- withPhase(tool, InstallerPhase.VerifyingExecutables, eventContext)(
        verifyExecutablesUnder(tool, Path.of(tool.installDir))
      )
      _ <- withPhase(tool, InstallerPhase.CreatingSymlinks, eventContext)(
        SymlinkInstaller.create(
          policy,
          tool,
          commandExecutor,
          sudoCredentials,
          fileSystem,
          redactions
        )
      )
    yield TerminalToolResult.Completed(tool.name, tool.installDir, Some(download))

  private def prepareDownloadedBinaryOrArchive(
      tool: ResolvedTool,
      context: ApplyRunContext,
      ownStage: StagedInstall => Unit
  ): Either[ToolInstallError, PreparedArtifact] =
    downloadAndVerify(tool, context.eventContext, context.redactions): artifact =>
      if shouldSkipPostDownload(tool, artifact.sha256, context.forceInstalled) then
        Right(PreparedArtifact.Skipped(ApplyEventAdapter.alreadyInstalledReason(tool)))
      else
        stageAndPrepare(tool, artifact, context.eventContext, ownStage)
          .map(staged => PreparedArtifact.Staged(staged, artifact.provenance))

  private def downloadAndVerify[A](
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  )(onVerified: BinaryDownloadArtifact => Either[ToolInstallError, A])
      : Either[ToolInstallError, A] = download(tool, eventContext, redactions).flatMap: artifact =>
    // The downloaded temp file must be deleted on every exit, including a throw out of staging or
    // out of an event observer. prepareTool deliberately catches NonFatal and turns such a throw
    // into a Failed result, so without `finally` the throw would skip the discard and silently
    // leave behind a file of up to the download size cap.
    try
      // Integrity is checked before staging/replacement so a bad artifact cannot overwrite a
      // previously working install.
      withPhase(tool, InstallerPhase.VerifyingChecksum, eventContext)(
        verifyChecksum(tool, artifact.sha256)
      ).flatMap(_ => onVerified(artifact))
    finally artifact.discard()

  private def shouldSkipPostDownload(
      tool: ResolvedTool,
      artifactSha256: Sha256Digest,
      forceInstalled: ForceInstalled
  ): Boolean = forceInstalled == ForceInstalled.Disabled &&
    tool.version.isDynamicLatestUrl &&
    tool.download.checksum.isEmpty &&
    InstalledToolProbe.isPostDownloadUpToDate(tool, artifactSha256, fileSystem)

  private def stageAndPrepare(
      tool: ResolvedTool,
      artifact: BinaryDownloadArtifact,
      eventContext: InstallerEventContext,
      ownStage: StagedInstall => Unit
  ): Either[ToolInstallError, StagedInstall] =
    withPhase(tool, InstallerPhase.Staging, eventContext)(stage(tool, artifact.path)).flatMap:
      staged =>
        ownStage(staged)
        var prepared = false
        try
          val result =
            for
              _ <- prepareStagedInstall(tool, staged, eventContext)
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
  ): Either[ToolInstallError, Unit] = fileSystem
    .writeInstalledMetadata(stagedInstall, ResolvedVersion.render(tool.version), artifactSha256)
    .map(_ => ())
    .left
    .map(error => ToolInstallError.StagingFailed(tool.name, error.message))

  private def prepareStagedInstall(
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      eventContext: InstallerEventContext
  ): Either[ToolInstallError, Unit] =
    for
      _ <- withPhase(tool, InstallerPhase.VerifyingExecutables, eventContext)(
        verifyExecutablesUnder(tool, stagedInstall.stagingDir)
      )
      _ <- withPhase(tool, InstallerPhase.ApplyingModes, eventContext)(
        applyModes(tool, stagedInstall)
      )
    yield ()

  private def download(
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, BinaryDownloadArtifact] =
    val progressObserver =
      ApplyEventAdapter.downloadProgressObserver(tool, eventContext, redactions)
    val result =
      try downloadClient.downloadArtifactWithProvenance(tool.download.url, progressObserver)
      catch
        case scala.util.control.NonFatal(error) =>
          eventContext.emitDownloadFailed(
            tool.name,
            RenderSafety.display(tool.download.url, redactions),
            RenderSafety.display(Diagnostics.describe(error), redactions)
          )
          throw error
    result.left.map: error =>
      val safeUrl     = RenderSafety.display(error.url, redactions)
      val safeMessage = RenderSafety.display(error.message, redactions)
      eventContext.emitDownloadFailed(tool.name, safeUrl, safeMessage)
      ToolInstallError.DownloadFailed(
        tool.name,
        safeUrl,
        safeMessage,
        error.provenance
      )

  private def withPhase[A](
      tool: ResolvedTool,
      phase: InstallerPhase,
      eventContext: InstallerEventContext
  )(result: => Either[ToolInstallError, A]): Either[ToolInstallError, A] =
    eventContext.emit(InstallerEvent.ToolPhaseChanged(tool.name, phase, _))
    result

  private def verifyChecksum(
      tool: ResolvedTool,
      actual: Sha256Digest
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
              ResolvedChecksum.sourceDescription(checksum),
              ResolvedChecksum.mismatchSuggestion(checksum)
            ))

  private def stage(
      tool: ResolvedTool,
      artifact: Path
  ): Either[ToolInstallError, StagedInstall] = tool.download.archive match
    case Some(archive) => fileSystem
        .stageArchiveFromFile(
          Path.of(tool.installDir),
          tool.createDirectories,
          archive,
          artifact
        )
        .left
        .map(error => ToolInstallError.ArchiveExtractionFailed(tool.name, error.message))
    case None => tool.executables.headOption match
        case None                  => Left(ToolInstallError.MissingExecutable(tool.name, "<none>"))
        case Some(firstExecutable) => fileSystem
            .stageDirectBinaryFromFile(
              Path.of(tool.installDir),
              tool.createDirectories,
              firstExecutable.path,
              artifact
            )
            .left
            .map(error => ToolInstallError.StagingFailed(tool.name, error.message))

  private def applyModes(
      tool: ResolvedTool,
      stagedInstall: StagedInstall
  ): Either[ToolInstallError, Unit] =
    val modes = tool.executables.map: executable =>
      ExecutableModeRequest(executable.path, ExecutableInstallMode.fromConfig(executable.mode))

    fileSystem.applyExecutableModes(stagedInstall, modes).left.map: error =>
      ToolInstallError.ModeApplicationFailed(tool.name, error.path, error.mode, error.message)

  private def replace(
      tool: ResolvedTool,
      stagedInstall: StagedInstall
  ): Either[ToolInstallError, Unit] = fileSystem.replaceInstall(stagedInstall).left.map: error =>
    ToolInstallError.ReplacementFailed(tool.name, error.message)

  private def verifyExecutablesUnder(
      tool: ResolvedTool,
      root: Path
  ): Either[ToolInstallError, Unit] =
    InstalledToolProbe.verifyExecutablesUnder(tool, root, fileSystem)
