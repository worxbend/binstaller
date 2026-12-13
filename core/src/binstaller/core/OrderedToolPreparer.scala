package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.ToolName

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import ox.Fork
import ox.Ox
import ox.channels.Channel
import ox.channels.ChannelClosed
import ox.fork
import ox.supervised
import scala.util.control.NonFatal

/** Ownership policy for emitting `onDownloadCancelled` when a preparation batch exits. */
private[core] enum CancellationEmission:
  case OwnScope, DeferredToOuterOnAbort

/**
 * Thread-safe registry of live staged directories and in-flight downloads owned by an apply run.
 */
private[core] final class PreparationResources extends ToolPreparationTracker:
  private val ownedStages     = ConcurrentHashMap.newKeySet[StagedInstall]()
  private val activeDownloads = ConcurrentHashMap.newKeySet[ToolName]()

  override def onDownloadStarted(toolName: ToolName): Unit =
    val _ = activeDownloads.add(toolName)

  override def onDownloadFinished(toolName: ToolName): Unit =
    val _ = activeDownloads.remove(toolName)

  override def onStageCreated(stagedInstall: StagedInstall): Unit =
    val _ = ownedStages.add(stagedInstall)

  def discardPrepared(prepared: PreparedToolResult, preparer: ToolArtifactPreparer): Unit =
    prepared match
      case PreparedToolResult.Ready(_, stagedInstall, _, _) =>
        preparer.discardOwnedStage(stagedInstall)
        val _ = ownedStages.remove(stagedInstall)
      case PreparedToolResult.Skipped(_, _, _) | PreparedToolResult.Failed(_, _, _) => ()

  def discardRemainingStages(preparer: ToolArtifactPreparer): Unit =
    val iter = ownedStages.iterator()
    while iter.hasNext do
      val stagedInstall = iter.next()
      preparer.discardOwnedStage(stagedInstall)
      iter.remove()

  def emitCancelledDownloads(tools: Vector[ResolvedTool], context: ApplyRunContext): Unit =
    if !activeDownloads.isEmpty then
      val wasInterrupted = Thread.interrupted()
      var reinterrupted  = false
      try
        val iter = tools.iterator
        while iter.hasNext && !reinterrupted do
          val tool = iter.next()
          if activeDownloads.remove(tool.name) then
            reinterrupted = emitCancelledBestEffort(tool.name, context)
      finally if wasInterrupted || reinterrupted then Thread.currentThread().interrupt()

  private def emitCancelledBestEffort(toolName: ToolName, context: ApplyRunContext): Boolean =
    try
      context.eventContext.emitDownloadCancelled(toolName)
      false
    catch
      case _: InterruptedException => true
      case NonFatal(_)             => false

/**
 * Bounded concurrent preparation scheduler that executes tool downloads/staging up to
 * `applyParallelism`, delivers prepared outcomes in manifest order, and cancels remaining in-flight
 * preparations promptly when the caller signals `BatchStep.Stop`.
 */
private[core] object OrderedToolPreparer:

  enum BatchStep:
    case Continue, Stop

  private final case class PreparationContext(
      prepareOptions: ToolPrepareOptions,
      failFast: Boolean,
      firstFailedIndex: AtomicInteger
  )

  def runInOrder[A](
      tools: Vector[ResolvedTool],
      preparer: ToolArtifactPreparer,
      context: ApplyRunContext,
      resources: PreparationResources,
      initial: A,
      cancellationEmission: CancellationEmission = CancellationEmission.OwnScope
  )(onPrepared: (A, PreparedToolResult) => (A, BatchStep)): A =
    val prep = PreparationContext(
      prepareOptions = context.prepareOptions(resources),
      failFast = context.policy.continueOnError == PolicyOverride.Disabled,
      firstFailedIndex = AtomicInteger(Int.MaxValue)
    )
    val parallelism       = context.applyParallelism.value
    var completedNormally = false
    try
      val result = supervised:
        val slots    = Semaphore(parallelism)
        val inFlight = Channel.withCapacity[(Int, Fork[Option[PreparedToolResult]])](parallelism)
        val _        = fork(launchPreparations(tools, preparer, slots, inFlight, prep))
        drainInOrder(slots, inFlight, prep.firstFailedIndex, initial)(onPrepared)
      completedNormally = true
      result
    finally
      // When an enclosing serialized-event scope owns the outer Actor, emit through it on
      // normal/fail-fast exit, but defer abrupt/external cancellation until the outer scope's
      // finally (after the Actor joins and can neither drop calls nor race).
      val emitNow = cancellationEmission match
        case CancellationEmission.OwnScope               => true
        case CancellationEmission.DeferredToOuterOnAbort => completedNormally
      if emitNow then resources.emitCancelledDownloads(tools, context)

  private def drainInOrder[A](
      slots: Semaphore,
      inFlight: Channel[(Int, Fork[Option[PreparedToolResult]])],
      firstFailedIndex: AtomicInteger,
      initial: A
  )(onPrepared: (A, PreparedToolResult) => (A, BatchStep)): A =
    var current = initial
    var stopped = false
    while !stopped do
      inFlight.receiveOrClosed() match
        case ChannelClosed.Done                                   => stopped = true
        case ChannelClosed.Error(error)                           => throw error
        case (index: Int, task: Fork[Option[PreparedToolResult]]) =>
          val step = task.join().fold(BatchStep.Continue): prepared =>
            val (updated, nextStep) = onPrepared(current, prepared)
            current = updated
            nextStep
          if step == BatchStep.Stop then
            val _ = firstFailedIndex.accumulateAndGet(index, math.min)
            stopped = true
          else slots.release()
    current

  private def launchPreparations(
      tools: Vector[ResolvedTool],
      preparer: ToolArtifactPreparer,
      slots: Semaphore,
      inFlight: Channel[(Int, Fork[Option[PreparedToolResult]])],
      prep: PreparationContext
  )(using Ox): Unit =
    try
      tools.zipWithIndex.foreach: (tool, index) =>
        slots.acquire()
        if prep.failFast && index > prep.firstFailedIndex.get() then slots.release()
        else
          val task = fork(prepareOne(tool, index, preparer, prep))
          inFlight.send(index -> task)
      inFlight.done()
    catch
      case NonFatal(error) =>
        val _ = inFlight.errorOrClosed(error)
        throw error

  private def prepareOne(
      tool: ResolvedTool,
      index: Int,
      preparer: ToolArtifactPreparer,
      prep: PreparationContext
  ): Option[PreparedToolResult] =
    if prep.failFast && index > prep.firstFailedIndex.get() then None
    else
      val prepared = preparer.prepareTool(tool, prep.prepareOptions)
      if prep.failFast then
        prepared match
          case _: PreparedToolResult.Failed =>
            val _ = prep.firstFailedIndex.accumulateAndGet(index, math.min)
          case _: PreparedToolResult.Ready | _: PreparedToolResult.Skipped => ()
      Some(prepared)
