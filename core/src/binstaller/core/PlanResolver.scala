package binstaller.core

import binstaller.config.BinaryDistributionProfile
import binstaller.config.DynamicVersionKind
import binstaller.config.ToolName
import binstaller.config.ValidationError
import binstaller.config.VersionResolverKind
import binstaller.config.VersionSource

import java.util.Objects
import scala.collection.immutable.VectorMap

/** Resolver for converting typed manifests into executable plans. */
object PlanResolver:

  /** Resolve variables, versions, URLs, install directories, and selected archive mappings. */
  def resolve(
      profile: BinaryDistributionProfile,
      options: ResolutionOptions,
      httpTextClient: HttpTextClient
  ): Either[ResolvePlanError.ValidationFailed, ResolvedPlan] =
    val validProfile    = Objects.requireNonNull(profile, "profile must not be null")
    val validOptions    = requireValidOptions(options)
    val validHttpClient = Objects.requireNonNull(httpTextClient, "httpTextClient must not be null")
    validated(
      ResolutionBuilder(validProfile, validOptions, validHttpClient)
        .resolve(
          ToolSelector.hostEntries(validProfile.spec.plan, validOptions.hostPlatform),
          Vector.empty
        )
    )

  /**
   * Resolve only the tools `selection` keeps.
   *
   * Selection runs first, on the manifest, so a deselected tool is never resolved: no request is
   * made for it, and its resolution errors cannot fail the run. Its installDir is still placed from
   * the manifest alone, because a selected tool installed over it would replace it.
   */
  def resolve(
      profile: BinaryDistributionProfile,
      options: ResolutionOptions,
      httpTextClient: HttpTextClient,
      selection: ToolSelection
  ): Either[ResolvePlanError, ResolvedPlan] =
    val validProfile    = Objects.requireNonNull(profile, "profile must not be null")
    val validOptions    = requireValidOptions(options)
    val validHttpClient = Objects.requireNonNull(httpTextClient, "httpTextClient must not be null")
    val validSelection  = requireValidSelection(selection)
    ToolSelector
      .partitionForHost(validProfile.spec.plan, validOptions.hostPlatform, validSelection)
      .flatMap: (selected, bystanders) =>
        validated(
          ResolutionBuilder(validProfile, validOptions, validHttpClient)
            .resolve(selected, bystanders)
        )

  private[core] def requireValidOptions(
      options: ResolutionOptions,
      label: String = "options"
  ): ResolutionOptions =
    val valid = Objects.requireNonNull(options, s"$label must not be null")
    val vars  = Objects.requireNonNull(
      valid.runtimeVariables,
      s"$label.runtimeVariables must not be null"
    )
    vars.foreach: (key, value) =>
      val _ = Objects.requireNonNull(key, s"$label.runtimeVariables must not contain null keys")
      val _ = Objects.requireNonNull(value, s"$label.runtimeVariables must not contain null values")
    val _ = Objects.requireNonNull(valid.redactions, s"$label.redactions must not be null")
    val _ = Objects.requireNonNull(valid.hostPlatform, s"$label.hostPlatform must not be null")
    valid

  private[core] def requireValidSelection(
      selection: ToolSelection,
      label: String = "selection"
  ): ToolSelection =
    val valid = Objects.requireNonNull(selection, s"$label must not be null")
    val only  = Objects.requireNonNull(valid.only, s"$label.only must not be null")
    only.foreach: entry =>
      val _ = Objects.requireNonNull(entry, s"$label.only must not contain null entries")
    val skip = Objects.requireNonNull(valid.skip, s"$label.skip must not be null")
    skip.foreach: entry =>
      val _ = Objects.requireNonNull(entry, s"$label.skip must not contain null entries")
    valid

  private def validated(
      resolved: ResolvedValue[ResolvedPlan]
  ): Either[ResolvePlanError.ValidationFailed, ResolvedPlan] =
    if resolved.errors.isEmpty then Right(resolved.value)
    else Left(ResolvePlanError.ValidationFailed(resolved.errors))

private[core] final case class IndexedResolvedTool(tool: ResolvedTool, manifestIndex: Int)

private[core] final case class BystanderInstallDir(toolName: ToolName, rawInstallDir: String)

private[core] final case class ResolvedValue[+A](value: A, errors: Vector[ValidationError]):
  def map[B](f: A => B): ResolvedValue[B] = ResolvedValue(f(value), errors)

