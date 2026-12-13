package binstaller.cli

import binstaller.config.ToolName
import binstaller.core.DownloadProgressStatus
import binstaller.core.InstallerEvent
import binstaller.core.InstallerEventObserver
import binstaller.core.InstallerPhase
import binstaller.core.ToolResultStatus

import java.io.PrintWriter
import scala.collection.mutable

private[cli] final class CliApplyEventRenderer(
    out: PrintWriter,
    outputStyle: CliOutputStyle
) extends InstallerEventObserver:
  private val stateLock       = new Object
  private val formatter       = ProgressRowFormatter(outputStyle)
  private val display         = ProgressBlockDisplay(out, outputStyle)
  private val activeDownloads = mutable.LinkedHashMap.empty[ToolName, ActiveDownloadState]
  private var summary: Option[InstallerEvent.Summary] = None

  override def onEvent(event: InstallerEvent): Unit = stateLock.synchronized:
    event match
      case progress: InstallerEvent.DownloadProgress            => renderProgress(progress)
      case value: InstallerEvent.Summary                        => summary = Some(value)
      case InstallerEvent.ToolResult(toolName, status, _, _, _) =>
        retireFromResult(toolName, status)
      case InstallerEvent.ToolSkipped(toolName, _, _, _)       => retireSilently(toolName)
      case InstallerEvent.ToolPhaseChanged(toolName, phase, _) =>
        if phase != InstallerPhase.Downloading then retireSilently(toolName)
      // Lifecycle, planning, state-loading, and log events do not own a live progress row.
      case _: (InstallerEvent.ResolvingStarted | InstallerEvent.PlanReady |
            InstallerEvent.StateLoading | InstallerEvent.ToolStarted | InstallerEvent.LogLine) => ()

  override def onDownloadFailed(toolName: ToolName, url: String, reason: String): Unit =
    stateLock.synchronized:
      retireAsFailed(toolName)

  override def onDownloadCancelled(toolName: ToolName): Unit = stateLock.synchronized:
    retireSilently(toolName)

  def finish(): Unit = stateLock.synchronized:
    activeDownloads.clear()
    display.finish()

  def summaryLines: Vector[String] = stateLock.synchronized:
    summary match
      case Some(value) => CliApplyOutput.summary(value, outputStyle)
      case None        => Vector.empty

  private def renderProgress(progress: InstallerEvent.DownloadProgress): Unit =
    progress.status match
      case DownloadProgressStatus.Started =>
        val row      = downloadRow(progress, animationStep = 0)
        val rendered = if outputStyle.supportsAnsi then formatter.renderActive(row) else ""
        activeDownloads.update(row.toolName, ActiveDownloadState(row, lastBucket = -1, rendered))
        display.startTool(activeRows)
      case DownloadProgressStatus.Advanced => advanceProgress(progress)
      case DownloadProgressStatus.Finished =>
        val previous = activeDownloads.remove(progress.toolName)
        val step     = previous.map(_.row.animationStep).getOrElse(0)
        val row      = downloadRow(progress, animationStep = step)
        display.completeTool(formatter.renderCompleted(row), activeRows)

  private def advanceProgress(progress: InstallerEvent.DownloadProgress): Unit =
    val previous    = activeDownloads.get(progress.toolName)
    val nextStep    = previous.map(_.row.animationStep + 1).getOrElse(1)
    val row         = downloadRow(progress, animationStep = nextStep)
    val priorBucket = previous.map(_.lastBucket).getOrElse(-1)
    if !outputStyle.supportsAnsi then
      activeDownloads.update(row.toolName, ActiveDownloadState(row, priorBucket, ""))
    else
      val bucket = ProgressRowFormatter.progressBucket(row, display.isConcurrent)
      if bucket != priorBucket then
        activeDownloads.update(
          row.toolName,
          ActiveDownloadState(row, bucket, formatter.renderActive(row))
        )
        display.updateTool(activeRows)
      else
        val rendered = previous.map(_.renderedActive).getOrElse(formatter.renderActive(row))
        activeDownloads.update(row.toolName, ActiveDownloadState(row, bucket, rendered))

  private def retireFromResult(toolName: ToolName, status: ToolResultStatus): Unit = status match
    case ToolResultStatus.Failed    => retireAsFailed(toolName)
    case ToolResultStatus.Completed => retireSilently(toolName)

  private def retireAsFailed(toolName: ToolName): Unit = activeDownloads.remove(toolName).foreach:
    state => display.completeTool(formatter.renderFailed(state.row), activeRows)

  private def retireSilently(toolName: ToolName): Unit =
    if activeDownloads.remove(toolName).nonEmpty then display.retireTool(activeRows)

  private def activeRows: Vector[String] =
    activeDownloads.valuesIterator.map(_.renderedActive).toVector

  private def downloadRow(
      progress: InstallerEvent.DownloadProgress,
      animationStep: Int
  ): DownloadRow = DownloadRow(
    toolName = progress.toolName,
    url = progress.url,
    downloadedBytes = progress.downloadedBytes,
    totalBytes = progress.totalBytes,
    status = progress.status,
    version = progress.version,
    animationStep = animationStep
  )

