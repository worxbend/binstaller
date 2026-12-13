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

private[core] final class ToolInstallPipeline(
    downloadClient: BinaryDownloadClient,
    fileSystem: InstallFileSystem,
    commandExecutor: CommandExecutor,
    sudoCredentials: SudoCredentialProvider
):

  private enum PreparedArtifact:
    case Staged(stagedInstall: StagedInstall, provenance: UrlProvenance)
    case Skipped(reason: String)

  def discardOwnedStage(stagedInstall: StagedInstall): Unit =
    try fileSystem.discardStaged(stagedInstall)
    catch case NonFatal(_) => ()

  // The synchronous path is exactly the parallel prepare + finalize pipeline run inline: prepare
  // downloads/verifies/stages (and discards the artifact + staging on its own failure), then
  // completePreparedTool replaces/verifies/links. Composing them keeps the two paths in lockstep.
  def installSynchronously(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    downloadAndVerify(tool, eventContext, redactions, ToolPreparationTracker.noop): artifact =>
      stageAndPrepare(
        policy.appsDir,
        tool,
        artifact,
        eventContext,
        ToolPreparationTracker.noop
      ).map(_ -> artifact.provenance)
    .flatMap:
      case (staged, provenance) =>
        completePreparedTool(policy, tool, staged, provenance, eventContext, redactions)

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

  def completePreparedTool(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      download: UrlProvenance,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    try
      for
        _ <- withPhase(tool, InstallerPhase.ReplacingInstall, eventContext)(
          replace(policy.appsDir, tool, stagedInstall)
        )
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
    finally discardOwnedStage(stagedInstall)

  private def prepareDownloadedBinaryOrArchive(
      tool: ResolvedTool,
      options: ToolPrepareOptions
  ): Either[ToolInstallError, PreparedArtifact] =
    downloadAndVerify(tool, options.eventContext, options.redactions, options.tracker): artifact =>
      if shouldSkipPostDownload(tool, artifact.sha256, options.forceInstalled) then
        Right(PreparedArtifact.Skipped(ApplyEventAdapter.alreadyInstalledReason(tool)))
      else
        stageAndPrepare(
          options.appsDir,
          tool,
          artifact,
          options.eventContext,
          options.tracker
        ).map(staged => PreparedArtifact.Staged(staged, artifact.provenance))

  private def downloadAndVerify[A](
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions,
      tracker: ToolPreparationTracker
  )(onVerified: BinaryDownloadArtifact => Either[ToolInstallError, A])
      : Either[ToolInstallError, A] = download(
    tool,
    eventContext,
    redactions,
    tracker
  ).flatMap: artifact =>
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
      appsDir: String,
      tool: ResolvedTool,
      artifact: BinaryDownloadArtifact,
      eventContext: InstallerEventContext,
      tracker: ToolPreparationTracker
  ): Either[ToolInstallError, StagedInstall] =
    withPhase(tool, InstallerPhase.Staging, eventContext)(stage(appsDir, tool, artifact.path))
      .flatMap: staged =>
        tracker.onStageCreated(staged)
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
  ): Either[ToolInstallError, Unit] =
    isolateFileSystem(ToolInstallError.StagingFailed(tool.name, _)):
      fileSystem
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
      redactions: SensitiveValueRedactions,
      tracker: ToolPreparationTracker
  ): Either[ToolInstallError, BinaryDownloadArtifact] =
    val progressObserver =
      ApplyEventAdapter.downloadProgressObserver(tool, eventContext, redactions)
    tracker.onDownloadStarted(tool.name)
    val result =
      try downloadClient.downloadArtifactWithProvenance(tool.download.url, progressObserver)
      catch
        case NonFatal(error) =>
          Left(BinaryDownloadError(tool.download.url, Diagnostics.describe(error)))
    // Mark finished before emitting DownloadFailed so an interruption while reporting a failed
    // sibling download cannot also emit a spurious onDownloadCancelled for the same tool.
    // Fatal interruption/cancellation during the download itself escapes above, keeping the tool
    // tracked as active so OrderedToolPreparer emits onDownloadCancelled exclusively for genuinely
    // in-flight downloads.
    tracker.onDownloadFinished(tool.name)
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
      appsDir: String,
      tool: ResolvedTool,
      artifact: Path
  ): Either[ToolInstallError, StagedInstall] = rejectIntermediateSymlinkUnderAppsDir(appsDir, tool)(
    ToolInstallError.StagingFailed(tool.name, _)
  ).flatMap: _ =>
    tool.download.archive match
      case Some(archive) =>
        isolateFileSystem(ToolInstallError.ArchiveExtractionFailed(tool.name, _)):
          fileSystem
            .stageArchiveFromFile(
              Path.of(tool.installDir),
              tool.createDirectories,
              archive,
              artifact
            )
            .left
            .map(error => ToolInstallError.ArchiveExtractionFailed(tool.name, error.message))
      case None => tool.executables.headOption match
          case None => Left(ToolInstallError.MissingExecutable(tool.name, "<none>"))
          case Some(firstExecutable) =>
            isolateFileSystem(ToolInstallError.StagingFailed(tool.name, _)):
              fileSystem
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

    isolateFileSystem(ToolInstallError.StagingFailed(tool.name, _)):
      fileSystem.applyExecutableModes(stagedInstall, modes).left.map: error =>
        ToolInstallError.ModeApplicationFailed(tool.name, error.path, error.mode, error.message)

  private def replace(
      appsDir: String,
      tool: ResolvedTool,
      stagedInstall: StagedInstall
  ): Either[ToolInstallError, Unit] = rejectIntermediateSymlinkUnderAppsDir(appsDir, tool)(
    ToolInstallError.ReplacementFailed(tool.name, _)
  ).flatMap: _ =>
    isolateFileSystem(ToolInstallError.ReplacementFailed(tool.name, _)):
      fileSystem.replaceInstall(stagedInstall).left.map: error =>
        ToolInstallError.ReplacementFailed(tool.name, error.message)

  private def verifyExecutablesUnder(
      tool: ResolvedTool,
      root: Path
  ): Either[ToolInstallError, Unit] =
    isolateFileSystem(ToolInstallError.StagingFailed(tool.name, _)):
      InstalledToolProbe.verifyExecutablesUnder(tool, root, fileSystem)

  private def rejectIntermediateSymlinkUnderAppsDir(
      appsDir: String,
      tool: ResolvedTool
  )(onFailure: String => ToolInstallError): Either[ToolInstallError, Unit] =
    isolateFileSystem(onFailure):
      val appsRoot               = Path.of(appsDir).toAbsolutePath.normalize()
      val installRoot            = Path.of(tool.installDir).toAbsolutePath.normalize()
      val hasIntermediateSymlink = installRoot != appsRoot &&
        installRoot.startsWith(appsRoot) &&
        Option(installRoot.getParent).exists: parent =>
          parent != appsRoot &&
            SafePaths.hasSymlinkSegmentWith(appsRoot, parent, fileSystem.isSymbolicLink)
      if hasIntermediateSymlink then
        Left(onFailure("install directory parent traverses a symbolic link inside appsDir"))
      else Right(())

  private def isolateFileSystem[A](
      onFailure: String => ToolInstallError
  )(call: => Either[ToolInstallError, A]): Either[ToolInstallError, A] =
    try call
    catch case NonFatal(error) => Left(onFailure(Diagnostics.describe(error)))
