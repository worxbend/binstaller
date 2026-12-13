package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege
import binstaller.config.ToolName

import java.util.concurrent.ConcurrentHashMap
import ox.Ox
import ox.channels.BufferCapacity
import ox.supervised
import scala.jdk.CollectionConverters.*

/**
 * Strategy hooks unifying stateless and stateful apply execution inside [[ToolApplyCoordinator]].
 */
private[core] trait ApplyLifecycleHooks:
  def stateFilePath: Option[String]

  def preSkipReason(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Option[String]

  def onVerifiedSkip(tool: ResolvedTool): Unit

  def onTerminal(
      terminal: TerminalToolResult,
      eventContext: InstallerEventContext
  ): Either[ApplyStateError, Unit]

  def finish(): Option[ApplyStateError]

private[core] object ApplyLifecycleHooks:

  val stateless: ApplyLifecycleHooks = new ApplyLifecycleHooks:
    val stateFilePath: Option[String] = None

    def preSkipReason(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): Option[String] = None

    def onVerifiedSkip(tool: ResolvedTool): Unit = ()

    def onTerminal(
        terminal: TerminalToolResult,
        eventContext: InstallerEventContext
    ): Either[ApplyStateError, Unit] = Right(())

    def finish(): Option[ApplyStateError] = None

private[core] final case class ApplyRunContext(
    policy: ResolvedPolicy,
    redactions: SensitiveValueRedactions,
    verboseOutput: VerboseOutput = VerboseOutput.Disabled,
    eventContext: InstallerEventContext = InstallerEventContext.start(InstallerEventObserver.none),
    applyParallelism: ApplyParallelism = ApplyParallelism.default,
    forceInstalled: ForceInstalled = ForceInstalled.Disabled,
    hooks: ApplyLifecycleHooks = ApplyLifecycleHooks.stateless
):

  def withSerializedEvents(using Ox, BufferCapacity): ApplyRunContext =
    copy(eventContext = eventContext.serialized)

  def prepareOptions(
      tracker: ToolPreparationTracker = ToolPreparationTracker.noop
  ): ToolPrepareOptions = ToolPrepareOptions(
    appsDir = policy.appsDir,
    verboseOutput = verboseOutput,
    redactions = redactions,
    eventContext = eventContext,
    forceInstalled = forceInstalled,
    tracker = tracker
  )

private[core] final case class ObservedInstallResults(
    lines: Vector[String],
    results: Vector[TerminalToolResult],
    skippedTools: Int,
    persistenceError: Option[ApplyStateError],
    transitions: Vector[VersionTransition]
):

  def merge(other: ObservedInstallResults): ObservedInstallResults = ObservedInstallResults(
    lines = lines ++ other.lines,
    results = results ++ other.results,
    skippedTools = skippedTools + other.skippedTools,
    persistenceError = persistenceError.orElse(other.persistenceError),
    transitions = transitions ++ other.transitions
  )

private[core] object ObservedInstallResults:

  val empty: ObservedInstallResults =
    ObservedInstallResults(Vector.empty, Vector.empty, 0, None, Vector.empty)

private[core] final case class FinalizedTool(
    verbose: Vector[String],
    outcome: Either[ToolInstallError, TerminalToolResult.Completed],
    transition: VersionTransition
)

private[core] object ToolApplyCoordinator:

  def preflight(plan: ResolvedPlan): Option[ApplyPreflightError] = plan.tools
    .find(_.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo))
    .flatMap: tool =>
      plan.policy.allowSudoSymlinks match
        case PolicyOverride.Disabled => Some(ApplyPreflightError.SudoSymlinkNotAllowed(tool.name))
        case PolicyOverride.Enabled  => None

/**
 * Coordinates preflight, pre-download skip evaluation, bounded concurrent preparation, and
 * manifest-ordered sequential finalization for an apply run.
 */
