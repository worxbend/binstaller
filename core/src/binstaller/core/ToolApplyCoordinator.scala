package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege
import binstaller.config.ToolName

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import ox.Fork
import ox.Ox
import ox.channels.BufferCapacity
import ox.channels.Channel
import ox.channels.ChannelClosed
import ox.fork
import ox.supervised
import scala.collection.mutable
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
  ): Either[String, Unit]

  def finish(): Option[String]

private[core] object ApplyLifecycleHooks:

  val stateless: ApplyLifecycleHooks = observing(_ => Right(()))

  def observing(
      terminalObserver: TerminalToolResult => Either[String, Unit]
  ): ApplyLifecycleHooks = new ApplyLifecycleHooks:
    val stateFilePath: Option[String] = None

    def preSkipReason(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): Option[String] = None

    def onVerifiedSkip(tool: ResolvedTool): Unit = ()

    def onTerminal(
        terminal: TerminalToolResult,
        eventContext: InstallerEventContext
    ): Either[String, Unit] = terminalObserver(terminal)

    def finish(): Option[String] = None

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

  def prepareOptions: ToolPrepareOptions = ToolPrepareOptions(
    verboseOutput = verboseOutput,
    redactions = redactions,
    eventContext = eventContext,
    forceInstalled = forceInstalled
  )

