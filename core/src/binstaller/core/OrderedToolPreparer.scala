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
      pipeline: ToolInstallPipeline,
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall],
      initial: A,
      outerActiveDownloads: Option[java.util.Set[ToolName]] = None
  )(onPrepared: (A, Int, PreparedToolResult) => (A, BatchStep)): A =
    val activeDownloads = outerActiveDownloads.getOrElse(ConcurrentHashMap.newKeySet[ToolName]())
    val tracker         = new ToolPreparationTracker:
      override def onDownloadStarted(toolName: ToolName): Unit =
        val _ = activeDownloads.add(toolName)

      override def onDownloadFinished(toolName: ToolName): Unit =
        val _ = activeDownloads.remove(toolName)

      override def onStageCreated(stagedInstall: StagedInstall): Unit =
        val _ = ownedStages.add(stagedInstall)

    val prep = PreparationContext(
      prepareOptions = context.prepareOptions(tracker),
      failFast = context.policy.continueOnError == PolicyOverride.Disabled,
      firstFailedIndex = AtomicInteger(Int.MaxValue)
    )
    val parallelism       = context.applyParallelism.value
    var completedNormally = false
    try
      val result = supervised:
        val slots    = Semaphore(parallelism)
        val inFlight = Channel.withCapacity[(Int, Fork[Option[PreparedToolResult]])](parallelism)
        val _        = fork(launchPreparations(tools, pipeline, slots, inFlight, prep))
        var current  = initial
        var stopped  = false
        while !stopped do
          inFlight.receiveOrClosed() match
            case ChannelClosed.Done                                   => stopped = true
            case ChannelClosed.Error(error)                           => throw error
            case (index: Int, task: Fork[Option[PreparedToolResult]]) =>
              task.join().foreach: prepared =>
                val (updated, step) = onPrepared(current, index, prepared)
                current = updated
                if step == BatchStep.Stop then
                  val _ = prep.firstFailedIndex.accumulateAndGet(index, math.min)
                  stopped = true
              if !stopped then slots.release()
        current
      completedNormally = true
      result
    finally
      // When an enclosing serialized-event scope owns `outerActiveDownloads`, emit through its
      // live Actor on normal/fail-fast exit, but defer abrupt/external cancellation until the
      // outer scope's finally (after the Actor joins and can neither drop calls nor race).
      if completedNormally || outerActiveDownloads.isEmpty then
        emitCancelledDownloads(tools, activeDownloads, context)

  def emitCancelledDownloads(
      tools: Vector[ResolvedTool],
      activeDownloads: java.util.Set[ToolName],
      context: ApplyRunContext
  ): Unit = if !activeDownloads.isEmpty then
    val wasInterrupted = Thread.interrupted()
    var reinterrupted  = false
    try
      val iter = tools.iterator
      while iter.hasNext && !reinterrupted do
        val tool = iter.next()
        if activeDownloads.remove(tool.name) then
          try context.eventContext.emitDownloadCancelled(tool.name)
          catch
            case _: InterruptedException => reinterrupted = true
            case NonFatal(_)             => ()
    finally if wasInterrupted || reinterrupted then Thread.currentThread().interrupt()

  private def launchPreparations(
      tools: Vector[ResolvedTool],
      pipeline: ToolInstallPipeline,
      slots: Semaphore,
      inFlight: Channel[(Int, Fork[Option[PreparedToolResult]])],
      prep: PreparationContext
  )(using Ox): Unit =
    try
      tools.zipWithIndex.foreach: (tool, index) =>
        slots.acquire()
        if prep.failFast && index > prep.firstFailedIndex.get() then slots.release()
        else
          val task = fork(prepareOne(tool, index, pipeline, prep))
          inFlight.send(index -> task)
      inFlight.done()
    catch
      case NonFatal(error) =>
        val _ = inFlight.errorOrClosed(error)
        throw error

  private def prepareOne(
      tool: ResolvedTool,
      index: Int,
      pipeline: ToolInstallPipeline,
      prep: PreparationContext
  ): Option[PreparedToolResult] =
    if prep.failFast && index > prep.firstFailedIndex.get() then None
    else
      val prepared = pipeline.prepareTool(tool, prep.prepareOptions)
      if prep.failFast then
        prepared match
          case _: PreparedToolResult.Failed =>
            val _ = prep.firstFailedIndex.accumulateAndGet(index, math.min)
          case _: PreparedToolResult.Ready | _: PreparedToolResult.Skipped => ()
      Some(prepared)
