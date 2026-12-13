package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.ToolName

import java.io.PrintStream
import java.time.Duration
import java.util.Objects
import ox.Ox
import ox.channels.Actor
import ox.channels.BufferCapacity
import ox.channels.ChannelClosedException
import scala.util.Try
import scala.util.control.NonFatal

/** Coarse lifecycle phases emitted by plan/apply execution. */
enum InstallerPhase:
  case Resolving
  case Planning
  case LoadingState
  case Downloading
  case VerifyingChecksum
  case Staging
  case ApplyingModes
  case ReplacingInstall
  case VerifyingExecutables
  case CreatingSymlinks
  case SavingState

/** Terminal result state for an individual tool. */
enum ToolResultStatus:
  case Completed, Failed

/** Aggregate apply run status. */
enum InstallerRunStatus:
  case Succeeded, Failed

/** Progress state for a single download event. */
enum DownloadProgressStatus:
  case Started, Advanced, Finished

/** Renderer-agnostic event contract consumed by CLI progress and tests. */
enum InstallerEvent:
  case ResolvingStarted(configPath: String, elapsedTime: Duration)

  case PlanReady(
      toolNames: Vector[ToolName],
      stateFilePath: Option[String],
      elapsedTime: Duration
  )

  /** Loading the state file is not a tool, so it carries the state path instead of a ToolName. */
  case StateLoading(path: String, elapsedTime: Duration)

  case ToolStarted(toolName: ToolName, phase: InstallerPhase, elapsedTime: Duration)
  case ToolPhaseChanged(toolName: ToolName, phase: InstallerPhase, elapsedTime: Duration)

  case DownloadProgress(
      toolName: ToolName,
      url: String,
      downloadedBytes: Long,
      totalBytes: Option[Long],
      status: DownloadProgressStatus,
      elapsedTime: Duration,
      version: Option[String] = None
  )

  case LogLine(toolName: Option[ToolName], line: String, elapsedTime: Duration)

  case ToolResult(
      toolName: ToolName,
      status: ToolResultStatus,
      installDir: Option[String],
      failureSummary: Option[String],
      elapsedTime: Duration
  )

  case ToolSkipped(
      toolName: ToolName,
      reason: String,
      stateFilePath: Option[String],
      elapsedTime: Duration
  )

  case Summary(
      status: InstallerRunStatus,
      installed: Int,
      failed: Int,
      skipped: Int,
      stateFilePath: Option[String],
      elapsedTime: Duration,
      versionTransitions: Vector[VersionTransition] = Vector.empty
  )

/** Observer for renderer-agnostic installer events. */
trait InstallerEventObserver:
  /** Receive one installer lifecycle event. */
  def onEvent(event: InstallerEvent): Unit

  /**
   * Receive notification that an in-flight download for `toolName` terminated without completing
   * (for example due to a network error, timeout, or size limit).
   *
   * Default is a no-op so existing observers and single-abstract-method lambdas remain source- and
   * binary-compatible.
   */
  def onDownloadFailed(toolName: ToolName, url: String, reason: String): Unit = ()

  /**
   * Receive notification that an in-flight download for `toolName` was cancelled before completing
   * (for example due to fail-fast cancellation from a sibling tool failure).
   *
   * Default is a no-op so existing observers and single-abstract-method lambdas remain source- and
   * binary-compatible.
   */
  def onDownloadCancelled(toolName: ToolName): Unit = ()

/** Installer event observer constructors and adapters. */
object InstallerEventObserver:
  /** Observer that ignores all installer events. */
  val none: InstallerEventObserver = _ => ()

  /** Adapt structured installer events to the legacy download-progress observer shape. */
  def fromDownloadProgress(
      progressObserver: BinaryDownloadProgressObserver
  ): InstallerEventObserver =
    val validObserver =
      Objects.requireNonNull(progressObserver, "progressObserver must not be null")
    if validObserver eq BinaryDownloadProgressObserver.none then none
    else
      event =>
        event match
          case InstallerEvent.DownloadProgress(_, url, downloadedBytes, totalBytes, status, _, _) =>
            status match
              case DownloadProgressStatus.Started =>
                validObserver.onProgress(BinaryDownloadProgress.Started(url, totalBytes))
              case DownloadProgressStatus.Advanced => validObserver.onProgress(
                  BinaryDownloadProgress.Advanced(url, downloadedBytes, totalBytes)
                )
              case DownloadProgressStatus.Finished => validObserver.onProgress(
                  BinaryDownloadProgress.Finished(url, downloadedBytes, totalBytes)
                )
          case _: (InstallerEvent.ResolvingStarted | InstallerEvent.PlanReady |
                InstallerEvent.StateLoading | InstallerEvent.ToolStarted |
                InstallerEvent.ToolPhaseChanged | InstallerEvent.LogLine |
                InstallerEvent.ToolResult | InstallerEvent.ToolSkipped |
                InstallerEvent.Summary) => ()

