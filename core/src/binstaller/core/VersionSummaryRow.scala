package binstaller.core

import java.util.Objects

/**
 * One row of the `versions` table, as data rather than as a padded string.
 *
 * Core also renders these rows into `InstallerResult.lines` so `versions` stays script-friendly,
 * but a renderer that wants to style the table gets the rows themselves. Recovering them by
 * splitting the rendered text back apart cannot be done reliably: the column separator is two
 * spaces, so any package name or version containing two consecutive spaces splits into the wrong
 * columns, and the `-` / `?` sentinels become indistinguishable from a tag that happens to be
 * spelled that way.
 */
final case class VersionSummaryRow(
    packageName: String,
    version: String,
    newer: NewerVersionStatus
)

/** Rendering helpers for the versions table. */
object VersionSummaryRow:

  /** Shared header row for both core's plain table and the CLI's styled versions table. */
  val header: VersionSummaryRow =
    VersionSummaryRow("package", "version", NewerVersionStatus.Available("newer version"))

  /** Column widths of the versions table, computed over every rendered row, header included. */
  final case class Layout(packageWidth: Int, versionWidth: Int)

  /** Compute the widths both core's plain table and the CLI's styled one align their columns to. */
  def layoutFor(rows: Vector[VersionSummaryRow]): Layout =
    layoutFor(rows, SensitiveValueRedactions.empty)

  /**
   * Compute the widths both core's plain table and the CLI's styled one align their columns to,
   * with redactions and single-line terminal scrubbing applied before measuring each cell.
   */
  def layoutFor(
      rows: Vector[VersionSummaryRow],
      redactions: SensitiveValueRedactions
  ): Layout =
    val validRows                    = Objects.requireNonNull(rows, "rows must not be null")
    val (packageWidth, versionWidth) = validRows.foldLeft((0, 0)):
      case ((maxPackage, maxVersion), row) =>
        val validRow = Objects.requireNonNull(row, "rows must not contain null entries")
        (
          math.max(maxPackage, RenderSafety.terminalLine(validRow.packageName, redactions).length),
          math.max(maxVersion, RenderSafety.terminalLine(validRow.version, redactions).length)
        )
    Layout(packageWidth, versionWidth)

  /** Render one row of the plain versions table using the computed column widths. */
  def renderPlainRow(row: VersionSummaryRow, layout: Layout): String =
    renderPlainRow(row, layout, SensitiveValueRedactions.empty)

  /**
   * Render one row of the plain versions table using the computed column widths, with redactions
   * and single-line terminal scrubbing applied to every cell.
   */
  def renderPlainRow(
      row: VersionSummaryRow,
      layout: Layout,
      redactions: SensitiveValueRedactions
  ): String =
    val validRow    = Objects.requireNonNull(row, "row must not be null")
    val validLayout = Objects.requireNonNull(layout, "layout must not be null")
    val validNewer  = Objects.requireNonNull(validRow.newer, "row.newer must not be null")
    val safePackage = RenderSafety.terminalLine(validRow.packageName, redactions)
    val safeVersion = RenderSafety.terminalLine(validRow.version, redactions)
    val safeNewer   = RenderSafety.terminalLine(NewerVersionStatus.render(validNewer), redactions)
    s"${safePackage.padTo(validLayout.packageWidth, ' ')}  " +
      s"${safeVersion.padTo(validLayout.versionWidth, ' ')}  " +
      safeNewer

/** Whether a newer upstream release is known for a tool. */
enum NewerVersionStatus:

  /** The resolved version is the latest known release. */
  case UpToDate

  /** No upstream release information could be obtained. */
  case Unknown

  /** A newer release exists upstream, published under `tag`. */
  case Available(tag: String)

/** Rendering helpers for newer-version status. */
object NewerVersionStatus:

  /** The `newer version` column text: a tag, `-` for up to date, or `?` when unknown. */
  def render(status: NewerVersionStatus): String =
    Objects.requireNonNull(status, "status must not be null") match
      case NewerVersionStatus.UpToDate       => "-"
      case NewerVersionStatus.Unknown        => "?"
      case NewerVersionStatus.Available(tag) => tag
