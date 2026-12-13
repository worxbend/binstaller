package binstaller.config

import scala.collection.mutable

private[config] object ProfileValidator:

  /**
   * Full validation for profiles constructed programmatically via
   * [[BinaryDistributionProfile.validated]] without passing through [[ManifestDecoder]].
   *
   * Checks structural non-nullness and required-string invariants first so cross-field validation
   * never throws `NullPointerException` or accepts null/blank fields that YAML decoding rejects.
   */
  def validateProgrammatic(profile: BinaryDistributionProfile): Vector[ValidationError] =
    val structural = StructuralProfileValidator().validate(profile)
    if structural.nonEmpty then structural
    else validate(profile)

  def validate(
      profile: BinaryDistributionProfile,
      failedDecoderPaths: Set[String] = Set.empty
  ): Vector[ValidationError] =
    // A failed decode leaves a placeholder at its path and below it. A check that reads one, or
    // an error that points at one, is about a value the user never wrote.
    def isPlaceholder(path: String): Boolean = ManifestPath.hasAncestorIn(path, failedDecoderPaths)
    val versionRefErrors                     =
      if isPlaceholder("spec.versions") then Vector.empty
      else unknownVersionRefErrors(profile, failedDecoderPaths)
    val sudoErrors =
      if isPlaceholder("spec.policy.allowSudoSymlinks") then Vector.empty
      else sudoSymlinkErrors(profile, failedDecoderPaths)
    val errors = metadataNameErrors(profile) ++
      duplicateToolNameErrors(profile, failedDecoderPaths) ++
      versionRefErrors ++
      sudoErrors ++
      whenSelectorErrors(profile)
    if failedDecoderPaths.isEmpty then errors
    else errors.filterNot(error => isPlaceholder(error.path))

  private def metadataNameErrors(profile: BinaryDistributionProfile): Vector[ValidationError] =
    ToolName.unsafeNameReason(profile.metadata.name)
      .map(reason => ValidationError("metadata.name", s"profile name $reason"))
      .toVector

  private def duplicateToolNameErrors(
      profile: BinaryDistributionProfile,
      failedDecoderPaths: Set[String]
  ): Vector[ValidationError] =
    val plan = profile.spec.plan
    if plan.size <= 1 then Vector.empty
    else
      val counts       = mutable.LinkedHashMap.empty[ToolName, Int]
      var hasDuplicate = false
      var index        = 0
      while index < plan.length do
        if !isPlanEntryNamePlaceholder(index, failedDecoderPaths) then
          val name     = plan(index).name
          val previous = counts.getOrElse(name, 0)
          if previous > 0 then hasDuplicate = true
          counts(name) = previous + 1
        index += 1
      if !hasDuplicate then Vector.empty
      else
        counts.iterator
          .collect:
            case (name, count) if count > 1 =>
              ValidationError("spec.plan", s"duplicate tool name '$name'")
          .toVector

  private def unknownVersionRefErrors(
      profile: BinaryDistributionProfile,
      failedDecoderPaths: Set[String]
  ): Vector[ValidationError] =
    val versionNames = profile.spec.versions.keySet
    profile.spec.plan.zipWithIndex.collect:
      case (entry, index) if !versionNames(entry.spec.versionRef) =>
        val subject = planEntrySubject(entry, index, failedDecoderPaths)
        ValidationError(
          s"spec.plan[$index].spec.versionRef",
          s"$subject references unknown version '${entry.spec.versionRef}'"
        )

  private def sudoSymlinkErrors(
      profile: BinaryDistributionProfile,
      failedDecoderPaths: Set[String]
  ): Vector[ValidationError] = profile.spec.policy.allowSudoSymlinks match
    case PolicyOverride.Enabled  => Vector.empty
    case PolicyOverride.Disabled => profile.spec.plan.zipWithIndex.flatMap:
        case (entry, entryIndex) =>
          if entry.spec.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo) then
            val subject = planEntrySubject(entry, entryIndex, failedDecoderPaths)
            entry.spec.symlinks.zipWithIndex.collect:
              case (symlink, symlinkIndex) if symlink.privilege == SymlinkPrivilege.Sudo =>
                ValidationError(
                  s"spec.plan[$entryIndex].spec.symlinks[$symlinkIndex].sudo",
                  sudoSymlinkPolicyMessage(profile, subject)
                )
          else Vector.empty

  private def planEntrySubject(
      entry: PlanEntry,
      index: Int,
      failedDecoderPaths: Set[String]
  ): String =
    if isPlanEntryNamePlaceholder(index, failedDecoderPaths) then s"plan entry $index"
    else s"tool '${entry.name}'"

  private def isPlanEntryNamePlaceholder(index: Int, failedDecoderPaths: Set[String]): Boolean =
    failedDecoderPaths.nonEmpty &&
      ManifestPath.hasAncestorIn(ManifestPath.planEntryName(index), failedDecoderPaths)

  // A selector outside the vocabulary equals no host, so its entry would be left out of every
  // plan without a message.
  private def whenSelectorErrors(profile: BinaryDistributionProfile): Vector[ValidationError] =
    profile.spec.plan.zipWithIndex.flatMap: (entry, index) =>
      entry.when match
        case None       => Vector.empty
        case Some(when) => invalidWhenSelectors(when, index)

  private def invalidWhenSelectors(when: WhenClause, index: Int): Vector[ValidationError] =
    val invalidFamily = when.os.flatMap(_.family).filter(HostVocabulary.osFamily(_).isEmpty)
    val invalidArch   = when.architecture.filter(HostVocabulary.architecture(_).isEmpty)
    if invalidFamily.isEmpty && invalidArch.isEmpty then Vector.empty
    else
      val path        = s"${ManifestPath.planEntry(index)}.when"
      val familyError = invalidFamily.map(
        unsupportedSelector(s"$path.os.family", _, HostVocabulary.osFamilyExpectation)
      )
      val architectureError = invalidArch.map(
        unsupportedSelector(s"$path.architecture", _, HostVocabulary.architectureExpectation)
      )
      familyError.toVector ++ architectureError.toVector

  private def unsupportedSelector(path: String, value: String, expectation: String)
      : ValidationError =
    ValidationError(path, s"unsupported value '$value', expected $expectation")

  private def sudoSymlinkPolicyMessage(
      profile: BinaryDistributionProfile,
      subject: String
  ): String = profile.spec.policy.mode match
    case PolicyMode.Strict => s"strict-policy[sudo-symlink]: $subject uses a sudo symlink; " +
        "suggestion[allow-sudo-symlinks]: set spec.policy.allowSudoSymlinks: true " +
        "only for reviewed system symlinks"
    case PolicyMode.Developer =>
      s"$subject uses a sudo symlink but policy.allowSudoSymlinks is false"

  private val nonNullMessage    = "value must not be null"
  private val nullMapKeyMessage = "map key must not be null"

  private final class StructuralProfileValidator:
    private val acc = Vector.newBuilder[ValidationError]

    def validate(profile: BinaryDistributionProfile): Vector[ValidationError] =
      requireNonNull(profile.apiVersion, "apiVersion")
      requireNonNull(profile.kind, "kind")
      withNonNull(profile.metadata, "metadata")(validateMetadata)
      withNonNull(profile.spec, "spec")(validateSpec)
      acc.result()

    private def fail(path: String, message: String): Unit =
      val _ = acc += ValidationError(path, message)

    private def requireNonNull(value: AnyRef, path: String): Unit =
      if value == null then fail(path, nonNullMessage)

    private def withNonNull[A <: AnyRef](value: A, path: String)(onPresent: A => Unit): Unit =
      if value == null then fail(path, nonNullMessage)
      else onPresent(value)

    private def requireNonBlankString(value: String, path: String): Unit =
      if value == null then fail(path, "required string must not be null")
      else if value.trim.isEmpty then fail(path, "required string must not be empty")

    private def requireOption(opt: Option[AnyRef], path: String): Unit =
      requireOption(opt, path)(_ => ())

    private def requireOption[A <: AnyRef](opt: Option[A], path: String)(onSome: A => Unit): Unit =
      withNonNull(opt, path): present =>
        present.foreach(withNonNull(_, path)(onSome))

    private def requireStringMap(
        map: Map[String, String],
        path: String
    ): Unit = withNonNull(map, path): entries =>
      entries.foreach: (key, value) =>
        if key == null then fail(path, nullMapKeyMessage)
        else requireNonNull(value, s"$path.$key")

    private def validateMetadata(metadata: ManifestMetadata): Unit =
      requireNonNull(metadata.name, "metadata.name")
      requireStringMap(metadata.labels, "metadata.labels")
      requireStringMap(metadata.annotations, "metadata.annotations")

    private def validateSpec(spec: ProfileSpec): Unit =
      withNonNull(spec.policy, "spec.policy")(validatePolicy)
      requireStringMap(spec.vars, "spec.vars")
      withNonNull(spec.versions, "spec.versions")(validateVersions)
      withNonNull(spec.plan, "spec.plan")(validatePlan)

    private def validatePolicy(policy: InstallPolicy): Unit =
      requireNonNull(policy.mode, "spec.policy.mode")
      requireNonNull(policy.continueOnError, "spec.policy.continueOnError")
      requireNonBlankString(policy.appsDir, "spec.policy.appsDir")
      requireNonNull(policy.allowSudoSymlinks, "spec.policy.allowSudoSymlinks")
      requireOption(policy.allowDynamicLatestUrls, "spec.policy.allowDynamicLatestUrls")
      requireOption(policy.allowMissingChecksums, "spec.policy.allowMissingChecksums")
      requireOption(policy.stateFile, "spec.policy.stateFile")

    private def validateVersions(versions: Map[String, VersionSource]): Unit = versions.foreach:
      (name, source) =>
        if name == null then fail("spec.versions", nullMapKeyMessage)
        else validateVersionSource(source, s"spec.versions.$name")

    private def validateVersionSource(source: VersionSource, path: String): Unit =
      withNonNull(source, path):
        case VersionSource.Pinned(value)       => requireNonNull(value, path)
        case VersionSource.Dynamic(kind, note) =>
          requireNonNull(kind, s"$path.dynamic.type")
          requireOption(note, s"$path.dynamic.note")
        case VersionSource.Resolver(kind, url) =>
          requireNonNull(kind, s"$path.resolver.type")
          requireNonBlankString(url, s"$path.resolver.url")

    private def validatePlan(plan: Vector[PlanEntry]): Unit = plan.zipWithIndex.foreach:
      (entry, idx) =>
        validatePlanEntry(entry, idx)

    private def validatePlanEntry(entry: PlanEntry, idx: Int): Unit =
      val entryPath = ManifestPath.planEntry(idx)
      withNonNull(entry, entryPath): present =>
        requireNonNull(present.name, ManifestPath.planEntryName(idx))
        requireNonNull(present.kind, s"$entryPath.kind")
        requireOption(present.description, s"$entryPath.description")
        requireOption(present.when, s"$entryPath.when")(validateWhen(_, s"$entryPath.when"))
        withNonNull(present.spec, s"$entryPath.spec")(validateToolSpec(_, s"$entryPath.spec"))

    private def validateToolSpec(spec: BinaryToolSpec, path: String): Unit =
      requireNonBlankString(spec.versionRef, s"$path.versionRef")
      requireNonBlankString(spec.installDir, s"$path.installDir")
      validateCreateDirectories(spec.createDirectories, s"$path.createDirectories")
      withNonNull(spec.download, s"$path.download")(validateDownload(_, s"$path.download"))
      validateExecutables(spec.executables, s"$path.executables")
      validateSymlinks(spec.symlinks, s"$path.symlinks")

    private def validateCreateDirectories(dirs: Vector[String], path: String): Unit =
      withNonNull(dirs, path): entries =>
        entries.zipWithIndex.foreach: (dir, idx) =>
          requireNonNull(dir, s"$path[$idx]")

    private def validateDownload(download: DownloadSpec, path: String): Unit =
      requireNonBlankString(download.url, s"$path.url")
      requireNonBlankString(download.filename, s"$path.filename")
      requireOption(download.checksum, s"$path.checksum")(validateChecksum(_, s"$path.checksum"))
      requireOption(download.archive, s"$path.archive")(validateArchive(_, s"$path.archive"))

    private def validateChecksum(checksum: ChecksumSpec, path: String): Unit =
      requireNonNull(checksum.algorithm, s"$path.algorithm")
      withNonNull(checksum.source, path):
        case ChecksumSource.Literal(digest)      => requireNonNull(digest, s"$path.value")
        case ChecksumSource.Discovery(discovery) =>
          validateChecksumDiscovery(discovery, s"$path.discover")

    private def validateChecksumDiscovery(discovery: ChecksumDiscoverySpec, path: String): Unit =
      withNonNull(discovery, path): present =>
        requireNonNull(present.kind, s"$path.type")
        requireNonBlankString(present.url, s"$path.url")
        requireOption(present.file, s"$path.file")

    private def validateArchive(archive: ArchiveSpec, path: String): Unit =
      requireNonNull(archive.archiveType, s"$path.type")
      withNonNull(archive.extract, s"$path.extract"): extract =>
        validateExtractMappings(extract.files, s"$path.extract.files")
        validateExtractMappings(extract.directories, s"$path.extract.directories")

    private def validateExtractMappings(mappings: Vector[ExtractMapping], path: String): Unit =
      withNonNull(mappings, path): entries =>
        entries.zipWithIndex.foreach: (mapping, idx) =>
          val itemPath = s"$path[$idx]"
          withNonNull(mapping, itemPath): present =>
            requireNonBlankString(present.from, s"$itemPath.from")
            requireNonBlankString(present.to, s"$itemPath.to")

    private def validateExecutables(executables: Vector[ExecutableSpec], path: String): Unit =
      withNonNull(executables, path): entries =>
        entries.zipWithIndex.foreach: (exe, idx) =>
          val itemPath = s"$path[$idx]"
          withNonNull(exe, itemPath): present =>
            requireNonBlankString(present.path, s"$itemPath.path")
            requireOption(present.mode, s"$itemPath.mode")

    private def validateSymlinks(symlinks: Vector[SymlinkSpec], path: String): Unit =
      withNonNull(symlinks, path): entries =>
        entries.zipWithIndex.foreach: (link, idx) =>
          val itemPath = s"$path[$idx]"
          withNonNull(link, itemPath): present =>
            requireNonBlankString(present.path, s"$itemPath.path")
            requireNonBlankString(present.target, s"$itemPath.target")
            requireNonNull(present.privilege, s"$itemPath.sudo")

    private def validateWhen(when: WhenClause, path: String): Unit =
      requireOption(when.os, s"$path.os"): os =>
        requireOption(os.family, s"$path.os.family")
      requireOption(when.architecture, s"$path.architecture")
