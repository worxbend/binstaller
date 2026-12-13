package binstaller.core

private[core] object VersionsReportRenderer:

  def render(prepared: PreparedPlan, httpTextClient: HttpTextClient): InstallerResult =
    val statuses = GitHubReleaseVersions.versionStatusByTool(prepared.plan, httpTextClient)
    val rows     = prepared.plan.tools.map: tool =>
      VersionSummaryRow(
        packageName = tool.name.value,
        version = ResolvedVersion.render(tool.version),
        newer = statuses.getOrElse(tool.name, NewerVersionStatus.Unknown)
      )
    // Redact once here, before the rows leave core, so a renderer consuming `versionRows` gets the
    // same protection as one reading `lines`.
    val safeRows = rows.map: row =>
      row.copy(
        packageName = RenderSafety.terminalLine(row.packageName, prepared.plan.redactions),
        version = RenderSafety.terminalLine(row.version, prepared.plan.redactions),
        newer = row.newer match
          case NewerVersionStatus.Available(tag) =>
            NewerVersionStatus.Available(RenderSafety.terminalLine(tag, prepared.plan.redactions))
          case status @ (NewerVersionStatus.UpToDate | NewerVersionStatus.Unknown) => status
      )
    // Compute table layout from the already-redacted and scrubbed `safeRows` so column widths
    // stay aligned when redactions trigger and never leak original secret lengths via padding.
    InstallerResult(
      "binstaller versions" +: renderTable(safeRows),
      InstallerRunStatus.Succeeded,
      versionRows = safeRows
    )

  private def renderTable(rows: Vector[VersionSummaryRow]): Vector[String] =
    val displayRows = VersionSummaryRow.header +: rows
    val layout      = VersionSummaryRow.layoutFor(displayRows)
    displayRows.map(VersionSummaryRow.renderPlainRow(_, layout))

private[core] object LockReportRenderer:

  def render(report: LockReport, redactions: SensitiveValueRedactions): InstallerResult =
    InstallerResult(
      RenderSafety.displayLines(
        Vector(
          s"wrote lock file: ${report.path}",
          s"profile: ${report.lockFile.profileName}",
          s"manifest fingerprint: ${report.lockFile.manifestFingerprint}",
          s"tools: ${report.lockFile.tools.size}",
          s"kept from existing lock file: ${report.keptEntries}",
          s"checksums: ${LockFileChecksum.summary(report.lockFile.tools)}"
        ),
        redactions
      ),
      InstallerRunStatus.Succeeded
    )
