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
      case InstallerEvent.ToolSkipped(toolName, _, _, _) => retireSilently(toolName)
      case InstallerEvent.ToolPhaseChanged(toolName, phase, _)
          if phase != InstallerPhase.Downloading => retireSilently(toolName)
      // The state path already reaches the terminal through core's rendered result lines, so there
      // is nothing for a progress row to add here.
      case _: InstallerEvent.StateLoading => ()
      case _                              => ()

  override def onDownloadFailed(toolName: ToolName, url: String, reason: String): Unit =
    stateLock.synchronized:
      retireAsFailed(toolName)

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
        val row = downloadRow(progress, animationStep = 0)
        activeDownloads.update(row.toolName, ActiveDownloadState(row, lastBucket = -1))
        display.startTool(activeRows)
      case DownloadProgressStatus.Advanced =>
        val previous    = activeDownloads.get(progress.toolName)
        val nextStep    = previous.map(_.row.animationStep + 1).getOrElse(1)
        val row         = downloadRow(progress, animationStep = nextStep)
        val priorBucket = previous.map(_.lastBucket).getOrElse(-1)
        activeDownloads.update(row.toolName, ActiveDownloadState(row, lastBucket = priorBucket))
        display.updateTool(
          shouldRender = concurrent =>
            val bucket = ProgressRowFormatter.progressBucket(row, concurrent)
            if bucket != priorBucket then
              activeDownloads.update(row.toolName, ActiveDownloadState(row, lastBucket = bucket))
              true
            else false
          ,
          activeLines = activeRows
        )
      case DownloadProgressStatus.Finished =>
        val previous = activeDownloads.remove(progress.toolName)
        val step     = previous.map(_.row.animationStep).getOrElse(0)
        val row      = downloadRow(progress, animationStep = step)
        display.completeTool(formatter.renderCompleted(row), activeRows)

  private def retireFromResult(toolName: ToolName, status: ToolResultStatus): Unit = status match
    case ToolResultStatus.Failed    => retireAsFailed(toolName)
    case ToolResultStatus.Completed => retireSilently(toolName)

  private def retireAsFailed(toolName: ToolName): Unit = activeDownloads.remove(toolName).foreach:
    state => display.completeTool(formatter.renderFailed(state.row), activeRows)

  private def retireSilently(toolName: ToolName): Unit =
    if activeDownloads.remove(toolName).nonEmpty then display.retireTool(activeRows)

  private def activeRows: Vector[String] =
    activeDownloads.valuesIterator.map(state => formatter.renderActive(state.row)).toVector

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

private final case class ActiveDownloadState(row: DownloadRow, lastBucket: Int)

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
  private var concurrentLineMode: Boolean = false
  private var progressBlockHeight: Int    = 0
  private var activeLinePresent: Boolean  = false

  def startTool(activeLines: => Vector[String]): Unit =
    if outputStyle.supportsAnsi then renderActiveLines(activeLines)

  def updateTool(
      shouldRender: Boolean => Boolean,
      activeLines: => Vector[String]
  ): Unit = if outputStyle.supportsAnsi && shouldRender(concurrentLineMode) then
    renderActiveLines(activeLines)

  def completeTool(terminalLine: String, activeLines: => Vector[String]): Unit =
    if !outputStyle.supportsAnsi then
      out.println(terminalLine)
      out.flush()
    else if concurrentLineMode then
      val remaining = activeLines
      renderBlock(committedLine = Some(terminalLine), activeLines = remaining)
      if remaining.isEmpty then finish()
    else renderCompleted(terminalLine)

  def retireTool(activeLines: => Vector[String]): Unit = if outputStyle.supportsAnsi then
    if concurrentLineMode then
      val remaining = activeLines
      renderBlock(committedLine = None, activeLines = remaining)
      if remaining.isEmpty then finish()
    else clearActiveLine()

  def finish(): Unit =
    if concurrentLineMode then
      if progressBlockHeight > 0 then
        renderBlock(committedLine = None, activeLines = Vector.empty)
      else out.flush()
      concurrentLineMode = false
      progressBlockHeight = 0
      activeLinePresent = false
    else clearActiveLine()

  private def renderActiveLines(lines: Vector[String]): Unit =
    if !concurrentLineMode && lines.size > 1 then
      clearActiveLine()
      concurrentLineMode = true
      renderBlock(committedLine = None, activeLines = lines)
    else if concurrentLineMode then renderBlock(committedLine = None, activeLines = lines)
    else lines.headOption.foreach(renderInPlace)

  private def renderBlock(
      committedLine: Option[String],
      activeLines: Vector[String]
  ): Unit =
    val previousHeight = progressBlockHeight
    if previousHeight > 0 then out.print(s"\u001b[${previousHeight}A")
    committedLine.foreach(printClearedRow)
    activeLines.foreach(printClearedRow)
    val written = committedLine.size + activeLines.size
    clearVacatedRows(previousHeight - written)
    out.flush()
    progressBlockHeight = activeLines.size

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
    activeLinePresent = true

  private def renderCompleted(line: String): Unit =
    printClipped(s"\r$line\u001b[K\n")
    out.flush()
    activeLinePresent = false

  private def clearActiveLine(): Unit = if activeLinePresent then
    out.print("\r\u001b[K")
    out.flush()
    activeLinePresent = false

  // Terminal auto-wrap (DECAWM) is off only while one row is written, so a row wider than the
  // terminal is clipped at the right edge. A wrapped row takes a second physical line that neither
  // `\r` nor the cursor-up count in redraw accounts for, and every update would leave stale lines
  // behind. The same write switches auto-wrap back on, so a run that fails or is interrupted
  // between rows never leaves the terminal with wrapping off. Every row ends with an erase to the
  // end of the line: with auto-wrap off, the overflow of a clipped row piles up in the last column.
  private def printClipped(row: String): Unit = out.print(s"\u001b[?7l$row\u001b[?7h")