private[core] final case class InstallerEventContext(
    observer: InstallerEventObserver,
    startedAtNanos: Long,
    nanoTime: () => Long,
    onObserverFailure: Throwable => Unit = InstallerEventContext.observerFailed
):
  def elapsedTime: Duration = Duration.ofNanos(nanoTime() - startedAtNanos)

  def emit(event: Duration => InstallerEvent): Unit =
    if observer ne InstallerEventObserver.none then
      val builtEvent = event(elapsedTime)
      try observer.onEvent(builtEvent)
      catch case NonFatal(error) => onObserverFailure(error)

  def emitDownloadFailed(toolName: ToolName, url: String, reason: String): Unit =
    if observer ne InstallerEventObserver.none then
      try observer.onDownloadFailed(toolName, url, reason)
      catch case NonFatal(error) => onObserverFailure(error)

  def emitDownloadCancelled(toolName: ToolName): Unit =
    if observer ne InstallerEventObserver.none then
      try observer.onDownloadCancelled(toolName)
      catch case NonFatal(error) => onObserverFailure(error)

  def serialized(using Ox, BufferCapacity): InstallerEventContext =
    if observer eq InstallerEventObserver.none then this
    else
      val sink = Actor.create(SerializedInstallerEventSink(observer, onObserverFailure))
      copy(observer = new InstallerEventObserver:
        override def onEvent(event: InstallerEvent): Unit = askActor(sink.ask(_.emit(event)))

        override def onDownloadFailed(toolName: ToolName, url: String, reason: String): Unit =
          askActor(sink.ask(_.emitDownloadFailed(toolName, url, reason)))

        override def onDownloadCancelled(toolName: ToolName): Unit =
          askActor(sink.ask(_.emitDownloadCancelled(toolName))))

  private def askActor(call: => Unit): Unit =
    try call
    catch
      case closed: ChannelClosedException =>
        // SerializedInstallerEventSink catches NonFatal observer failures inside the Actor, so a
        // ChannelClosedException here means the Actor/supervised scope is shutting down or
        // cancelled. Propagate interruption cleanly instead of logging a spurious observer error.
        findInterruptedCause(closed) match
          case Some(interrupted)                            => throw interrupted
          case None if Thread.currentThread().isInterrupted =>
            throw new InterruptedException("installer event sink closed during cancellation")
          case None => ()

  private def findInterruptedCause(error: Throwable): Option[InterruptedException] =
    Diagnostics.causeChain(error).collectFirst:
      case interrupted: InterruptedException => interrupted

private[core] object InstallerEventContext:

  def start(observer: InstallerEventObserver): InstallerEventContext =
    start(observer, () => System.nanoTime())

  def start(observer: InstallerEventObserver, nanoTime: () => Long): InstallerEventContext =
    InstallerEventContext(observer, nanoTime(), nanoTime)

  // Reporting must never fail the operation it reports on: a throwing observer loses its event
  // and one diagnostic line, not the install.
  private[core] def observerFailed(error: Throwable): Unit = observerFailed(error, System.err)

  private[core] def observerFailed(error: Throwable, out: PrintStream): Unit =
    val _ = Try(out.println(
      RenderSafety.terminalLine(
        s"binstaller: event observer failed: ${Diagnostics.describe(error)}"
      )
    ))

private[core] final class SerializedInstallerEventSink(
    observer: InstallerEventObserver,
    onObserverFailure: Throwable => Unit = InstallerEventContext.observerFailed
):

  def emit(event: InstallerEvent): Unit =
    try observer.onEvent(event)
    catch case NonFatal(error) => onObserverFailure(error)

  def emitDownloadFailed(toolName: ToolName, url: String, reason: String): Unit =
    try observer.onDownloadFailed(toolName, url, reason)
    catch case NonFatal(error) => onObserverFailure(error)

  def emitDownloadCancelled(toolName: ToolName): Unit =
    try observer.onDownloadCancelled(toolName)
    catch case NonFatal(error) => onObserverFailure(error)

/** Terminal result emitted for state persistence and renderer summaries. */
enum TerminalToolResult:
  case Completed(toolName: ToolName, installDir: String, download: Option[UrlProvenance] = None)
  case Failed(toolName: ToolName, message: String)

  /** Tool this terminal outcome belongs to. */
  def toolName: ToolName

  /** Whether this tool failed to install. */
  def isFailed: Boolean = this match
    case _: TerminalToolResult.Failed    => true
    case _: TerminalToolResult.Completed => false

/**
 * A rendered apply line paired with what it reports, so a renderer never has to read the text.
 *
 * A CLI that decides colour by testing `line.startsWith("installed ")` is coupled to core's exact
 * wording: rewording a message in core silently drops the colour, and no test fails.
 */
final case class RenderedTerminalLine(text: String, status: ToolResultStatus)

/** Rendering helpers for terminal tool results. */
object TerminalToolResult:

  /** Render a terminal result and pair it with its typed status. */
  def renderedLine(
      result: TerminalToolResult,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): RenderedTerminalLine = Objects.requireNonNull(result, "result must not be null") match
    case completed: TerminalToolResult.Completed =>
      RenderedTerminalLine(line(completed, redactions), ToolResultStatus.Completed)
    case failed: TerminalToolResult.Failed =>
      RenderedTerminalLine(line(failed, redactions), ToolResultStatus.Failed)

  /** Render a terminal tool result with terminal safety and redaction applied. */
  def line(
      result: TerminalToolResult,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): String = Objects.requireNonNull(result, "result must not be null") match
    case TerminalToolResult.Completed(toolName, installDir, _) =>
      RenderSafety.display(s"installed $toolName to $installDir", redactions)
    case TerminalToolResult.Failed(toolName, message) =>
      RenderSafety.display(s"failed $toolName: $message", redactions)
