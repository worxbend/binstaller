package binstaller.cli

import binstaller.core.InstallerResult
import binstaller.core.NewerVersionStatus
import binstaller.core.RenderSafety
import binstaller.core.VersionSummaryRow

/**
 * Colours the `versions` table.
 *
 * Built from the structured rows core returns, not from core's rendered text. Recovering columns by
 * splitting the padded lines on runs of two-or-more spaces — which is what this did before —
 * mis-parses any package name or version containing two consecutive spaces, and cannot tell the `-`
 * / `?` sentinels from a release tag spelled the same way.
 */
private[cli] object CliVersionsOutput:

  private val emptyHeaderLayout: VersionSummaryRow.Layout =
    VersionSummaryRow.layoutFor(Vector(VersionSummaryRow.header))

  private val plainEmptyHeaderLine: String =
    VersionSummaryRow.renderPlainRow(VersionSummaryRow.header, emptyHeaderLayout)

  def colorLines(
      result: InstallerResult,
      outputStyle: CliOutputStyle
  ): Vector[String] =
    if !outputStyle.supportsAnsi then result.lines
    else
      result.lines match
        case title +: rest =>
          val styledTitle =
            boldColor(RenderSafety.terminalLine(title), fansi.Color.Magenta, outputStyle)
          if result.versionRows.nonEmpty then
            val trailing = result.lines.drop(2 + result.versionRows.size)
            (styledTitle +: colorTable(result.versionRows, outputStyle)) ++ trailing
          else
            rest match
              case headerLine +: trailing if headerLine == plainEmptyHeaderLine =>
                val styledHeader =
                  colorHeader(VersionSummaryRow.header, emptyHeaderLayout, outputStyle)
                styledTitle +: styledHeader +: trailing
              case _ => styledTitle +: rest
        case empty => empty

  private def colorTable(
      rows: Vector[VersionSummaryRow],
      outputStyle: CliOutputStyle
  ): Vector[String] =
    val header = VersionSummaryRow.header
    // The header participates in the width computation exactly as it does in core, so the two
    // tables line up column for column.
    val layout = VersionSummaryRow.layoutFor(header +: rows)
    colorHeader(header, layout, outputStyle) +: rows.zipWithIndex.map: (row, index) =>
      colorToolRow(row, layout, index, outputStyle)

  private def colorHeader(
      row: VersionSummaryRow,
      layout: VersionSummaryRow.Layout,
      outputStyle: CliOutputStyle
  ): String =
    val packageCell = row.packageName.padTo(layout.packageWidth, ' ')
    val versionCell = row.version.padTo(layout.versionWidth, ' ')
    s"${boldColor(packageCell, fansi.Color.Cyan, outputStyle)}  " +
      s"${boldColor(versionCell, fansi.Color.Cyan, outputStyle)}  " +
      boldColor(NewerVersionStatus.render(row.newer), fansi.Color.Cyan, outputStyle)

  private def colorToolRow(
      row: VersionSummaryRow,
      layout: VersionSummaryRow.Layout,
      index: Int,
      outputStyle: CliOutputStyle
  ): String =
    val packageColor = if index % 2 == 0 then fansi.Color.Blue else fansi.Color.Cyan
    val safePackage  = RenderSafety.terminalLine(row.packageName)
    val safeVersion  = RenderSafety.terminalLine(row.version)
    s"${outputStyle.color(safePackage.padTo(layout.packageWidth, ' '))(packageColor)}  " +
      s"${outputStyle.color(safeVersion.padTo(layout.versionWidth, ' '))(fansi.Color.Yellow)}  " +
      colorNewerVersion(row.newer, outputStyle)

  private def colorNewerVersion(status: NewerVersionStatus, outputStyle: CliOutputStyle): String =
    val text = RenderSafety.terminalLine(NewerVersionStatus.render(status))
    status match
      case NewerVersionStatus.UpToDate     => outputStyle.color(text)(fansi.Color.Blue)
      case NewerVersionStatus.Unknown      => outputStyle.color(text)(fansi.Color.Yellow)
      case NewerVersionStatus.Available(_) => outputStyle.color(text)(fansi.Color.Green)

  private def boldColor(
      value: String,
      color: fansi.Attrs,
      outputStyle: CliOutputStyle
  ): String = if outputStyle.supportsAnsi then fansi.Bold.On(color(value)).toString else value
