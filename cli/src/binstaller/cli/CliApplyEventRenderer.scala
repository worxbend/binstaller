package binstaller.cli

import binstaller.config.ToolName

import binstaller.core.DownloadProgressStatus
import binstaller.core.InstallerEvent
import binstaller.core.InstallerEventObserver
import binstaller.core.InstallerRunStatus
import binstaller.core.RenderedTerminalLine
import binstaller.core.RenderSafety
import binstaller.core.ToolResultStatus
import binstaller.core.VersionTransition
import binstaller.core.VersionTransitionOutcome

import java.io.PrintWriter
import java.net.URI

private[cli] final class CliApplyEventRenderer(
    out: PrintWriter,
    outputStyle: CliOutputStyle
) extends InstallerEventObserver:
  private val width                                   = 30
  private val indeterminateSegmentWidth               = 6
  private val display                                 = ProgressBlockDisplay(out)
  private var lastBuckets: Map[ToolName, Int]         = Map.empty
  private var animationSteps: Map[ToolName, Int]      = Map.empty
  private var activeTools: Set[ToolName]              = Set.empty
  private var downloadOrder: Vector[ToolName]         = Vector.empty
  private var downloads: Map[ToolName, DownloadRow]   = Map.empty
  private var summary: Option[InstallerEvent.Summary] = None

  def onEvent(event: InstallerEvent): Unit = event match
    case progress: InstallerEvent.DownloadProgress => renderProgress(progress)
    case value: InstallerEvent.Summary             => summary = Some(value)
    // The state path already reaches the terminal through core's rendered result lines, so there
    // is nothing for a progress row to add here.
    case _: InstallerEvent.StateLoading => ()
    case _                              => ()

  def finish(): Unit =
    if display.enabled then display.finish()
    else display.clearActiveLine()

  def summaryLines: Vector[String] = summary match
    case Some(value) => CliApplyOutput.summary(value, outputStyle)
    case None        => Vector.empty

  private def renderProgress(progress: InstallerEvent.DownloadProgress): Unit =
    val row = nextDownloadRow(progress)
    recordDownloadRow(row)
    row.status match
      case DownloadProgressStatus.Started  => renderStarted(row)
      case DownloadProgressStatus.Advanced => renderAdvanced(row)
      case DownloadProgressStatus.Finished => renderFinished(row)

  private def nextDownloadRow(progress: InstallerEvent.DownloadProgress): DownloadRow =
    val step = progress.status match
      case DownloadProgressStatus.Started  => 0
      case DownloadProgressStatus.Advanced => animationSteps.getOrElse(progress.toolName, 0) + 1
      case DownloadProgressStatus.Finished => animationSteps.getOrElse(progress.toolName, 0)
    DownloadRow(
      toolName = progress.toolName,
      url = progress.url,
      downloadedBytes = progress.downloadedBytes,
      totalBytes = progress.totalBytes,
      status = progress.status,
      version = progress.version,
      animationStep = step
    )

  private def recordDownloadRow(row: DownloadRow): Unit =
    if !downloadOrder.contains(row.toolName) then downloadOrder = downloadOrder :+ row.toolName
    row.status match
      case DownloadProgressStatus.Started  => activeTools = activeTools + row.toolName
      case DownloadProgressStatus.Finished => activeTools = activeTools - row.toolName
      case DownloadProgressStatus.Advanced => ()
    animationSteps = animationSteps.updated(row.toolName, row.animationStep)
    downloads = downloads.updated(row.toolName, row)

  private def renderStarted(row: DownloadRow): Unit =
    lastBuckets = lastBuckets.updated(row.toolName, -1)
    if outputStyle.supportsAnsi then
      if !display.enabled && activeTools.size > 1 then enableConcurrentLineMode()
      else if display.enabled then
        display.add(row.toolName)
        redrawProgressBlock()
      else display.renderInPlace(renderActive(row))

  private def renderAdvanced(row: DownloadRow): Unit =
    val bucket = progressBucket(row, display.enabled)
    if outputStyle.supportsAnsi && bucket != lastBuckets.getOrElse(row.toolName, -1) then
      lastBuckets = lastBuckets.updated(row.toolName, bucket)
      if display.enabled then redrawProgressBlock()
      else display.renderInPlace(renderActive(row))

  private def renderFinished(row: DownloadRow): Unit =
    lastBuckets = lastBuckets.updated(row.toolName, 100)
    if display.enabled then
      display.add(row.toolName)
      redrawProgressBlock()
      if activeTools.isEmpty then display.finish()
    else if outputStyle.supportsAnsi then display.renderCompleted(renderCompletedLine(row))
    else renderCompletedPlain(renderCompletedLine(row))

  private def enableConcurrentLineMode(): Unit =
    display.enable(activeRows.map(_.toolName))
    redrawProgressBlock()

  private def redrawProgressBlock(): Unit =
    display.redraw(toolName => downloads.get(toolName).map(renderRow))

  private def activeRows: Vector[DownloadRow] = downloadOrder.flatMap: toolName =>
    downloads.get(toolName).filter(row => activeTools.contains(row.toolName))

  private def progressBucket(row: DownloadRow, lineMode: Boolean): Int =
    row.totalBytes.filter(_ > 0L) match
      case Some(total) =>
        val percent = ((row.downloadedBytes.toDouble / total.toDouble) * 100.0).floor.toInt
        if lineMode then (percent / 10) * 10 else percent
      case None => row.animationStep

  private def renderRow(row: DownloadRow): ProgressLine = row.status match
    case DownloadProgressStatus.Finished => renderCompletedLine(row)
    case DownloadProgressStatus.Started | DownloadProgressStatus.Advanced => renderActive(row)

  private def renderActive(row: DownloadRow): ProgressLine =
    val label = downloadLabel(row)
    val bar   = progressBar(row)
    val bytes = byteText(row.downloadedBytes, row.totalBytes)
    // Progress text is rendered in-place only for the CLI surface; URL-derived labels are scrubbed
    // before they reach the terminal row.
    val plain  = s"⬇ downloading ${label.plain} ${bar.plain} $bytes"
    val styled = s"${outputStyle.color("⬇ downloading")(fansi.Color.Cyan)} " +
      s"${label.styled} ${bar.styled} " +
      outputStyle.color(bytes)(fansi.Color.Cyan)
    ProgressLine(plain, styled)

  private def renderCompletedLine(row: DownloadRow): ProgressLine =
    val label  = downloadLabel(row)
    val bar    = progressBar(row)
    val bytes  = byteText(row.downloadedBytes, row.totalBytes)
    val plain  = s"✅ completed ${label.plain} ${bar.plain} $bytes"
    val styled = s"${outputStyle.color("✅ completed")(fansi.Color.Green)} " +
      s"${label.styled} ${bar.styled} ${outputStyle.color(bytes)(fansi.Color.Green)}"
    ProgressLine(plain, styled)

  private def renderCompletedPlain(line: ProgressLine): Unit =
    out.println(line.plain)
    out.flush()

  private def progressBar(row: DownloadRow): ProgressLine = row.totalBytes.filter(_ > 0L) match
    case Some(total) => determinateProgressBar(row.downloadedBytes, total)
    case None        => indeterminateProgressBar(row.status, row.animationStep)

  private def determinateProgressBar(downloadedBytes: Long, total: Long): ProgressLine =
    val ratio  = (downloadedBytes.toDouble / total.toDouble).max(0.0).min(1.0)
    val filled = (ratio * width).round.toInt
    val pct    = (ratio * 100.0).round.toInt
    val empty  = width - filled
    val plain  = s"[${"█" * filled}${"░" * empty}] $pct%"
    val styled = s"[${colorSegment("█" * filled, barColor(ratio))}" +
      s"${colorSegment("░" * empty, fansi.Color.Blue)}] " +
      outputStyle.color(s"$pct%")(percentColor(pct))
    ProgressLine(plain, styled)

  private def indeterminateProgressBar(
      status: DownloadProgressStatus,
      animationStep: Int
  ): ProgressLine = status match
    case DownloadProgressStatus.Finished =>
      val filled = "█" * width
      ProgressLine(s"[$filled]", s"[${outputStyle.color(filled)(fansi.Color.Green)}]")
    case DownloadProgressStatus.Started | DownloadProgressStatus.Advanced =>
      val leading  = slidingOffset(animationStep, width, indeterminateSegmentWidth)
      val trailing = width - indeterminateSegmentWidth - leading
      val left     = "░" * leading
      val segment  = "█" * indeterminateSegmentWidth
      val right    = "░" * trailing
      val plain    = s"[$left$segment$right]"
      val styled   = s"[${colorSegment(left, fansi.Color.Blue)}" +
        s"${colorSegment(segment, fansi.Color.Cyan)}" +
        s"${colorSegment(right, fansi.Color.Blue)}]"
      ProgressLine(plain, styled)

  private def colorSegment(text: String, color: fansi.Attrs): String =
    if text.isEmpty then "" else outputStyle.color(text)(color)

  private def slidingOffset(step: Int, barWidth: Int, segmentWidth: Int): Int =
    val maxOffset = (barWidth - segmentWidth).max(0)
    if maxOffset == 0 then 0
    else
      val cycle = maxOffset * 2
      val phase = Math.floorMod(step, cycle)
      if phase <= maxOffset then phase else cycle - phase

  private def barColor(ratio: Double): fansi.Attrs =
    if ratio >= 1.0 then fansi.Color.Green
    else if ratio >= 0.7 then fansi.Color.Yellow
    else fansi.Color.Cyan

  private def percentColor(percent: Int): fansi.Attrs =
    if percent >= 100 then fansi.Color.Green
    else if percent >= 70 then fansi.Color.Yellow
    else fansi.Color.Cyan

  private def byteText(downloadedBytes: Long, totalBytes: Option[Long]): String = totalBytes match
    case Some(total) => s"${formatBytes(downloadedBytes)}/${formatBytes(total)}"
    case None        => formatBytes(downloadedBytes)

  private def formatBytes(bytes: Long): String =
    val kib = 1024.0
    val mib = kib * 1024.0
    val gib = mib * 1024.0
    if bytes >= gib then f"${bytes / gib}%.1f GiB"
    else if bytes >= mib then f"${bytes / mib}%.1f MiB"
    else if bytes >= kib then f"${bytes / kib}%.1f KiB"
    else s"$bytes B"

  private def downloadLabel(row: DownloadRow): ProgressLine =
    val safeToolName = RenderSafety.terminalLine(row.toolName.value)
    val safeVersion  = scrubbedVersion(row.version)
    val safeFileName = fileName(row.url)
    val distinctFile = Option.when(safeFileName != safeToolName)(safeFileName)

    val plainParts = Vector(Some(safeToolName), safeVersion.map(v => s"($v)"), distinctFile).flatten
    val styledParts = Vector(
      Some(outputStyle.color(safeToolName)(fansi.Color.Yellow)),
      safeVersion.map(v => outputStyle.color(s"($v)")(fansi.Color.Magenta)),
      distinctFile.map(outputStyle.color(_)(fansi.Color.Yellow))
    ).flatten
    ProgressLine(plainParts.mkString(" "), styledParts.mkString(" "))

  private def scrubbedVersion(version: Option[String]): Option[String] =
    version.map(RenderSafety.terminalLine(_).trim).filter(_.nonEmpty)

  private def fileName(url: String): String =
    val fallback = "download"
    scala.util.Try(URI.create(url).getPath)
      .toOption
      .flatMap(path => Option(path).map(_.split('/').toVector.filter(_.nonEmpty).lastOption))
      .flatten
      .map(RenderSafety.terminalLine(_))
      .getOrElse(fallback)

