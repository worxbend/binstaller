package binstaller.cli

import binstaller.config.ToolName
import binstaller.core.DownloadProgressStatus
import binstaller.core.RenderSafety

import java.net.URI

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

  def renderActive(row: DownloadRow): String =
    val label = downloadLabel(row)
    val bar   = progressBar(row)
    val bytes = ProgressRowFormatter.byteText(row.downloadedBytes, row.totalBytes)
    // Progress text is rendered in-place only for the CLI surface; URL-derived labels are scrubbed
    // before they reach the terminal row.
    s"${outputStyle.color("⬇ downloading")(fansi.Color.Cyan)} " +
      s"$label $bar ${outputStyle.color(bytes)(fansi.Color.Cyan)}"

  def renderCompleted(row: DownloadRow): String =
    val label = downloadLabel(row)
    val bar   = progressBar(row)
    val bytes = ProgressRowFormatter.byteText(row.downloadedBytes, row.totalBytes)
    s"${outputStyle.color("✅ completed")(fansi.Color.Green)} " +
      s"$label $bar ${outputStyle.color(bytes)(fansi.Color.Green)}"

  def renderFailed(row: DownloadRow): String =
    val label = downloadLabel(row)
    val bar   = progressBar(row)
    val bytes = ProgressRowFormatter.byteText(row.downloadedBytes, row.totalBytes)
    s"${outputStyle.color("❌ failed")(fansi.Color.Red)} " +
      s"$label $bar ${outputStyle.color(bytes)(fansi.Color.Red)}"

  private def progressBar(row: DownloadRow): String = row.totalBytes.filter(_ > 0L) match
    case Some(total) => determinateProgressBar(row.downloadedBytes, total)
    case None        => indeterminateProgressBar(row.status, row.animationStep)

  private def determinateProgressBar(downloadedBytes: Long, total: Long): String =
    val ratio  = (downloadedBytes.toDouble / total.toDouble).max(0.0).min(1.0)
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
    val safeVersion  = scrubbedVersion(row.version)
    val safeFileName = fileName(row.url)
    val distinctFile = Option.when(safeFileName != safeToolName)(safeFileName)
    Vector(
      Some(outputStyle.color(safeToolName)(fansi.Color.Yellow)),
      safeVersion.map(v => outputStyle.color(s"($v)")(fansi.Color.Magenta)),
      distinctFile.map(outputStyle.color(_)(fansi.Color.Yellow))
    ).flatten.mkString(" ")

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

private[cli] object ProgressRowFormatter:

  def progressBucket(row: DownloadRow, concurrent: Boolean): Int =
    row.totalBytes.filter(_ > 0L) match
      case Some(total) =>
        val percent = ((row.downloadedBytes.toDouble / total.toDouble) * 100.0).floor.toInt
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
    if bytes >= gib then f"${bytes / gib}%.1f GiB"
    else if bytes >= mib then f"${bytes / mib}%.1f MiB"
    else if bytes >= kib then f"${bytes / kib}%.1f KiB"
    else s"$bytes B"