private[core] object ResolvedValue:
  def valid[A](value: A): ResolvedValue[A] = ResolvedValue(value, Vector.empty)

  def invalid[A](value: A, path: String, message: String): ResolvedValue[A] =
    ResolvedValue(value, Vector(ValidationError(path, message)))

  /**
   * Combine per-element results, keeping every value and concatenating all errors.
   *
   * Resolution never stops at the first bad field: a user fixing a manifest wants the whole list of
   * problems at once, so every element contributes both its value and its errors.
   */
  def sequence[A](values: Vector[ResolvedValue[A]]): ResolvedValue[Vector[A]] =
    ResolvedValue(values.map(_.value), values.flatMap(_.errors))

  /** Combine per-key results into a map, concatenating all errors. */
  def sequenceMap[A](
      values: Vector[(String, ResolvedValue[A])]
  ): ResolvedValue[Map[String, A]] = ResolvedValue(
    VectorMap.from(values.map((name, value) => name -> value.value)),
    values.flatMap((_, value) => value.errors)
  )

  /** Collect errors across sibling fields without manual `++` chains at every call site. */
  final class Accumulator:
    private val collected = Vector.newBuilder[ValidationError]

    def record[A](result: ResolvedValue[A]): A =
      val _ = collected ++= result.errors
      result.value

    def recordErrors(errors: Vector[ValidationError]): Unit =
      val _ = collected ++= errors

    def result[A](value: A): ResolvedValue[A] = ResolvedValue(value, collected.result())

