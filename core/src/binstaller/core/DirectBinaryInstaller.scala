package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import ox.Fork
import ox.Ox
import ox.channels.BufferCapacity
import ox.channels.Channel
import ox.channels.ChannelClosed
import ox.flow.Flow
import ox.fork
import ox.supervised
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[core] final case class ApplyRunContext(
    policy: ResolvedPolicy,
    redactions: SensitiveValueRedactions,
    verboseOutput: VerboseOutput,
    eventContext: InstallerEventContext,
    applyParallelism: ApplyParallelism,
    forceInstalled: ForceInstalled,
    stateFilePath: Option[String],
    terminalObserver: (TerminalToolResult, InstallerEventContext) => Either[String, Unit],
    onVerifiedSkip: ResolvedTool => Unit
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
)

private[core] final case class FinalizedTool(
    verbose: Vector[String],
    outcome: Either[ToolInstallError, TerminalToolResult.Completed],
    transition: VersionTransition
)

/** Installer that applies resolved direct-binary and archive-backed tools. */
final class DirectBinaryInstaller(
    downloadClient: BinaryDownloadClient,
    private[core] val fileSystem: InstallFileSystem,
    commandExecutor: CommandExecutor = CommandExecutor.process,
    sudoCredentials: SudoCredentialProvider = SudoCredentialProvider.unavailable
):

  private val pipeline =
    ToolInstallPipeline(downloadClient, fileSystem, commandExecutor, sudoCredentials)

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
  ): InstallerResult =
    val context = ApplyRunContext(
      policy = plan.policy,
      redactions = plan.redactions,
      verboseOutput = verboseOutput,
      eventContext = eventContext,
      applyParallelism = applyParallelism,
      forceInstalled = forceInstalled,
      stateFilePath = stateFilePath,
      terminalObserver = (terminal, _) => terminalObserver(terminal),
      onVerifiedSkip = onVerifiedSkip
    )
    installPlanWithContext(plan, context)

  private[core] def installPlanWithContext(
      plan: ResolvedPlan,
      context: ApplyRunContext
  ): InstallerResult = DirectBinaryInstaller.preflight(plan) match
    case Some(error) =>
      InstallerResult(Vector(ApplyPreflightError.render(error)), InstallerRunStatus.Failed)
    case None =>
      val (alreadyInstalled, toInstall) =
        partitionPreDownloadSkips(plan.tools, context.forceInstalled)
      alreadyInstalled.foreach(context.onVerifiedSkip)
      val preSkipped = alreadyInstalled.map: tool =>
        ApplyEventAdapter.recordSkippedTool(
          tool,
          ApplyEventAdapter.alreadyInstalledReason(tool),
          fileSystem,
          context.redactions,
          context.stateFilePath,
          context.eventContext
        )
      val observed = installTools(toInstall, context)
      val lines    = preSkipped.map(_.line) ++ observed.lines ++
        observed.persistenceError.map(message => s"state write failed: $message").toVector
      val status =
        if observed.results.exists(_.isFailed) || observed.persistenceError.nonEmpty then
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
        skippedTools = alreadyInstalled.size + observed.skippedTools,
        // Rendered with the same redactions used to build `lines`, so these texts are the very
        // strings that appear there -- a renderer can match on them rather than parse them.
        renderedTerminalLines =
          observed.results.map(TerminalToolResult.renderedLine(_, context.redactions)),
        versionTransitions = transitions
      )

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
      pipeline.installSynchronously(
        policy,
        tool,
        InstallerEventContext.start(InstallerEventObserver.none),
        SensitiveValueRedactions.empty
      )

  private def partitionPreDownloadSkips(
      tools: Vector[ResolvedTool],
      forceInstalled: ForceInstalled
  ): (Vector[ResolvedTool], Vector[ResolvedTool]) = forceInstalled match
    case ForceInstalled.Enabled  => (Vector.empty, tools)
    case ForceInstalled.Disabled =>
      tools.partition(tool => InstalledToolProbe.isPreDownloadUpToDate(tool, fileSystem))

  private def installTools(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext
  ): ObservedInstallResults =
    if tools.isEmpty then ObservedInstallResults(Vector.empty, Vector.empty, 0, None, Vector.empty)
    else
      val ownedStages = ConcurrentHashMap.newKeySet[StagedInstall]()
      try supervised:
          given BufferCapacity  = BufferCapacity(context.applyParallelism.value)
          val serializedContext = context.withSerializedEvents
          if tools.exists(_.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo)) then
            // Keep the prepare-before-finalize barrier when sudo symlinks are present so
            // interactive `/dev/tty` prompts never collide with active ANSI download bars.
            installWithSudoBarrier(tools, serializedContext, ownedStages)
          else
            installStreaming(tools, serializedContext, ownedStages)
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
    supervised:
      val slots    = Semaphore(parallelism)
      val inFlight = Channel.withCapacity[(Int, Fork[Option[PreparedToolResult]])](parallelism)
      val _        = fork:
        try
          tools.zipWithIndex.foreach: (tool, index) =>
            slots.acquire()
            val task = fork:
              prepareOne(tool, index, prepareOptions, ownedStages, failFast, firstFailedIndex)
            inFlight.send(index -> task)
          inFlight.done()
        catch
          case scala.util.control.NonFatal(error) =>
            val _ = inFlight.errorOrClosed(error)
            throw error
      var observed = ObservedInstallResults(Vector.empty, Vector.empty, 0, None, Vector.empty)
      var stopped  = false
      while !stopped do
        inFlight.receiveOrClosed() match
          case ChannelClosed.Done                                   => stopped = true
          case ChannelClosed.Error(error)                           => throw error
          case (index: Int, task: Fork[Option[PreparedToolResult]]) =>
            val maybePrepared = task.join()
            maybePrepared.foreach: prepared =>
              observed = finalizeOnePreparedResult(observed, prepared, context)
              discardPrepared(prepared, ownedStages)
              if observed.persistenceError.nonEmpty ||
                stoppedAfterFailure(context.policy, observed.results)
              then
                val _ = firstFailedIndex.accumulateAndGet(index, math.min)
                stopped = true
            if !stopped then slots.release()
      observed

  private def installWithSudoBarrier(
      tools: Vector[ResolvedTool],
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall]
  )(using BufferCapacity): ObservedInstallResults =
    val failFast         = context.policy.continueOnError == PolicyOverride.Disabled
    val firstFailedIndex = AtomicInteger(Int.MaxValue)
    val preparedResults  = Flow
      .fromIterable(tools.zipWithIndex)
      .mapPar(context.applyParallelism.value): (tool, index) =>
        prepareOne(tool, index, context.prepareOptions, ownedStages, failFast, firstFailedIndex)
      .runToList()
      .flatten
      .toVector
    finalizePreparedResults(preparedResults, context, ownedStages)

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
          case _ => ()
      Some(prepared)

  private def finalizePreparedResults(
      preparedResults: Vector[PreparedToolResult],
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall]
  ): ObservedInstallResults =
    val initial = ObservedInstallResults(Vector.empty, Vector.empty, 0, None, Vector.empty)
    preparedResults.foldLeft(initial): (observed, prepared) =>
      if observed.persistenceError.nonEmpty ||
        stoppedAfterFailure(context.policy, observed.results)
      then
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
      context.onVerifiedSkip(tool)
      val skipped = ApplyEventAdapter.recordSkippedTool(
        tool,
        reason,
        fileSystem,
        context.redactions,
        context.stateFilePath,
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
    context.terminalObserver(terminal, context.eventContext) match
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

object DirectBinaryInstaller:

  private[core] def preflight(plan: ResolvedPlan): Option[ApplyPreflightError] = plan.tools
    .find(_.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo))
    .flatMap: tool =>
      plan.policy.allowSudoSymlinks match
        case PolicyOverride.Disabled => Some(ApplyPreflightError.SudoSymlinkNotAllowed(tool.name))
        case PolicyOverride.Enabled  => None

  /**
   * Production installer wired to JDK downloads, NIO staging, and bounded process execution.
   *
   * Prefer [[useDefault]] or [[BinaryInstaller.useDefault]] when deterministic `HttpClient` cleanup
   * matters.
   */
  def default: DirectBinaryInstaller =
    DirectBinaryInstaller(BinaryDownloadClient.jdk, NioInstallFileSystem, CommandExecutor.process)

  /**
   * Production installer wired with an explicit sudo credential boundary.
   *
   * Prefer [[useDefault(SudoCredentialProvider)]] or [[BinaryInstaller.useDefault]] when
   * deterministic `HttpClient` cleanup matters.
   */
  def default(sudoCredentials: SudoCredentialProvider): DirectBinaryInstaller =
    DirectBinaryInstaller(
      BinaryDownloadClient.jdk,
      NioInstallFileSystem,
      CommandExecutor.process,
      sudoCredentials
    )

  /** Use a default production installer whose underlying `HttpClient` is closed after `use`. */
  def useDefault[A](use: DirectBinaryInstaller => A): A =
    useDefault(SudoCredentialProvider.unavailable)(use)

  /**
   * Use a production installer with explicit sudo credentials whose underlying `HttpClient` is
   * closed deterministically after `use`.
   */
  def useDefault[A](sudoCredentials: SudoCredentialProvider)(use: DirectBinaryInstaller => A): A =
    Using.resource(RuntimeHttpClient.create()): httpClient =>
      use(
        DirectBinaryInstaller(
          JdkBinaryDownloadClient(httpClient),
          NioInstallFileSystem,
          CommandExecutor.process,
          sudoCredentials
        )
      )