private[core] final class ToolApplyCoordinator(
    pipeline: ToolInstallPipeline,
    fileSystem: InstallPathProbe & InstalledMetadataPort
):

  def executePlan(plan: ResolvedPlan, context: ApplyRunContext): InstallerResult =
    ToolApplyCoordinator.preflight(plan) match
      case Some(error) =>
        InstallerResult(Vector(ApplyPreflightError.render(error)), InstallerRunStatus.Failed)
      case None =>
        val (preSkipped, toInstall) = partitionPreDownloadSkips(plan.tools, context)
        val observed                = installTools(toInstall, context)
        val flushError              = context.hooks.finish()
        val persistenceError        = observed.persistenceError.orElse(flushError)
        val lines                   = preSkipped.map(_.line) ++ observed.lines ++
          persistenceError
            .map(error =>
              s"state write failed: ${ApplyStateError.render(error, context.redactions)}"
            )
            .toVector
        val status =
          if observed.results.exists(_.isFailed) || persistenceError.nonEmpty then
            InstallerRunStatus.Failed
          else InstallerRunStatus.Succeeded
        val transitions = VersionTransition.orderByManifest(
          plan.tools,
          preSkipped.map(_.transition) ++ observed.transitions
        )

        InstallerResult(
          lines,
          status,
          terminalResults = observed.results,
          skippedTools = preSkipped.size + observed.skippedTools,
          // Rendered with the same redactions used to build `lines`, so these texts are the very
          // strings that appear there -- a renderer can match on them rather than parse them.
          renderedTerminalLines =
            observed.results.map(TerminalToolResult.renderedLine(_, context.redactions)),
          versionTransitions = transitions
        )

  private def partitionPreDownloadSkips(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext
  ): (Vector[RecordedToolSkip], Vector[ResolvedTool]) = context.forceInstalled match
    case ForceInstalled.Enabled  => (Vector.empty, tools)
    case ForceInstalled.Disabled =>
      val skipped = Vector.newBuilder[RecordedToolSkip]
      val pending = Vector.newBuilder[ResolvedTool]
      tools.foreach: tool =>
        preDownloadSkipReason(tool, context) match
          case Some(reason) => val _ = skipped += recordSkip(tool, reason, context)
          case None         => val _ = pending += tool
      (skipped.result(), pending.result())

  private def preDownloadSkipReason(
      tool: ResolvedTool,
      context: ApplyRunContext
  ): Option[String] = context.hooks.preSkipReason(tool, fileSystem).orElse:
    if InstalledToolProbe.isPreDownloadUpToDate(tool, fileSystem) then
      context.hooks.onVerifiedSkip(tool)
      Some(ApplyEventAdapter.alreadyInstalledReason(tool))
    else None

  private def recordSkip(
      tool: ResolvedTool,
      reason: String,
      context: ApplyRunContext
  ): RecordedToolSkip = ApplyEventAdapter.recordSkippedTool(tool, reason, fileSystem, context)

  private def installTools(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext
  ): ObservedInstallResults =
    if tools.isEmpty then ObservedInstallResults.empty
    else
      val ownedStages     = ConcurrentHashMap.newKeySet[StagedInstall]()
      val activeDownloads = ConcurrentHashMap.newKeySet[ToolName]()
      try
        supervised:
          given BufferCapacity  = BufferCapacity(context.applyParallelism.value)
          val serializedContext = context.withSerializedEvents
          val firstSudoIndex    =
            tools.indexWhere(_.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo))
          if firstSudoIndex < 0 then
            installStreaming(tools, serializedContext, ownedStages, activeDownloads)
          else if firstSudoIndex == 0 then
            installWithSudoBarrier(tools, serializedContext, ownedStages, activeDownloads)
          else
            // Stream non-sudo prefix tools with O(parallelism) staging bounds before entering the
            // prepare-before-finalize sudo barrier for the tail.
            val (prefix, sudoTail) = tools.splitAt(firstSudoIndex)
            val prefixObserved     =
              installStreaming(prefix, serializedContext, ownedStages, activeDownloads)
            if shouldStop(serializedContext.policy, prefixObserved) then prefixObserved
            else
              val tailObserved =
                installWithSudoBarrier(sudoTail, serializedContext, ownedStages, activeDownloads)
              prefixObserved.merge(tailObserved)
      finally
        // Both worker forks and the serialized event Actor have joined before cleanup runs.
        // Any downloads still active after abrupt/external cancellation are notified here on the
        // unserialized context because the Actor was cancelled alongside the workers.
        OrderedToolPreparer.emitCancelledDownloads(tools, activeDownloads, context)
        // Supervision has joined every preparation task before cleanup, including cancellation or
        // early fail-fast termination. Cleanup is best effort: an I/O error while walking one
        // staged tree must not prevent attempts for the remaining trees or mask the original error.
        ownedStages.asScala.foreach(pipeline.discardOwnedStage)

  // Stream manifest-ordered prepared results incrementally so each staged directory is replaced or
  // discarded as soon as it reaches the head of manifest order (bounding both in-flight downloads
  // and live staged storage on disk strictly to `applyParallelism`) and fail-fast/persistence
  // errors cancel remaining work promptly.
  private def installStreaming(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall],
      activeDownloads: java.util.Set[ToolName]
  ): ObservedInstallResults = OrderedToolPreparer.runInOrder(
    tools,
    pipeline,
    context,
    ownedStages,
    ObservedInstallResults.empty,
    outerActiveDownloads = Some(activeDownloads)
  ): (current, _, prepared) =>
    val updated = finalizeOnePreparedResult(current, prepared, context)
    discardPrepared(prepared, ownedStages)
    val step =
      if shouldStop(context.policy, updated) then OrderedToolPreparer.BatchStep.Stop
      else OrderedToolPreparer.BatchStep.Continue
    updated -> step

  // Keep the prepare-before-finalize barrier when sudo symlinks are present so interactive
  // `/dev/tty` prompts never collide with active ANSI download bars, while cancelling in-flight
  // later preparations immediately upon fail-fast failure in manifest order.
  private def installWithSudoBarrier(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall],
      activeDownloads: java.util.Set[ToolName]
  ): ObservedInstallResults =
    val failFast        = context.policy.continueOnError == PolicyOverride.Disabled
    val preparedResults = OrderedToolPreparer.runInOrder(
      tools,
      pipeline,
      context,
      ownedStages,
      Vector.newBuilder[PreparedToolResult],
      outerActiveDownloads = Some(activeDownloads)
    ): (collected, _, prepared) =>
      val _    = collected += prepared
      val step = prepared match
        case _: PreparedToolResult.Failed =>
          if failFast then OrderedToolPreparer.BatchStep.Stop
          else OrderedToolPreparer.BatchStep.Continue
        case _: PreparedToolResult.Ready | _: PreparedToolResult.Skipped =>
          OrderedToolPreparer.BatchStep.Continue
      collected -> step
    .result()
    finalizePreparedResults(preparedResults, context, ownedStages)

  private def finalizePreparedResults(
      preparedResults: Vector[PreparedToolResult],
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall]
  ): ObservedInstallResults = preparedResults.foldLeft(ObservedInstallResults.empty):
    (observed, prepared) =>
      if shouldStop(context.policy, observed) then
        discardPrepared(prepared, ownedStages)
        observed
      else
        val updated = finalizeOnePreparedResult(observed, prepared, context)
        discardPrepared(prepared, ownedStages)
        updated

  private def finalizeOnePreparedResult(
      observed: ObservedInstallResults,
      prepared: PreparedToolResult,
      context: ApplyRunContext
  ): ObservedInstallResults = prepared match
    case PreparedToolResult.Skipped(tool, reason, verbose) =>
      context.hooks.onVerifiedSkip(tool)
      val skipped = recordSkip(tool, reason, context)
      observed.copy(
        lines = observed.lines ++ verbose :+ skipped.line,
        skippedTools = observed.skippedTools + 1,
        transitions = observed.transitions :+ skipped.transition
      )
    case PreparedToolResult.Failed(tool, error, verbose) =>
      finalizeOutcome(observed, tool, verbose, context)(Left(error))
    case PreparedToolResult.Ready(tool, stagedInstall, download, verbose) =>
      finalizeOutcome(observed, tool, verbose, context)(
        pipeline.completePreparedTool(
          context.policy,
          tool,
          stagedInstall,
          download,
          context.eventContext,
          context.redactions
        )
      )

  private def finalizeOutcome(
      observed: ObservedInstallResults,
      tool: ResolvedTool,
      verbose: Vector[String],
      context: ApplyRunContext
  )(outcome: => Either[ToolInstallError, TerminalToolResult.Completed]): ObservedInstallResults =
    val previousVersion =
      VersionTransition.readPreviousVersion(tool, fileSystem, context.redactions)
    val resolvedOutcome = outcome
    val transition      = ApplyEventAdapter.transitionForOutcome(
      tool,
      previousVersion,
      resolvedOutcome,
      context.redactions
    )
    appendFinalizedResult(observed, FinalizedTool(verbose, resolvedOutcome, transition), context)

  private def shouldStop(policy: ResolvedPolicy, observed: ObservedInstallResults): Boolean =
    observed.persistenceError.nonEmpty || stoppedAfterFailure(policy, observed.results)

  private def stoppedAfterFailure(
      policy: ResolvedPolicy,
      results: Vector[TerminalToolResult]
  ): Boolean = policy.continueOnError == PolicyOverride.Disabled &&
    results.exists(_.isFailed)

  private def discardPrepared(
      prepared: PreparedToolResult,
      ownedStages: java.util.Set[StagedInstall]
  ): Unit = prepared match
    case PreparedToolResult.Ready(_, stagedInstall, _, _) =>
      pipeline.discardOwnedStage(stagedInstall)
      val _ = ownedStages.remove(stagedInstall)
    case PreparedToolResult.Skipped(_, _, _) => ()
    case PreparedToolResult.Failed(_, _, _)  => ()

  private def appendFinalizedResult(
      observed: ObservedInstallResults,
      finalized: FinalizedTool,
      context: ApplyRunContext
  ): ObservedInstallResults =
    val terminal = ApplyEventAdapter.terminalResult(finalized.outcome, context.redactions)
    context.eventContext.emit(ApplyEventAdapter.toolResultEvent(terminal, context.redactions))
    val terminalLines    = Vector(TerminalToolResult.line(terminal, context.redactions))
    val persistenceError = context.hooks.onTerminal(terminal, context.eventContext).left.toOption
    observed.copy(
      lines = observed.lines ++ finalized.verbose ++ terminalLines,
      results = observed.results :+ terminal,
      persistenceError = observed.persistenceError.orElse(persistenceError),
      transitions = observed.transitions :+ finalized.transition
    )
