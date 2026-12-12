package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.ChecksumAlgorithm
import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest
import binstaller.config.SymlinkPrivilege

import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import ox.channels.BufferCapacity
import ox.flow.Flow
import ox.supervised
import scala.jdk.CollectionConverters.*

private[core] final case class ObservedInstallResults(
    lines: Vector[String],
    results: Vector[TerminalToolResult],
    skippedTools: Int,
    persistenceError: Option[String],
    transitions: Vector[VersionTransition]
)

private[core] final case class FinalizedTool(
    verbose: Vector[String],
    outcome: Either[ToolInstallError, TerminalToolResult.Completed],
    transition: VersionTransition
)

private[core] enum PreparedArtifact:
  case Staged(stagedInstall: StagedInstall, provenance: UrlProvenance)
  case Skipped(reason: String)

private[core] enum PreparedToolResult:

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

/** Installer that applies resolved direct-binary and archive-backed tools. */
final class DirectBinaryInstaller(
    downloadClient: BinaryDownloadClient,
    private[core] val fileSystem: InstallFileSystem,
    commandExecutor: CommandExecutor = CommandExecutor.process,
    sudoCredentials: SudoCredentialProvider = SudoCredentialProvider.unavailable
):

  /**
   * Install every tool in an already-resolved plan and render terminal result lines.
   *
   * Core-internal (tests/helpers): it consumes a [[ResolvedPlan]] directly and therefore skips the
   * PlanResolver appsDir-containment validation that the production ingest path enforces. Not part
   * of the public boundary — go through [[BinaryInstallerService]] instead.
   */
  private[core] def installPlan(
      plan: ResolvedPlan,
      verboseOutput: VerboseOutput = VerboseOutput.Disabled,
      progressObserver: BinaryDownloadProgressObserver = BinaryDownloadProgressObserver.none
  ): InstallerResult = installPlanWithObserver(
    plan,
    verboseOutput,
    _ => Right(()),
    InstallerEventContext.start(InstallerEventObserver.fromDownloadProgress(progressObserver)),
    ApplyParallelism.default
  )

  private[core] def installPlanWithObserver(
      plan: ResolvedPlan,
      verboseOutput: VerboseOutput,
      terminalObserver: TerminalToolResult => Either[String, Unit],
      eventContext: InstallerEventContext,
      applyParallelism: ApplyParallelism = ApplyParallelism.default,
      forceInstalled: ForceInstalled = ForceInstalled.Disabled,
      stateFilePath: Option[String] = None,
      onVerifiedSkip: ResolvedTool => Unit = _ => ()
  ): InstallerResult = preflight(plan) match
    case Some(error) =>
      InstallerResult(Vector(ApplyPreflightError.render(error)), InstallerRunStatus.Failed)
    case None =>
      val (alreadyInstalled, toInstall) = partitionPreDownloadSkips(plan.tools, forceInstalled)
      alreadyInstalled.foreach(onVerifiedSkip)
      val preSkippedLines = emitPreDownloadSkips(
        alreadyInstalled,
        plan.redactions,
        stateFilePath,
        eventContext
      )
      val preSkippedTransitions = alreadyInstalled.map(
        VersionTransition.skipped(_, fileSystem, plan.redactions)
      )
      val observed = installTools(
        plan.policy,
        toInstall,
        plan.redactions,
        verboseOutput,
        terminalObserver,
        eventContext,
        applyParallelism,
        forceInstalled,
        stateFilePath,
        onVerifiedSkip
      )
      val lines = preSkippedLines ++ observed.lines ++
        observed.persistenceError.map(message => s"state write failed: $message").toVector
      val status =
        if observed.results.exists(_.isInstanceOf[TerminalToolResult.Failed]) ||
          observed.persistenceError.nonEmpty
        then InstallerRunStatus.Failed
        else InstallerRunStatus.Succeeded
      val transitions = VersionTransition.orderByManifest(
        plan.tools,
        preSkippedTransitions ++ observed.transitions
      )

      InstallerResult(
        lines,
        status,
        terminalResults = observed.results,
        skippedTools = alreadyInstalled.size + observed.skippedTools,
        // Rendered with the same redactions used to build `lines`, so these texts are the very
        // strings that appear there -- a renderer can match on them rather than parse them.
        renderedTerminalLines =
          observed.results.map(TerminalToolResult.renderedLine(_, plan.redactions)),
        versionTransitions = transitions
      )

  private def partitionPreDownloadSkips(
      tools: Vector[ResolvedTool],
      forceInstalled: ForceInstalled
  ): (Vector[ResolvedTool], Vector[ResolvedTool]) = forceInstalled match
    case ForceInstalled.Enabled  => (Vector.empty, tools)
    case ForceInstalled.Disabled =>
      tools.partition(tool => InstalledToolProbe.isPreDownloadUpToDate(tool, fileSystem))

  private def emitPreDownloadSkips(
      skipped: Vector[ResolvedTool],
      redactions: SensitiveValueRedactions,
      stateFilePath: Option[String],
      eventContext: InstallerEventContext
  ): Vector[String] = skipped.map: tool =>
    val reason = RenderSafety.display(alreadyInstalledReason(tool), redactions)
    eventContext.emit(InstallerEvent.ToolSkipped(tool.name, reason, stateFilePath, _))
    RenderSafety.display(s"skipped ${tool.name}: $reason", redactions)

  private def alreadyInstalledReason(tool: ResolvedTool): String =
    s"already installed (${ResolvedVersion.render(tool.version)}, checksum unchanged)"

  private def preflight(plan: ResolvedPlan): Option[ApplyPreflightError] = plan.tools
    .find(_.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo))
    .flatMap: tool =>
      plan.policy.allowSudoSymlinks match
        case PolicyOverride.Disabled => Some(ApplyPreflightError.SudoSymlinkNotAllowed(tool.name))
        case PolicyOverride.Enabled  => None

  private def installTools(
      policy: ResolvedPolicy,
      tools: Vector[ResolvedTool],
      redactions: SensitiveValueRedactions,
      verboseOutput: VerboseOutput,
      terminalObserver: TerminalToolResult => Either[String, Unit],
      eventContext: InstallerEventContext,
      applyParallelism: ApplyParallelism,
      forceInstalled: ForceInstalled,
      stateFilePath: Option[String],
      onVerifiedSkip: ResolvedTool => Unit
  ): ObservedInstallResults =
    if tools.isEmpty then ObservedInstallResults(Vector.empty, Vector.empty, 0, None, Vector.empty)
    else
      val ownedStages = ConcurrentLinkedQueue[StagedInstall]()
      try supervised:
          given BufferCapacity = BufferCapacity(applyParallelism.value)
          val serializedEvents = eventContext.serialized
          val preparedResults  = Flow
            .fromIterable(tools)
            .mapPar(applyParallelism.value): tool =>
              prepareTool(
                tool,
                redactions,
                verboseOutput,
                serializedEvents,
                forceInstalled,
                staged => {
                  val _ = ownedStages.add(staged)
                }
              )
            .runToList()
            .toVector
          finalizePreparedResults(
            policy,
            preparedResults,
            redactions,
            terminalObserver,
            serializedEvents,
            stateFilePath,
            onVerifiedSkip
          )
      finally
        // Supervision has joined every preparation task before cleanup, including cancellation
        // before runToList returns. Cleanup is best effort: an I/O error while walking one staged
        // tree must not prevent attempts for the remaining trees or mask the original failure.
        ownedStages.iterator().asScala.foreach(discardOwnedStage)

  private def discardOwnedStage(stagedInstall: StagedInstall): Unit =
    try fileSystem.discardStaged(stagedInstall)
    catch case scala.util.control.NonFatal(_) => ()

  /**
   * Install a single tool without sudo symlink support. Core-internal (tests/helpers): it takes a
   * [[ResolvedTool]] directly and so bypasses the PlanResolver appsDir-containment validation the
   * production path enforces; not part of the public boundary.
   */
  private[core] def installTool(
      tool: ResolvedTool
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    val policy = ResolvedPolicy.restricted(tool.installDir)
    if tool.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo) then
      Left(ToolInstallError.SudoSymlinkNotAllowed(tool.name))
    else
      installDownloadedBinaryOrArchive(
        policy,
        tool,
        InstallerEventContext.start(InstallerEventObserver.none),
        SensitiveValueRedactions.empty
      )

  private def terminalResult(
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

  private def toolResultEvent(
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

  private def rootCauseSummary(message: String): String =
    message.linesIterator.nextOption().getOrElse(message)

  private def verboseLines(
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

  // The synchronous path is exactly the parallel prepare + finalize pipeline run inline: prepare
  // downloads/verifies/stages (and discards the artifact + staging on its own failure), then
  // completePreparedTool replaces/verifies/links. Composing them keeps the two paths in lockstep.
  private def installDownloadedBinaryOrArchive(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    downloadAndVerify(tool, eventContext, redactions): artifact =>
      stageAndPrepare(tool, artifact, eventContext, _ => ()).map(_ -> artifact.provenance)
    .flatMap:
      case (staged, provenance) =>
        try completePreparedTool(policy, tool, staged, provenance, eventContext)
        finally discardOwnedStage(staged)

  private def prepareTool(
      tool: ResolvedTool,
      redactions: SensitiveValueRedactions,
      verboseOutput: VerboseOutput,
      eventContext: InstallerEventContext,
      forceInstalled: ForceInstalled,
      ownStage: StagedInstall => Unit
  ): PreparedToolResult =
    val verbose = verboseLines(tool, verboseOutput, redactions)
    // Nonfatal per-tool failures remain data for continue-on-error and ordered reporting.
    // Cancellation escapes to the enclosing scope, which owns every staged install.
    try
      verbose.foreach(line =>
        eventContext.emit(InstallerEvent.LogLine(Some(tool.name), line, _))
      )
      eventContext.emit(InstallerEvent.ToolStarted(tool.name, InstallerPhase.Downloading, _))
      prepareDownloadedBinaryOrArchive(
        tool,
        eventContext,
        redactions,
        forceInstalled,
        ownStage
      ) match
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

  private def prepareDownloadedBinaryOrArchive(
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions,
      forceInstalled: ForceInstalled,
      ownStage: StagedInstall => Unit
  ): Either[ToolInstallError, PreparedArtifact] = downloadAndVerify(tool, eventContext, redactions):
    artifact =>
      if shouldSkipPostDownload(tool, artifact.sha256, forceInstalled) then
        Right(PreparedArtifact.Skipped(
          RenderSafety.display(alreadyInstalledReason(tool), redactions)
        ))
      else
        stageAndPrepare(tool, artifact, eventContext, ownStage)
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
    tool.version.isInstanceOf[ResolvedVersion.DynamicLatestUrl] &&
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

  private def finalizePreparedResults(
      policy: ResolvedPolicy,
      preparedResults: Vector[PreparedToolResult],
      redactions: SensitiveValueRedactions,
      terminalObserver: TerminalToolResult => Either[String, Unit],
      eventContext: InstallerEventContext,
      stateFilePath: Option[String],
      onVerifiedSkip: ResolvedTool => Unit
  ): ObservedInstallResults =
    val initial = ObservedInstallResults(Vector.empty, Vector.empty, 0, None, Vector.empty)
    preparedResults.foldLeft(initial): (observed, prepared) =>
      if observed.persistenceError.nonEmpty ||
        stoppedAfterFailure(policy, observed.results)
      then
        discardPrepared(prepared)
        observed
      else
        prepared match
          case PreparedToolResult.Skipped(tool, reason, verbose) =>
            onVerifiedSkip(tool)
            val transition = VersionTransition.skipped(tool, fileSystem, redactions)
            eventContext.emit(InstallerEvent.ToolSkipped(tool.name, reason, stateFilePath, _))
            val skippedLine = RenderSafety.display(s"skipped ${tool.name}: $reason", redactions)
            observed.copy(
              lines = observed.lines ++ verbose :+ skippedLine,
              skippedTools = observed.skippedTools + 1,
              transitions = observed.transitions :+ transition
            )
          case PreparedToolResult.Failed(tool, error, verbose) =>
            val previousVersion =
              VersionTransition.readPreviousVersion(tool, fileSystem, redactions)
            val outcome    = Left(error)
            val transition = transitionForOutcome(tool, previousVersion, outcome, redactions)
            appendFinalizedResult(
              observed,
              FinalizedTool(verbose, outcome, transition),
              redactions,
              terminalObserver,
              eventContext
            )
          case PreparedToolResult.Ready(tool, stagedInstall, download, verbose) =>
            val previousVersion =
              VersionTransition.readPreviousVersion(tool, fileSystem, redactions)
            val outcome = completePreparedTool(policy, tool, stagedInstall, download, eventContext)
            val transition = transitionForOutcome(tool, previousVersion, outcome, redactions)
            appendFinalizedResult(
              observed,
              FinalizedTool(verbose, outcome, transition),
              redactions,
              terminalObserver,
              eventContext
            )

  private def stoppedAfterFailure(
      policy: ResolvedPolicy,
      results: Vector[TerminalToolResult]
  ): Boolean = policy.continueOnError == PolicyOverride.Disabled &&
    results.exists(_.isInstanceOf[TerminalToolResult.Failed])

  private def discardPrepared(prepared: PreparedToolResult): Unit = prepared match
    case PreparedToolResult.Ready(_, stagedInstall, _, _) => discardOwnedStage(stagedInstall)
    case PreparedToolResult.Skipped(_, _, _)              => ()
    case PreparedToolResult.Failed(_, _, _)               => ()

  private def completePreparedTool(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      download: UrlProvenance,
      eventContext: InstallerEventContext
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    for
      _ <-
        withPhase(tool, InstallerPhase.ReplacingInstall, eventContext)(replace(tool, stagedInstall))
      _ <- withPhase(tool, InstallerPhase.VerifyingExecutables, eventContext)(
        verifyExecutablesUnder(tool, Path.of(tool.installDir))
      )
      _ <- withPhase(tool, InstallerPhase.CreatingSymlinks, eventContext)(
        SymlinkInstaller.create(policy, tool, commandExecutor, sudoCredentials)
      )
    yield TerminalToolResult.Completed(tool.name, tool.installDir, Some(download))

  private def transitionForOutcome(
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

  private def appendFinalizedResult(
      observed: ObservedInstallResults,
      finalized: FinalizedTool,
      redactions: SensitiveValueRedactions,
      terminalObserver: TerminalToolResult => Either[String, Unit],
      eventContext: InstallerEventContext
  ): ObservedInstallResults =
    val terminal = terminalResult(finalized.outcome, redactions)
    eventContext.emit(toolResultEvent(terminal, redactions))
    val terminalLines = Vector(TerminalToolResult.line(terminal, redactions))
    terminalObserver(terminal) match
      case Left(message) => observed.copy(
          lines = observed.lines ++ finalized.verbose ++ terminalLines,
          results = observed.results :+ terminal,
          persistenceError = Some(RenderSafety.display(message, redactions)),
          transitions = observed.transitions :+ finalized.transition
        )
      case Right(()) => observed.copy(
          lines = observed.lines ++ finalized.verbose ++ terminalLines,
          results = observed.results :+ terminal,
          transitions = observed.transitions :+ finalized.transition
        )

  private def download(
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, BinaryDownloadArtifact] =
    downloadClient.downloadArtifactWithProvenance(
      tool.download.url,
      downloadProgressObserver(tool, eventContext, redactions)
    ).left.map: error =>
      ToolInstallError.DownloadFailed(
        tool.name,
        RenderSafety.display(error.url, redactions),
        RenderSafety.display(error.message, redactions),
        error.provenance
      )

  private def downloadProgressObserver(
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

object DirectBinaryInstaller:

  /** Production installer wired to JDK downloads, NIO staging, and bounded process execution. */
  def default: DirectBinaryInstaller =
    DirectBinaryInstaller(BinaryDownloadClient.jdk, NioInstallFileSystem, CommandExecutor.process)

  /** Production installer wired with an explicit sudo credential boundary. */
  def default(sudoCredentials: SudoCredentialProvider): DirectBinaryInstaller =
    DirectBinaryInstaller(
      BinaryDownloadClient.jdk,
      NioInstallFileSystem,
      CommandExecutor.process,
      sudoCredentials
    )
