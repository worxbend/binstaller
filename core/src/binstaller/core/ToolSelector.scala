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
    hostEntriesForNormalized(plan, HostPlatform.normalized(host.osFamily, host.architecture))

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
    partitionForHost(plan, host, selection).map(_._1)

  /**
   * Validate `selection` against `plan` for `host` and partition host-matching entries into
   * `(selected, bystanders)` in manifest order.
   */
  def partitionForHost(
      plan: Vector[PlanEntry],
      host: HostPlatform,
      selection: ToolSelection
  ): Either[
    ResolvePlanError.SelectionFailed,
    (Vector[IndexedPlanEntry], Vector[IndexedPlanEntry])
  ] =
    val normalized = HostPlatform.normalized(host.osFamily, host.architecture)
    if selection.only.isEmpty && selection.skip.isEmpty then
      Right((hostEntriesForNormalized(plan, normalized), Vector.empty))
    else
      val (matching, planNames, excludedNames) = classifyForHost(plan, normalized)
      val problems                             = unknownNames(planNames, selection) ++
        hostExcludedOnlyNames(excludedNames, normalized, selection)
      if problems.nonEmpty then Left(ResolvePlanError.SelectionFailed(problems))
      else Right(partitionSelected(matching, selection))

  private def hostEntriesForNormalized(
      plan: Vector[PlanEntry],
      normalized: HostPlatform
  ): Vector[IndexedPlanEntry] = plan.iterator.zipWithIndex.collect:
    case (entry, index) if matchesNormalizedHost(entry, normalized) =>
      IndexedPlanEntry(entry, index)
  .toVector

  private def classifyForHost(
      plan: Vector[PlanEntry],
      normalized: HostPlatform
  ): (Vector[IndexedPlanEntry], Set[String], Set[String]) =
    val matching      = Vector.newBuilder[IndexedPlanEntry]
    val planNames     = Set.newBuilder[String]
    val excludedNames = Set.newBuilder[String]
    plan.iterator.zipWithIndex.foreach: (entry, index) =>
      val name = entry.name.value
      val _    = planNames += name
      if matchesNormalizedHost(entry, normalized) then
        val _ = matching += IndexedPlanEntry(entry, index)
      else
        val _ = excludedNames += name
    (matching.result(), planNames.result(), excludedNames.result())

  // Selection input comes from the command line as raw text, so it stays untyped here and is
  // compared against the tool's name value. That keeps the "unknown tool '<raw>'" message
  // echoing exactly what the user typed.
  private def unknownNames(planNames: Set[String], selection: ToolSelection): Vector[String] =
    (selection.only ++ selection.skip)
      .distinct
      .filterNot(planNames)
      .map(name => s"unknown tool '$name'")

  // `--skip` of a tool this host already leaves out is satisfied, so one script can run on every
  // platform. `--only` is not: it asks for a tool this host cannot install, and an empty run that
  // reports success would hide that.
  private def hostExcludedOnlyNames(
      excludedNames: Set[String],
      normalized: HostPlatform,
      selection: ToolSelection
  ): Vector[String] =
    if selection.only.isEmpty then Vector.empty
    else
      selection.only.distinct.filter(excludedNames).map: name =>
        s"tool '$name' is excluded for this host (${normalized.osFamily}/${normalized.architecture}) " +
          "by its when selector"

  private def partitionSelected(
      entries: Vector[IndexedPlanEntry],
      selection: ToolSelection
  ): (Vector[IndexedPlanEntry], Vector[IndexedPlanEntry]) =
    val onlyNames = selection.only.toSet
    val skipNames = selection.skip.toSet
    entries.partition: indexed =>
      val name = indexed.entry.name.value
      (onlyNames.isEmpty || onlyNames(name)) && !skipNames(name)

  private def matchesNormalizedHost(entry: PlanEntry, normalized: HostPlatform): Boolean =
    entry.when.forall: clause =>
      val osMatches = clause.os.flatMap(_.family).forall: expected =>
        HostPlatform.normalizeOs(expected) == normalized.osFamily
      val architectureMatches = clause.architecture.forall: expected =>
        HostPlatform.normalizeArchitecture(expected) == normalized.architecture
      osMatches && architectureMatches