private[core] final case class ObservedInstallResults(
    lines: Vector[String],
    results: Vector[TerminalToolResult],
    skippedTools: Int,
    persistenceError: Option[String],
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

/**
 * Coordinates preflight, pre-download skip evaluation, bounded concurrent preparation, and
 * manifest-ordered sequential finalization for an apply run.
 */
private[core] final class ToolApplyCoordinator(
    pipeline: ToolInstallPipeline,
    fileSystem: InstallFileSystem
):

  def executePlan(plan: ResolvedPlan, context: ApplyRunContext): InstallerResult =
    DirectBinaryInstaller.preflight(plan) match
      case Some(error) =>
        InstallerResult(Vector(ApplyPreflightError.render(error)), InstallerRunStatus.Failed)
      case None =>
        val (preSkipped, toInstall) = partitionPreDownloadSkips(plan.tools, context)
        val observed                = installTools(toInstall, context)
        val flushError              = context.hooks.finish()
        val persistenceError        = observed.persistenceError.orElse(flushError)
        val lines                   = preSkipped.map(_.line) ++ observed.lines ++
          persistenceError.map(message => s"state write failed: $message").toVector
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
        context.hooks.preSkipReason(tool, fileSystem) match
          case Some(reason) =>
            val _ = skipped += ApplyEventAdapter.recordSkippedTool(
              tool,
              reason,
              fileSystem,
              context.redactions,
              context.hooks.stateFilePath,
              context.eventContext
            )
          case None =>
            if InstalledToolProbe.isPreDownloadUpToDate(tool, fileSystem) then
              context.hooks.onVerifiedSkip(tool)
              val _ = skipped += ApplyEventAdapter.recordSkippedTool(
                tool,
                ApplyEventAdapter.alreadyInstalledReason(tool),
                fileSystem,
                context.redactions,
                context.hooks.stateFilePath,
                context.eventContext
              )
            else
              val _ = pending += tool
      (skipped.result(), pending.result())

  private def installTools(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext
  ): ObservedInstallResults =
    if tools.isEmpty then ObservedInstallResults.empty
    else
      val ownedStages = ConcurrentHashMap.newKeySet[StagedInstall]()
      try supervised:
          given BufferCapacity  = BufferCapacity(context.applyParallelism.value)
          val serializedContext = context.withSerializedEvents
          val firstSudoIndex    =
            tools.indexWhere(_.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo))
          if firstSudoIndex < 0 then installStreaming(tools, serializedContext, ownedStages)
          else if firstSudoIndex == 0 then
            installWithSudoBarrier(tools, serializedContext, ownedStages)
          else
            // Stream non-sudo prefix tools with O(parallelism) staging bounds before entering the
            // prepare-before-finalize sudo barrier for the tail.
            val (prefix, sudoTail) = tools.splitAt(firstSudoIndex)
            val prefixObserved     = installStreaming(prefix, serializedContext, ownedStages)
            if shouldStop(serializedContext.policy, prefixObserved) then prefixObserved
            else
              val tailObserved = installWithSudoBarrier(sudoTail, serializedContext, ownedStages)
              prefixObserved.merge(tailObserved)
      finally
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
      ownedStages: java.util.Set[StagedInstall]
  ): ObservedInstallResults =
    val failFast         = context.policy.continueOnError == PolicyOverride.Disabled
    val firstFailedIndex = AtomicInteger(Int.MaxValue)
    val prepareOptions   = context.prepareOptions
    val parallelism      = context.applyParallelism.value
    val launchedTools    = ConcurrentLinkedQueue[ToolName]()
    val finishedTools    = mutable.HashSet.empty[ToolName]
    val observed         = supervised:
      val slots    = Semaphore(parallelism)
      val inFlight = Channel.withCapacity[(Int, Fork[Option[PreparedToolResult]])](parallelism)
      val _        = fork:
        launchPreparations(
          tools,
          slots,
          inFlight,
          prepareOptions,
          ownedStages,
          failFast,
          firstFailedIndex,
          launchedTools
        )
      var current = ObservedInstallResults.empty
      var stopped = false
      while !stopped do
        inFlight.receiveOrClosed() match
          case ChannelClosed.Done                                   => stopped = true
          case ChannelClosed.Error(error)                           => throw error
          case (index: Int, task: Fork[Option[PreparedToolResult]]) =>
            val maybePrepared = task.join()
            maybePrepared.foreach: prepared =>
              val _ = finishedTools.add(preparedToolName(prepared))
              current = finalizeOnePreparedResult(current, prepared, context)
              discardPrepared(prepared, ownedStages)
              if shouldStop(context.policy, current) then
                val _ = firstFailedIndex.accumulateAndGet(index, math.min)
                stopped = true
            if !stopped then slots.release()
      current
    emitCancelledDownloads(launchedTools, finishedTools, context)
    observed

  // Keep the prepare-before-finalize barrier when sudo symlinks are present so interactive
  // `/dev/tty` prompts never collide with active ANSI download bars, while cancelling in-flight
  // later preparations immediately upon fail-fast failure in manifest order.
  private def installWithSudoBarrier(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall]
  ): ObservedInstallResults =
    val failFast         = context.policy.continueOnError == PolicyOverride.Disabled
    val firstFailedIndex = AtomicInteger(Int.MaxValue)
    val prepareOptions   = context.prepareOptions
    val parallelism      = context.applyParallelism.value
    val launchedTools    = ConcurrentLinkedQueue[ToolName]()
    val preparedResults  = supervised:
      val slots    = Semaphore(parallelism)
      val inFlight = Channel.withCapacity[(Int, Fork[Option[PreparedToolResult]])](parallelism)
      val _        = fork:
        launchPreparations(
          tools,
          slots,
          inFlight,
          prepareOptions,
          ownedStages,
          failFast,
          firstFailedIndex,
          launchedTools
        )
      val collected = Vector.newBuilder[PreparedToolResult]
      var stopped   = false
      while !stopped do
        inFlight.receiveOrClosed() match
          case ChannelClosed.Done                                   => stopped = true
          case ChannelClosed.Error(error)                           => throw error
          case (index: Int, task: Fork[Option[PreparedToolResult]]) =>
            val maybePrepared = task.join()
            maybePrepared.foreach: prepared =>
              val _ = collected += prepared
              prepared match
                case _: PreparedToolResult.Failed if failFast =>
                  val _ = firstFailedIndex.accumulateAndGet(index, math.min)
                  stopped = true
                case _: PreparedToolResult.Failed | _: PreparedToolResult.Ready |
                    _: PreparedToolResult.Skipped => ()
            if !stopped then slots.release()
      collected.result()
    val collectedNames = preparedResults.iterator.map(preparedToolName).toSet
    emitCancelledDownloads(launchedTools, collectedNames, context)
    finalizePreparedResults(preparedResults, context, ownedStages)

  private def preparedToolName(prepared: PreparedToolResult): ToolName = prepared match
    case PreparedToolResult.Ready(tool, _, _, _) => tool.name
    case PreparedToolResult.Skipped(tool, _, _)  => tool.name
    case PreparedToolResult.Failed(tool, _, _)   => tool.name

  private def emitCancelledDownloads(
      launchedTools: ConcurrentLinkedQueue[ToolName],
      collectedNames: scala.collection.Set[ToolName],
      context: ApplyRunContext
  ): Unit = launchedTools.asScala.foreach: toolName =>
    if !collectedNames.contains(toolName) then
      context.eventContext.emitDownloadCancelled(toolName)

  private def launchPreparations(
      tools: Vector[ResolvedTool],
      slots: Semaphore,
      inFlight: Channel[(Int, Fork[Option[PreparedToolResult]])],
      prepareOptions: ToolPrepareOptions,
      ownedStages: java.util.Set[StagedInstall],
      failFast: Boolean,
      firstFailedIndex: AtomicInteger,
      launchedTools: ConcurrentLinkedQueue[ToolName]
  )(using Ox): Unit =
    try
      tools.zipWithIndex.foreach: (tool, index) =>
        slots.acquire()
        if failFast && index > firstFailedIndex.get() then slots.release()
        else
          val _    = launchedTools.add(tool.name)
          val task = fork:
            prepareOne(tool, index, prepareOptions, ownedStages, failFast, firstFailedIndex)
          inFlight.send(index -> task)
      inFlight.done()
    catch
      case scala.util.control.NonFatal(error) =>
        val _ = inFlight.errorOrClosed(error)
        throw error

  private def prepareOne(
      tool: ResolvedTool,
      index: Int,
      prepareOptions: ToolPrepareOptions,
      ownedStages: java.util.Set[StagedInstall],
      failFast: Boolean,
      firstFailedIndex: AtomicInteger
  ): Option[PreparedToolResult] =
    if failFast && index > firstFailedIndex.get() then None
    else
      val prepared = pipeline.prepareTool(
        tool,
        prepareOptions,
        staged => {
          val _ = ownedStages.add(staged)
        }
      )
      if failFast then
        prepared match
          case _: PreparedToolResult.Failed =>
            val _ = firstFailedIndex.accumulateAndGet(index, math.min)
          case _: PreparedToolResult.Ready | _: PreparedToolResult.Skipped => ()
      Some(prepared)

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
      val skipped = ApplyEventAdapter.recordSkippedTool(
        tool,
        reason,
        fileSystem,
        context.redactions,
        context.hooks.stateFilePath,
        context.eventContext
      )
      observed.copy(
        lines = observed.lines ++ verbose :+ skipped.line,
        skippedTools = observed.skippedTools + 1,
        transitions = observed.transitions :+ skipped.transition
      )
    case PreparedToolResult.Failed(tool, error, verbose) =>
      val previousVersion =
        VersionTransition.readPreviousVersion(tool, fileSystem, context.redactions)
      val outcome    = Left(error)
      val transition =
        ApplyEventAdapter.transitionForOutcome(tool, previousVersion, outcome, context.redactions)
      appendFinalizedResult(observed, FinalizedTool(verbose, outcome, transition), context)
    case PreparedToolResult.Ready(tool, stagedInstall, download, verbose) =>
      val previousVersion =
        VersionTransition.readPreviousVersion(tool, fileSystem, context.redactions)
      val outcome = pipeline.completePreparedTool(
        context.policy,
        tool,
        stagedInstall,
        download,
        context.eventContext,
        context.redactions
      )
      val transition =
        ApplyEventAdapter.transitionForOutcome(tool, previousVersion, outcome, context.redactions)
      appendFinalizedResult(observed, FinalizedTool(verbose, outcome, transition), context)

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
    val terminalLines = Vector(TerminalToolResult.line(terminal, context.redactions))
    context.hooks.onTerminal(terminal, context.eventContext) match
      case Left(message) => observed.copy(
          lines = observed.lines ++ finalized.verbose ++ terminalLines,
          results = observed.results :+ terminal,
          persistenceError = Some(RenderSafety.display(message, context.redactions)),
          transitions = observed.transitions :+ finalized.transition
        )
      case Right(()) => observed.copy(
          lines = observed.lines ++ finalized.verbose ++ terminalLines,
          results = observed.results :+ terminal,
          transitions = observed.transitions :+ finalized.transition
        )