/**
 * Terminal cursor state for apply progress: a single in-place line while one download runs, or a
 * multi-line block redrawn under the cursor once downloads overlap.
 *
 * The renderer keeps the event journal (download rows, active tools); this owns only how rows reach
 * the terminal, so the enable/redraw/finish transitions live behind explicit operations instead of
 * being scattered across the renderer's event handlers.
 */
private[cli] final class ProgressBlockDisplay(out: PrintWriter):
  private var concurrentLineMode: Boolean          = false
  private var progressBlockTools: Vector[ToolName] = Vector.empty
  private var progressBlockHeight: Int             = 0
  private var activeLinePresent: Boolean           = false

  def enabled: Boolean = concurrentLineMode

  def enable(tools: Vector[ToolName]): Unit =
    clearActiveLine()
    concurrentLineMode = true
    progressBlockTools = tools

  def add(toolName: ToolName): Unit = if !progressBlockTools.contains(toolName) then
    progressBlockTools = progressBlockTools :+ toolName

  def redraw(renderRow: ToolName => Option[ProgressLine]): Unit =
    val lines = progressBlockTools.flatMap(renderRow)
    if progressBlockHeight > 0 then out.print(s"\u001b[${progressBlockHeight}A")
    lines.foreach: line =>
      printClipped(s"\r\u001b[2K${line.styled}\u001b[K\n")
    out.flush()
    progressBlockHeight = lines.size

  def finish(): Unit =
    out.flush()
    concurrentLineMode = false
    progressBlockTools = Vector.empty
    progressBlockHeight = 0
    activeLinePresent = false

  def renderInPlace(line: ProgressLine): Unit =
    printClipped(s"\r${line.styled}\u001b[K")
    out.flush()
    activeLinePresent = true

  def renderCompleted(line: ProgressLine): Unit =
    printClipped(s"\r${line.styled}\u001b[K\n")
    out.flush()
    activeLinePresent = false

  def clearActiveLine(): Unit = if activeLinePresent then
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

