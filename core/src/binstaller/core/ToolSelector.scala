package binstaller.core

import binstaller.config.PlanEntry

/** Plan entry paired with its original index in `spec.plan` for stable error paths. */
private[core] final case class IndexedPlanEntry(entry: PlanEntry, manifestIndex: Int)

/**
 * Decides which plan entries take part in a run: `when` selectors first, then `--only`/`--skip`.
 */
private[core] object ToolSelector:

  /** Plan entries whose `when` selector matches the host, each with its manifest index. */
  def hostEntries(plan: Vector[PlanEntry], host: HostPlatform): Vector[IndexedPlanEntry] =
    val normalized = HostPlatform.normalized(host.osFamily, host.architecture)
    plan.zipWithIndex.collect:
      case (entry, index) if matchesNormalizedHost(entry, normalized) =>
        IndexedPlanEntry(entry, index)

  /**
   * Narrow the host entries to the ones `--only` and `--skip` keep.
   *
   * This works on the manifest, before anything is resolved. A deselected tool then costs no
   * request, and a failure in its version source or its fields cannot fail the run. Its installDir
   * is still compared with the selected ones; see `PlanResolver.resolve`.
   */
  def select(
      plan: Vector[PlanEntry],
      host: HostPlatform,
      selection: ToolSelection
  ): Either[ResolvePlanError.SelectionFailed, Vector[IndexedPlanEntry]] =
    val problems = unknownNames(plan, selection) ++ hostExcludedOnlyNames(plan, host, selection)

    if problems.nonEmpty then Left(ResolvePlanError.SelectionFailed(problems))
    else Right(selectedEntries(hostEntries(plan, host), selection))

  // Selection input comes from the command line as raw text, so it stays untyped here and is
  // compared against the tool's name value. That keeps the "unknown tool '<raw>'" message
  // echoing exactly what the user typed.
  private def unknownNames(plan: Vector[PlanEntry], selection: ToolSelection): Vector[String] =
    val planNames = plan.map(_.name.value).toSet
    (selection.only ++ selection.skip)
      .distinct
      .filterNot(planNames)
      .map(name => s"unknown tool '$name'")

  // `--skip` of a tool this host already leaves out is satisfied, so one script can run on every
  // platform. `--only` is not: it asks for a tool this host cannot install, and an empty run that
  // reports success would hide that.
  private def hostExcludedOnlyNames(
      plan: Vector[PlanEntry],
      host: HostPlatform,
      selection: ToolSelection
  ): Vector[String] =
    val normalized    = HostPlatform.normalized(host.osFamily, host.architecture)
    val excludedNames = plan.filterNot(matchesNormalizedHost(_, normalized)).map(_.name.value).toSet
    selection.only.distinct.filter(excludedNames).map: name =>
      s"tool '$name' is excluded for this host (${normalized.osFamily}/${normalized.architecture}) " +
        "by its when selector"

  private def selectedEntries(
      entries: Vector[IndexedPlanEntry],
      selection: ToolSelection
  ): Vector[IndexedPlanEntry] =
    val onlyNames = selection.only.toSet
    val skipNames = selection.skip.toSet
    val included  =
      if onlyNames.isEmpty then entries
      else entries.filter(indexed => onlyNames(indexed.entry.name.value))

    included.filterNot(indexed => skipNames(indexed.entry.name.value))

  private def matchesNormalizedHost(entry: PlanEntry, normalized: HostPlatform): Boolean =
    entry.when.forall: clause =>
      val osMatches = clause.os.flatMap(_.family).forall: expected =>
        HostPlatform.normalizeOs(expected) == normalized.osFamily
      val architectureMatches = clause.architecture.forall: expected =>
        HostPlatform.normalizeArchitecture(expected) == normalized.architecture
      osMatches && architectureMatches
