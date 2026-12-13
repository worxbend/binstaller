package binstaller.core

import binstaller.config.ArchiveSpec
import binstaller.config.BinaryDistributionProfile
import binstaller.config.BinaryToolSpec
import binstaller.config.ChecksumSource
import binstaller.config.ChecksumSpec
import binstaller.config.DownloadSpec
import binstaller.config.DynamicVersionKind
import binstaller.config.ExtractMapping
import binstaller.config.PlanEntry
import binstaller.config.ValidationError
import binstaller.config.VersionResolverKind
import binstaller.config.VersionSource

import scala.collection.immutable.VectorMap

/** Resolver for converting typed manifests into executable plans. */
object PlanResolver:

  /** Resolve variables, versions, URLs, install directories, and selected archive mappings. */
  def resolve(
      profile: BinaryDistributionProfile,
      options: ResolutionOptions,
      httpTextClient: HttpTextClient
  ): Either[ResolvePlanError.ValidationFailed, ResolvedPlan] = validated(
    ResolutionBuilder(profile, options, httpTextClient)
      .resolve(ToolSelector.hostEntries(profile.spec.plan, options.hostPlatform), Vector.empty)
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
    ToolSelector.select(profile.spec.plan, options.hostPlatform, selection).flatMap: selected =>
      val selectedIndexes = selected.map(_._2).toSet
      val bystanders      = ToolSelector.hostEntries(profile.spec.plan, options.hostPlatform)
        .filterNot((_, index) => selectedIndexes(index))
      validated(ResolutionBuilder(profile, options, httpTextClient).resolve(selected, bystanders))

  private def validated(
      resolved: ResolvedValue[ResolvedPlan]
  ): Either[ResolvePlanError.ValidationFailed, ResolvedPlan] =
    if resolved.errors.isEmpty then Right(resolved.value)
    else Left(ResolvePlanError.ValidationFailed(resolved.errors))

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
  private val unresolvedVersionStandIn: String = "unresolved"

  /**
   * Resolve `activeEntries`: the plan entries taking part in this run, with manifest indexes.
   *
   * `bystanders` are the host entries left out by `--only`/`--skip`. They are never resolved; only
   * their install directories are compared against the active ones.
   */
  def resolve(
      activeEntries: Vector[(PlanEntry, Int)],
      bystanders: Vector[(PlanEntry, Int)]
  ): ResolvedValue[ResolvedPlan] =
    val acc                    = ResolvedValue.Accumulator()
    val manifestVars           = acc.record(resolveManifestVars())
    val runtimeAndManifestVars = options.runtimeVariables ++ manifestVars
    val policy                 = acc.record(resolvePolicy(runtimeAndManifestVars))
    val baseVars               = runtimeAndManifestVars + ("appsDir" -> policy.appsDir)
    val activeVersionRefs      = activeEntries.map(_._1.spec.versionRef).toSet
    val versionResults         = resolveVersions(baseVars, activeVersionRefs)
    val versions               = acc.record(ResolvedValue.sequenceMap(versionResults))
    val tools                  = acc.record(
      resolveTools(activeEntries, baseVars, versions ++ standInVersions(versionResults))
    )
    // Errors must name the manifest position, and a host-excluded or deselected entry shifts the
    // position in `tools`. `sequence` keeps one tool per entry, so the zip stays aligned.
    val indexedTools = tools.zip(activeEntries.map(_._2))
    acc.recordErrors(
      InstallDirectoryValidator.validate(
        policy,
        indexedTools,
        bystanders,
        baseVars,
        profile,
        unresolvedVersionStandIn
      )
    )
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
    val resolved     = rawVars.toVector.map:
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
  ): Vector[(String, ResolvedValue[ResolvedVersion])] =
    profile.spec.versions.toVector.filter((name, _) => activeVersionRefs(name)).map:
      case (name, source) => name -> resolveVersionSource(name, source, vars)

  private def resolveVersionSource(
      name: String,
      source: VersionSource,
      vars: Map[String, String]
  ): ResolvedValue[ResolvedVersion] = source match
    case VersionSource.Pinned(value) =>
      val path     = s"spec.versions.$name"
      val resolved = TemplateInterpolator.interpolate(value, path, vars)
      val errors   =
        if resolved.errors.nonEmpty then resolved.errors
        else PlanTemplates.concreteVersionErrors(resolved.value, path, name)
      ResolvedValue(ResolvedVersion.Concrete(resolved.value, None), errors)
    case VersionSource.Dynamic(DynamicVersionKind.LatestUrl, note) =>
      ResolvedValue.valid(ResolvedVersion.DynamicLatestUrl(note))
    case VersionSource.Resolver(VersionResolverKind.HttpText, url) =>
      remoteResolver.resolveHttpTextVersion(name, url, vars)

  private def resolveTools(
      entries: Vector[(PlanEntry, Int)],
      baseVars: Map[String, String],
      versions: Map[String, ResolvedVersion]
  ): ResolvedValue[Vector[ResolvedTool]] =
    val resolved = entries.map:
      case (entry, index) => resolveTool(entry, index, baseVars, versions)
    ResolvedValue.sequence(resolved)

  private def resolveTool(
      entry: PlanEntry,
      index: Int,
      baseVars: Map[String, String],
      versions: Map[String, ResolvedVersion]
  ): ResolvedValue[ResolvedTool] =
    val acc         = ResolvedValue.Accumulator()
    val spec        = entry.spec
    val version     = versions.getOrElse(spec.versionRef, ResolvedVersion.Concrete(""))
    val versionVars = concreteVersionVars(version)
    val vars        = baseVars ++ versionVars + ("tool" -> entry.name.value)
    val specPath    = s"spec.plan[$index].spec"
    val installDir  =
      acc.record(PlanTemplates.resolve(spec.installDir, s"$specPath.installDir", vars, version))
    val localVars         = vars + ("installDir" -> installDir)
    val createDirectories = acc.record(resolveStringVector(
      spec.createDirectories,
      s"$specPath.createDirectories",
      localVars,
      version
    ))
    val download    = acc.record(resolveDownload(spec.download, specPath, localVars, version))
    val executables = acc.record(resolveExecutables(spec, specPath, localVars, version))
    val symlinks    = acc.record(resolveSymlinks(spec, specPath, localVars, version, installDir))
    acc.recordErrors(directBinaryExecutableErrors(spec, specPath))

    acc.result(
      ResolvedTool(
        name = entry.name,
        description = entry.description,
        version = version,
        installDir = installDir,
        createDirectories = createDirectories,
        download = download,
        executables = executables,
        symlinks = symlinks
      )
    )

  // A direct-binary tool (no archive) stages the single downloaded file at exactly one executable
  // path, so any other count can never install: catch it at plan time with clear guidance instead
  // of the misleading "missing executable" failure the install pass would otherwise emit.
  private def directBinaryExecutableErrors(
      spec: BinaryToolSpec,
      specPath: String
  ): Vector[ValidationError] =
    if spec.download.archive.isDefined || spec.executables.size == 1 then Vector.empty
    else
      Vector(ValidationError(
        s"$specPath.executables",
        s"a direct binary tool without an archive must declare exactly one executable " +
          s"(got ${spec.executables.size}); use symlinks to expose it under additional names"
      ))

  private def concreteVersionVars(version: ResolvedVersion): Map[String, String] = version match
    case ResolvedVersion.Concrete(value, _) if value.nonEmpty => Map("version" -> value)
    case ResolvedVersion.Concrete(_, _) | ResolvedVersion.DynamicLatestUrl(_) => Map.empty

  private def resolveDownload(
      download: DownloadSpec,
      specPath: String,
      vars: Map[String, String],
      version: ResolvedVersion
  ): ResolvedValue[ResolvedDownload] =
    val acc  = ResolvedValue.Accumulator()
    val path = s"$specPath.download"
    val url  = acc.record(
      PlanTemplates.resolve(download.url, s"$path.url", vars, version, PlanTemplates.httpsUrlErrors)
    )
    val filename = acc.record(PlanTemplates.resolve(
      download.filename,
      s"$path.filename",
      vars,
      version,
      ResolvedPathValidator.downloadFilename
    ))
    val checksum = acc.record(resolveChecksum(download.checksum, path, vars, version, filename))
    val archive  = acc.record(resolveArchive(download.archive, path, vars, version))
    acc.result(ResolvedDownload(url, filename, checksum, archive))

  private def resolveChecksum(
      checksum: Option[ChecksumSpec],
      downloadPath: String,
      vars: Map[String, String],
      version: ResolvedVersion,
      resolvedFilename: String
  ): ResolvedValue[Option[ResolvedChecksum]] = checksum match
    case None        => ResolvedValue.valid(None)
    case Some(value) => value.source match
        case ChecksumSource.Literal(literal) => ResolvedValue.valid(Some(ResolvedChecksum(
            value.algorithm,
            literal,
            ResolvedChecksumSource.Configured
          )))
        case ChecksumSource.Discovery(discovery) => remoteResolver.resolveDiscoveredChecksum(
            value,
            discovery,
            downloadPath,
            vars,
            version,
            resolvedFilename
          )

  private def resolveArchive(
      archive: Option[ArchiveSpec],
      downloadPath: String,
      vars: Map[String, String],
      version: ResolvedVersion
  ): ResolvedValue[Option[ResolvedArchive]] = archive match
    case None        => ResolvedValue.valid(None)
    case Some(value) =>
      val acc   = ResolvedValue.Accumulator()
      val files = acc.record(resolveExtractMappings(
        value.extract.files,
        s"$downloadPath.archive.extract.files",
        vars,
        version,
        ResolvedPathValidator.installRelativePath
      ))
      val directories = acc.record(resolveExtractMappings(
        value.extract.directories,
        s"$downloadPath.archive.extract.directories",
        vars,
        version,
        ResolvedPathValidator.archivePath
      ))
      acc.result(Some(ResolvedArchive(value, files, directories)))

  // A file mapping names a file on both sides. Only a directory mapping may name the current
  // directory: the archive root as its source, the install directory as its target.
  private def resolveExtractMappings(
      mappings: Vector[ExtractMapping],
      path: String,
      vars: Map[String, String],
      version: ResolvedVersion,
      validatePath: (String, String, String) => Vector[ValidationError]
  ): ResolvedValue[Vector[ResolvedExtractMapping]] =
    val resolved = mappings.zipWithIndex.map:
      case (mapping, index) =>
        val acc      = ResolvedValue.Accumulator()
        val fromPath = s"$path[$index].from"
        val toPath   = s"$path[$index].to"
        val from     = acc.record(PlanTemplates.resolve(
          mapping.from,
          fromPath,
          vars,
          version,
          validatePath(_, _, "archive source")
        ))
        val to = acc.record(PlanTemplates.resolve(
          mapping.to,
          toPath,
          vars,
          version,
          validatePath(_, _, "archive target")
        ))
        acc.result(ResolvedExtractMapping(from, to))
    ResolvedValue.sequence(resolved)

  private def resolveExecutables(
      spec: BinaryToolSpec,
      specPath: String,
      vars: Map[String, String],
      version: ResolvedVersion
  ): ResolvedValue[Vector[ResolvedExecutable]] =
    val resolved = spec.executables.zipWithIndex.map:
      case (executable, index) =>
        val path  = s"$specPath.executables[$index].path"
        val value = PlanTemplates.resolve(
          executable.path,
          path,
          vars,
          version,
          ResolvedPathValidator.installRelativePath(_, _, "executable path")
        )
        ResolvedValue(ResolvedExecutable(value.value, executable.mode), value.errors)
    ResolvedValue.sequence(resolved)

  private def resolveSymlinks(
      spec: BinaryToolSpec,
      specPath: String,
      vars: Map[String, String],
      version: ResolvedVersion,
      installDir: String
  ): ResolvedValue[Vector[ResolvedSymlink]] =
    val resolved = spec.symlinks.zipWithIndex.map:
      case (symlink, index) =>
        val acc        = ResolvedValue.Accumulator()
        val pathPath   = s"$specPath.symlinks[$index].path"
        val targetPath = s"$specPath.symlinks[$index].target"
        val path       = PlanTemplates.resolve(
          symlink.path,
          pathPath,
          vars,
          version,
          ResolvedPathValidator.symlinkPath(_, _, installDir, symlink.privilege)
        )
        val target = PlanTemplates.resolve(
          symlink.target,
          targetPath,
          vars,
          version,
          ResolvedPathValidator.symlinkTarget(_, _, installDir)
        )
        val resolvedSymlink =
          ResolvedSymlink(acc.record(path), acc.record(target), symlink.privilege)
        // Comparing the ends means anything only once each end resolved on its own.
        if path.errors.isEmpty && target.errors.isEmpty then
          acc.recordErrors(
            ResolvedPathValidator.distinctSymlinkEnds(resolvedSymlink, pathPath, installDir)
          )
        acc.result(resolvedSymlink)
    ResolvedValue.sequence(resolved)

  private def resolveStringVector(
      values: Vector[String],
      path: String,
      vars: Map[String, String],
      version: ResolvedVersion
  ): ResolvedValue[Vector[String]] =
    val resolved = values.zipWithIndex.map:
      case (value, index) =>
        val itemPath = s"$path[$index]"
        PlanTemplates.resolve(
          value,
          itemPath,
          vars,
          version,
          ResolvedPathValidator.installRelativePath(_, _, "create directory path")
        )
    ResolvedValue.sequence(resolved)
