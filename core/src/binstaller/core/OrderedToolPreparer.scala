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
      ownedStages: java.util.Set[StagedInstall],
      failFast: Boolean,
      firstFailedIndex: AtomicInteger,
      activeDownloads: java.util.Set[ToolName]
  )

  def runInOrder[A](
      tools: Vector[ResolvedTool],
      pipeline: ToolInstallPipeline,
      context: ApplyRunContext,
      ownedStages: java.util.Set[StagedInstall],
      initial: A
  )(onPrepared: (A, Int, PreparedToolResult) => (A, BatchStep)): A =
    val activeDownloads = ConcurrentHashMap.newKeySet[ToolName]()
    val prep            = PreparationContext(
      prepareOptions = context.prepareOptions.copy(activeDownloads = Some(activeDownloads)),
      ownedStages = ownedStages,
      failFast = context.policy.continueOnError == PolicyOverride.Disabled,
      firstFailedIndex = AtomicInteger(Int.MaxValue),
      activeDownloads = activeDownloads
    )
    val parallelism = context.applyParallelism.value
    val result      = supervised:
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
    emitCancelledDownloads(tools, prep.activeDownloads, context)
    result

  private def emitCancelledDownloads(
      tools: Vector[ResolvedTool],
      activeDownloads: java.util.Set[ToolName],
      context: ApplyRunContext
  ): Unit = tools.foreach: tool =>
    if activeDownloads.contains(tool.name) then
      context.eventContext.emitDownloadCancelled(tool.name)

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
      case scala.util.control.NonFatal(error) =>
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
      val prepared = pipeline.prepareTool(
        tool,
        prep.prepareOptions,
        staged => {
          val _ = prep.ownedStages.add(staged)
        }
      )
      if prep.failFast then
        prepared match
          case _: PreparedToolResult.Failed =>
            val _ = prep.firstFailedIndex.accumulateAndGet(index, math.min)
          case _: PreparedToolResult.Ready | _: PreparedToolResult.Skipped => ()
      Some(prepared)