private final case class ActiveDownloadState(
    row: DownloadRow,
    lastBucket: Int,
    renderedActive: String
)

/**
 * Terminal cursor state for apply progress: a single in-place line while one download runs, or a
 * bounded multi-line block redrawn under the cursor once downloads overlap.
 *
 * Finished or failed downloads are printed once permanently above the active block while the caller
 * supplies the remaining active rows in order, bounding the live block height to the active
 * concurrency instead of the manifest size so cursor-up movement never exceeds the terminal
 * viewport.
 */
private[cli] final class ProgressBlockDisplay(out: PrintWriter, outputStyle: CliOutputStyle):

  private enum CursorState:
    case SingleLine(active: Boolean)
    case ConcurrentBlock(height: Int)

  private var state: CursorState = CursorState.SingleLine(active = false)

  def isConcurrent: Boolean = state match
    case _: CursorState.ConcurrentBlock => true
    case _: CursorState.SingleLine      => false

  def startTool(activeLines: => Vector[String]): Unit =
    if outputStyle.supportsAnsi then renderActiveLines(activeLines)

  def updateTool(activeLines: => Vector[String]): Unit =
    if outputStyle.supportsAnsi then renderActiveLines(activeLines)

  def completeTool(terminalLine: String, activeLines: => Vector[String]): Unit =
    if !outputStyle.supportsAnsi then
      out.println(terminalLine)
      out.flush()
    else
      state match
        case CursorState.ConcurrentBlock(height) =>
          val remaining = activeLines
          renderBlock(height, committedLine = Some(terminalLine), activeLines = remaining)
          if remaining.isEmpty then finish()
        case _: CursorState.SingleLine => renderCompleted(terminalLine)

  def retireTool(activeLines: => Vector[String]): Unit = if outputStyle.supportsAnsi then
    state match
      case CursorState.ConcurrentBlock(height) =>
        val remaining = activeLines
        renderBlock(height, committedLine = None, activeLines = remaining)
        if remaining.isEmpty then finish()
      case _: CursorState.SingleLine => clearActiveLine()

  def finish(): Unit = state match
    case CursorState.ConcurrentBlock(height) =>
      if height > 0 then renderBlock(height, committedLine = None, activeLines = Vector.empty)
      else out.flush()
      state = CursorState.SingleLine(active = false)
    case _: CursorState.SingleLine => clearActiveLine()

  private def renderActiveLines(lines: Vector[String]): Unit = state match
    case _: CursorState.SingleLine if lines.size > 1 =>
      clearActiveLine()
      renderBlock(previousHeight = 0, committedLine = None, activeLines = lines)
    case CursorState.ConcurrentBlock(height) =>
      renderBlock(previousHeight = height, committedLine = None, activeLines = lines)
    case _: CursorState.SingleLine => lines.headOption.foreach(renderInPlace)

  private def renderBlock(
      previousHeight: Int,
      committedLine: Option[String],
      activeLines: Vector[String]
  ): Unit =
    if previousHeight > 0 then out.print(s"\u001b[${previousHeight}A")
    committedLine.foreach(printClearedRow)
    activeLines.foreach(printClearedRow)
    val written = committedLine.size + activeLines.size
    clearVacatedRows(previousHeight - written)
    out.flush()
    state = CursorState.ConcurrentBlock(height = activeLines.size)

  private def clearVacatedRows(count: Int): Unit = if count > 0 then
    var index = 0
    while index < count do
      printClearedRow("")
      index += 1
    out.print(s"\u001b[${count}A")

  private def printClearedRow(line: String): Unit = printClipped(s"\r\u001b[2K$line\u001b[K\n")

  private def renderInPlace(line: String): Unit =
    printClipped(s"\r$line\u001b[K")
    out.flush()
    state = CursorState.SingleLine(active = true)

  private def renderCompleted(line: String): Unit =
    printClipped(s"\r$line\u001b[K\n")
    out.flush()
    state = CursorState.SingleLine(active = false)

  private def clearActiveLine(): Unit = state match
    case CursorState.SingleLine(active = true) =>
      out.print("\r\u001b[K")
      out.flush()
      state = CursorState.SingleLine(active = false)
    case CursorState.SingleLine(active = false) | _: CursorState.ConcurrentBlock => ()

  // Terminal auto-wrap (DECAWM) is off only while one row is written, so a row wider than the
  // terminal is clipped at the right edge. A wrapped row takes a second physical line that neither
  // `\r` nor the cursor-up count in redraw accounts for, and every update would leave stale lines
  // behind. The same write switches auto-wrap back on, so a run that fails or is interrupted
  // between rows never leaves the terminal with wrapping off. Every row ends with an erase to the
  // end of the line: with auto-wrap off, the overflow of a clipped row piles up in the last column.
  private def printClipped(row: String): Unit = out.print(s"\u001b[?7l$row\u001b[?7h")