private[core] final class ResolutionBuilder(
    profile: BinaryDistributionProfile,
    options: ResolutionOptions,
    httpTextClient: HttpTextClient
):

  private val remoteResolver                   = RemoteArtifactResolver(httpTextClient)
  private val toolSpecResolver                 = ToolSpecResolver(remoteResolver)
  private val unresolvedVersionStandIn: String = "unresolved"

  /**
   * Resolve `activeEntries`: the plan entries taking part in this run, with manifest indexes.
   *
   * `bystanders` are the host entries left out by `--only`/`--skip`. They are never resolved; only
   * their install directories are compared against the active ones.
   */
  def resolve(
      activeEntries: Vector[IndexedPlanEntry],
      bystanders: Vector[IndexedPlanEntry]
  ): ResolvedValue[ResolvedPlan] =
    val acc                    = ResolvedValue.Accumulator()
    val manifestVars           = acc.record(resolveManifestVars())
    val runtimeAndManifestVars = options.runtimeVariables ++ manifestVars
    val policy                 = acc.record(resolvePolicy(runtimeAndManifestVars))
    val baseVars               = runtimeAndManifestVars + ("appsDir" -> policy.appsDir)
    val activeVersionRefs      = activeEntries.map(_.entry.spec.versionRef).toSet
    val versionResults         = resolveVersions(baseVars, activeVersionRefs)
    val versions               = acc.record(ResolvedValue.sequenceMap(versionResults))
    val tools                  = acc.record(
      resolveTools(activeEntries, baseVars, versions ++ standInVersions(versionResults))
    )
    // Errors must name the manifest position, and a host-excluded or deselected entry shifts the
    // position in `tools`. `sequence` keeps one tool per entry, so the zip stays aligned.
    val indexedTools = tools.zip(activeEntries).map: (tool, indexed) =>
      IndexedResolvedTool(tool, indexed.manifestIndex)
    val bystanderRawDirs = resolveBystanderInstallDirs(bystanders, baseVars)
    acc.recordErrors(InstallDirectoryValidator.validate(policy, indexedTools, bystanderRawDirs))
    acc.recordErrors(SymlinkOwnershipValidator.validate(indexedTools, bystanderRawDirs))
    acc.recordErrors(
      StrictPolicyValidator.validate(profile, policy, indexedTools, activeVersionRefs)
    )
    acc.result(ResolvedPlan(policy, tools, options.redactions))

  // A version source that failed is reported once, at the source. The tools built on it are still
  // checked for their own mistakes, against a stand-in, so that no field repeats the failure as an
  // unresolved ${version}. The stand-in cannot reach an install: the source's error fails the run
  // and the plan value is discarded.
  private def standInVersions(
      versionResults: Vector[(String, ResolvedValue[ResolvedVersion])]
  ): Map[String, ResolvedVersion] = versionResults.collect:
    case (name, version) if version.errors.nonEmpty =>
      name -> ResolvedVersion.Concrete(unresolvedVersionStandIn, None)
  .toMap

  private def resolveManifestVars(): ResolvedValue[Map[String, String]] =
    val rawVars      = profile.spec.vars
    val combinedVars = options.runtimeVariables ++ rawVars
    val resolved     = rawVars.toVector.sortBy(_._1).map:
      case (name, value) =>
        val path = s"spec.vars.$name"
        name -> TemplateInterpolator.interpolate(value, path, combinedVars)
    ResolvedValue.sequenceMap(resolved)

  private def resolvePolicy(vars: Map[String, String]): ResolvedValue[ResolvedPolicy] =
    val acc     = ResolvedValue.Accumulator()
    val appsDir = acc.record(
      TemplateInterpolator.interpolate(profile.spec.policy.appsDir, "spec.policy.appsDir", vars)
    )
    val stateFile = profile.spec.policy.stateFile.map: value =>
      val interpolated = TemplateInterpolator.interpolate(value, "spec.policy.stateFile", vars)
      val resolved     = acc.record(interpolated)
      if interpolated.errors.isEmpty then
        acc.recordErrors(ResolvedPathValidator.stateFile(resolved, "spec.policy.stateFile"))
      resolved
    acc.result(ResolvedPolicy.fromManifest(appsDir, stateFile, profile.spec.policy))

  private def resolveVersions(
      vars: Map[String, String],
      activeVersionRefs: Set[String]
  ): Vector[(String, ResolvedValue[ResolvedVersion])] = profile.spec.versions.toVector
    .filter((name, _) => activeVersionRefs(name))
    .sortBy(_._1)
    .map:
      case (name, source) => name -> resolveVersionSource(name, source, vars)

  // Placed from the manifest alone, without a request: a pinned version stands as written, any
  // other source takes the stand-in. A bystander whose installDir cannot be interpolated cleanly is
  // left out, because it is not part of this run and must not fail it.
  private def resolveBystanderInstallDirs(
      bystanders: Vector[IndexedPlanEntry],
      baseVars: Map[String, String]
  ): Vector[BystanderInstallDir] = bystanders.flatMap: indexed =>
    val entry   = indexed.entry
    val path    = s"spec.plan[${indexed.manifestIndex}].spec.installDir"
    val version = offlineBystanderVersion(entry.spec.versionRef, baseVars)
    val vars    = baseVars + ("version" -> version) + ("tool" -> entry.name.value)
    val result  = TemplateInterpolator.interpolate(entry.spec.installDir, path, vars)
    if result.errors.isEmpty then Some(BystanderInstallDir(entry.name, result.value)) else None

  private def offlineBystanderVersion(versionRef: String, vars: Map[String, String]): String =
    profile.spec.versions.get(versionRef) match
      case Some(VersionSource.Pinned(rawValue)) =>
        val resolved = PlanTemplates.resolvePinnedVersion(versionRef, rawValue, vars)
        if resolved.errors.isEmpty then resolved.value else unresolvedVersionStandIn
      case Some(VersionSource.Dynamic(_, _) | VersionSource.Resolver(_, _)) | None =>
        unresolvedVersionStandIn

  private def resolveVersionSource(
      name: String,
      source: VersionSource,
      vars: Map[String, String]
  ): ResolvedValue[ResolvedVersion] = source match
    case VersionSource.Pinned(value) =>
      val resolved = PlanTemplates.resolvePinnedVersion(name, value, vars)
      ResolvedValue(ResolvedVersion.Concrete(resolved.value, None), resolved.errors)
    case VersionSource.Dynamic(DynamicVersionKind.LatestUrl, note) =>
      ResolvedValue.valid(ResolvedVersion.DynamicLatestUrl(note))
    case VersionSource.Resolver(VersionResolverKind.HttpText, url) =>
      remoteResolver.resolveHttpTextVersion(name, url, vars)

  private def resolveTools(
      entries: Vector[IndexedPlanEntry],
      baseVars: Map[String, String],
      versions: Map[String, ResolvedVersion]
  ): ResolvedValue[Vector[ResolvedTool]] =
    val resolved = entries.map: indexed =>
      toolSpecResolver.resolveTool(indexed.entry, indexed.manifestIndex, baseVars, versions)
    ResolvedValue.sequence(resolved)
