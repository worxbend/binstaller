package binstaller.cli

import binstaller.config.ToolName
import binstaller.core.DownloadProgressStatus
import binstaller.core.RenderSafety

import java.net.URI
import java.util.Locale

private[cli] final case class DownloadRow(
    toolName: ToolName,
    url: String,
    downloadedBytes: Long,
    totalBytes: Option[Long],
    status: DownloadProgressStatus,
    version: Option[String] = None,
    animationStep: Int = 0
)

private[cli] final class ProgressRowFormatter(outputStyle: CliOutputStyle):
  private val width                     = 30
  private val indeterminateSegmentWidth = 6

  def renderActive(row: DownloadRow): String = renderRow(row, "⬇ downloading", fansi.Color.Cyan)

  def renderCompleted(row: DownloadRow): String = renderRow(row, "✅ completed", fansi.Color.Green)

  def renderFailed(row: DownloadRow): String = renderRow(row, "❌ failed", fansi.Color.Red)

  private def renderRow(row: DownloadRow, statusLabel: String, statusColor: fansi.Attrs): String =
    val label = downloadLabel(row)
    val bar   = progressBar(row)
    val bytes = ProgressRowFormatter.byteText(row.downloadedBytes, row.totalBytes)
    // Progress text is rendered in-place only for the CLI surface; URL-derived labels are scrubbed
    // before they reach the terminal row.
    s"${outputStyle.color(statusLabel)(statusColor)} " +
      s"$label $bar ${outputStyle.color(bytes)(statusColor)}"

  private def progressBar(row: DownloadRow): String = row.totalBytes.filter(_ > 0L) match
    case Some(total) => determinateProgressBar(row.downloadedBytes, total)
    case None        => indeterminateProgressBar(row.status, row.animationStep)

  private def determinateProgressBar(downloadedBytes: Long, total: Long): String =
    val ratio  = ProgressRowFormatter.progressRatio(downloadedBytes, total)
    val filled = (ratio * width).round.toInt
    val pct    = (ratio * 100.0).round.toInt
    val empty  = width - filled
    val color  = ProgressRowFormatter.progressColor(pct)
    s"[${colorSegment("█" * filled, color)}" +
      s"${colorSegment("░" * empty, fansi.Color.Blue)}] " +
      outputStyle.color(s"$pct%")(color)

  private def indeterminateProgressBar(
      status: DownloadProgressStatus,
      animationStep: Int
  ): String = status match
    case DownloadProgressStatus.Finished =>
      s"[${outputStyle.color("█" * width)(fansi.Color.Green)}]"
    case DownloadProgressStatus.Started | DownloadProgressStatus.Advanced =>
      val leading =
        ProgressRowFormatter.slidingOffset(animationStep, width, indeterminateSegmentWidth)
      val trailing = width - indeterminateSegmentWidth - leading
      val left     = "░" * leading
      val segment  = "█" * indeterminateSegmentWidth
      val right    = "░" * trailing
      s"[${colorSegment(left, fansi.Color.Blue)}" +
        s"${colorSegment(segment, fansi.Color.Cyan)}" +
        s"${colorSegment(right, fansi.Color.Blue)}]"

  private def colorSegment(text: String, color: fansi.Attrs): String =
    if text.isEmpty then "" else outputStyle.color(text)(color)

  private def downloadLabel(row: DownloadRow): String =
    val safeToolName = RenderSafety.terminalLine(row.toolName.value)
    val safeFileName = fileName(row.url)
    val builder = new java.lang.StringBuilder(outputStyle.color(safeToolName)(fansi.Color.Yellow))
    scrubbedVersion(row.version).foreach: version =>
      val _ = builder.append(' ').append(outputStyle.color(s"($version)")(fansi.Color.Magenta))
    if safeFileName != safeToolName then
      val _ = builder.append(' ').append(outputStyle.color(safeFileName)(fansi.Color.Yellow))
    builder.toString

  private def scrubbedVersion(version: Option[String]): Option[String] =
    version.map(RenderSafety.terminalLine(_).trim).filter(_.nonEmpty)

  private def fileName(url: String): String =
    val fallback = "download"
    scala.util.Try(URI.create(url).getPath)
      .toOption
      .flatMap(Option(_).flatMap(ProgressRowFormatter.lastNonEmptySegment))
      .map(RenderSafety.terminalLine(_))
      .getOrElse(fallback)

private[cli] object ProgressRowFormatter:

  def progressRatio(downloadedBytes: Long, total: Long): Double =
    if total <= 0L then 0.0
    else (downloadedBytes.toDouble / total.toDouble).max(0.0).min(1.0)

  private def lastNonEmptySegment(path: String): Option[String] =
    var end = path.length
    while end > 0 && path.charAt(end - 1) == '/' do end -= 1
    if end == 0 then None
    else
      val start = path.lastIndexOf('/', end - 1) + 1
      Some(path.substring(start, end))

  def progressBucket(row: DownloadRow, concurrent: Boolean): Int =
    row.totalBytes.filter(_ > 0L) match
      case Some(total) =>
        val percent = (progressRatio(row.downloadedBytes, total) * 100.0).floor.toInt
        if concurrent then (percent / 10) * 10 else percent
      case None => row.animationStep

  def progressColor(percent: Int): fansi.Attrs =
    if percent >= 100 then fansi.Color.Green
    else if percent >= 70 then fansi.Color.Yellow
    else fansi.Color.Cyan

  def slidingOffset(step: Int, barWidth: Int, segmentWidth: Int): Int =
    val maxOffset = (barWidth - segmentWidth).max(0)
    if maxOffset == 0 then 0
    else
      val cycle = maxOffset * 2
      val phase = Math.floorMod(step, cycle)
      if phase <= maxOffset then phase else cycle - phase

  def byteText(downloadedBytes: Long, totalBytes: Option[Long]): String = totalBytes match
    case Some(total) => s"${formatBytes(downloadedBytes)}/${formatBytes(total)}"
    case None        => formatBytes(downloadedBytes)

  def formatBytes(bytes: Long): String =
    val kib = 1024.0
    val mib = kib * 1024.0
    val gib = mib * 1024.0
    if bytes >= gib then formatUnit(bytes / gib, "GiB")
    else if bytes >= mib then formatUnit(bytes / mib, "MiB")
    else if bytes >= kib then formatUnit(bytes / kib, "KiB")
    else s"$bytes B"

  private def formatUnit(value: Double, unit: String): String =
    java.lang.String.format(Locale.ROOT, "%.1f %s", java.lang.Double.valueOf(value), unit)