private[cli] final case class DownloadRow(
    toolName: ToolName,
    url: String,
    downloadedBytes: Long,
    totalBytes: Option[Long],
    status: DownloadProgressStatus,
    version: Option[String] = None,
    animationStep: Int = 0
)

private[cli] final case class ProgressLine(plain: String, styled: String)

private[cli] object CliApplyOutput:

  /**
   * Colour the apply lines that report a tool's outcome, leaving every other line alone.
   *
   * Which lines those are is decided by looking them up among the rendered terminal lines core
   * hands back, each already paired with its status -- not by testing the text for a prefix. A
   * prefix test silently loses its colour the moment core rewords a message, and would colour any
   * future line that happens to begin the same way.
   */
  def colorLines(
      lines: Vector[String],
      renderedTerminalLines: Vector[RenderedTerminalLine],
      outputStyle: CliOutputStyle
  ): Vector[String] =
    // Keyed by rendered text, so byte-identical lines collapse into one entry (the last wins).
    val statusByText = renderedTerminalLines.map(rendered => rendered.text -> rendered.status).toMap
    lines.map: line =>
      statusByText.get(line) match
        case Some(ToolResultStatus.Completed) => outputStyle.color(line)(fansi.Color.Green)
        case Some(ToolResultStatus.Failed)    => outputStyle.color(line)(fansi.Color.Red)
        case None                             => line

  def summary(
      event: InstallerEvent.Summary,
      outputStyle: CliOutputStyle
  ): Vector[String] =
    val status =
      if event.status == InstallerRunStatus.Succeeded then
        outputStyle.color("🎉 apply completed successfully")(fansi.Color.Green)
      else outputStyle.color("💥 apply finished with errors")(fansi.Color.Red)
    Vector(
      "",
      outputStyle.color("✨ Summary")(fansi.Color.Magenta),
      s"  ${outputStyle.color(s"✅ installed: ${event.installed}")(fansi.Color.Green)}",
      s"  ${outputStyle.color(s"❌ failed: ${event.failed}")(fansi.Color.Red)}",
      s"  ${outputStyle.color(s"⏭ skipped: ${event.skipped}")(fansi.Color.Yellow)}"
    ) ++ renderVersionTransitions(event.versionTransitions, outputStyle) ++ Vector(
      s"  ${outputStyle.color(s"🚦 exit code: ${CliExitCode.of(event.status)}")(fansi.Color.Cyan)}",
      s"  $status"
    )

  private def renderVersionTransitions(
      transitions: Vector[VersionTransition],
      outputStyle: CliOutputStyle
  ): Vector[String] =
    if transitions.isEmpty then Vector.empty
    else
      val header = s"  ${outputStyle.color("🔄 versions:")(fansi.Color.Cyan)}"
      header +: transitions.map(renderTransition(_, outputStyle))

  private def renderTransition(
      transition: VersionTransition,
      outputStyle: CliOutputStyle
  ): String =
    val tool     = RenderSafety.terminalLine(transition.toolName.value)
    val previous = transition.previousVersion.map(RenderSafety.terminalLine(_)).getOrElse("none")
    val target   = RenderSafety.terminalLine(transition.targetVersion)
    val outcome  = VersionTransition.outcomeLabel(transition.outcome)
    val line     = s"• $tool: $previous -> $target ($outcome)"
    s"    ${outputStyle.color(line)(transitionColor(transition.outcome))}"

  private def transitionColor(outcome: VersionTransitionOutcome): fansi.Attrs = outcome match
    case VersionTransitionOutcome.Installed   => fansi.Color.Green
    case VersionTransitionOutcome.Updated     => fansi.Color.Cyan
    case VersionTransitionOutcome.Reinstalled => fansi.Color.Magenta
    case VersionTransitionOutcome.Skipped     => fansi.Color.Yellow
    case VersionTransitionOutcome.Failed      => fansi.Color.Red
