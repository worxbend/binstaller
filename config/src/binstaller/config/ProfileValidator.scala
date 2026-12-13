package binstaller.config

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
    def isPlaceholder(path: String): Boolean =
      failedDecoderPaths.exists(ManifestPath.isAtOrUnder(path, _))
    val versionRefErrors =
      if isPlaceholder("spec.versions") then Vector.empty
      else unknownVersionRefErrors(profile, isPlaceholder)
    val sudoErrors =
      if isPlaceholder("spec.policy.allowSudoSymlinks") then Vector.empty
      else sudoSymlinkErrors(profile, isPlaceholder)
    val errors = metadataNameErrors(profile) ++
      duplicateToolNameErrors(profile, isPlaceholder) ++
      versionRefErrors ++
      sudoErrors ++
      whenSelectorErrors(profile)
    errors.filterNot(error => isPlaceholder(error.path))

  private def metadataNameErrors(profile: BinaryDistributionProfile): Vector[ValidationError] =
    ToolName.unsafeNameReason(profile.metadata.name)
      .map(reason => ValidationError("metadata.name", s"profile name $reason"))
      .toVector

  private def duplicateToolNameErrors(
      profile: BinaryDistributionProfile,
      isPlaceholder: String => Boolean
  ): Vector[ValidationError] = profile.spec.plan.zipWithIndex
    .collect:
      case (entry, index) if !isPlaceholder(ManifestPath.planEntryName(index)) =>
        entry.name -> index
    .groupBy((name, _) => name)
    .toVector
    .sortBy((_, entries) =>
      entries.iterator.map((_, index) => index).minOption.getOrElse(Int.MaxValue)
    )
    .collect:
      case (name, entries) if entries.size > 1 =>
        ValidationError("spec.plan", s"duplicate tool name '$name'")

  private def unknownVersionRefErrors(
      profile: BinaryDistributionProfile,
      isPlaceholder: String => Boolean
  ): Vector[ValidationError] =
    val versionNames = profile.spec.versions.keySet
    profile.spec.plan.zipWithIndex.collect:
      case (entry, index) if !versionNames(entry.spec.versionRef) =>
        val subject = planEntrySubject(entry, index, isPlaceholder)
        ValidationError(
          s"spec.plan[$index].spec.versionRef",
          s"$subject references unknown version '${entry.spec.versionRef}'"
        )

  private def sudoSymlinkErrors(
      profile: BinaryDistributionProfile,
      isPlaceholder: String => Boolean
  ): Vector[ValidationError] = profile.spec.policy.allowSudoSymlinks match
    case PolicyOverride.Enabled  => Vector.empty
    case PolicyOverride.Disabled => profile.spec.plan.zipWithIndex.flatMap:
        case (entry, entryIndex) =>
          val subject = planEntrySubject(entry, entryIndex, isPlaceholder)
          entry.spec.symlinks.zipWithIndex.collect:
            case (symlink, symlinkIndex) if symlink.privilege == SymlinkPrivilege.Sudo =>
              ValidationError(
                s"spec.plan[$entryIndex].spec.symlinks[$symlinkIndex].sudo",
                sudoSymlinkPolicyMessage(profile, subject)
              )

  private def planEntrySubject(
      entry: PlanEntry,
      index: Int,
      isPlaceholder: String => Boolean
  ): String =
    if isPlaceholder(ManifestPath.planEntryName(index)) then s"plan entry $index"
    else s"tool '${entry.name}'"

  // A selector outside the vocabulary equals no host, so its entry would be left out of every
  // plan without a message.
  private def whenSelectorErrors(profile: BinaryDistributionProfile): Vector[ValidationError] =
    profile.spec.plan.zipWithIndex.flatMap: (entry, index) =>
      val path        = s"${ManifestPath.planEntry(index)}.when"
      val familyError = entry.when.flatMap(_.os).flatMap(_.family)
        .filter(HostVocabulary.osFamily(_).isEmpty)
        .map(unsupportedSelector(s"$path.os.family", _, HostVocabulary.osFamilyExpectation))
      val architectureError = entry.when.flatMap(_.architecture)
        .filter(HostVocabulary.architecture(_).isEmpty)
        .map(unsupportedSelector(s"$path.architecture", _, HostVocabulary.architectureExpectation))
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
      val _ = requireNonNull(profile.apiVersion, "apiVersion")
      val _ = requireNonNull(profile.kind, "kind")
      if requireNonNull(profile.metadata, "metadata") then validateMetadata(profile.metadata)
      if requireNonNull(profile.spec, "spec") then validateSpec(profile.spec)
      acc.result()

    private def fail(path: String, message: String): Unit =
      val _ = acc += ValidationError(path, message)

    private def requireNonNull(value: AnyRef, path: String): Boolean =
      if value == null then
        fail(path, nonNullMessage)
        false
      else true

    private def requireNonBlankString(value: String, path: String): Unit =
      if value == null then fail(path, "required string must not be null")
      else if value.trim.isEmpty then fail(path, "required string must not be empty")

    private def requireOption[A <: AnyRef](opt: Option[A], path: String)(onSome: A => Unit): Unit =
      if requireNonNull(opt, path) then
        opt.foreach: inner =>
          if requireNonNull(inner, path) then onSome(inner)

    private def requireStringMap(
        map: Map[String, String],
        path: String
    ): Unit = if requireNonNull(map, path) then
      map.foreach: (key, value) =>
        if key == null then fail(path, nullMapKeyMessage)
        else
          val _ = requireNonNull(value, s"$path.$key")

    private def validateMetadata(metadata: ManifestMetadata): Unit =
      val _ = requireNonNull(metadata.name, "metadata.name")
      requireStringMap(metadata.labels, "metadata.labels")
      requireStringMap(metadata.annotations, "metadata.annotations")

    private def validateSpec(spec: ProfileSpec): Unit =
      if requireNonNull(spec.policy, "spec.policy") then validatePolicy(spec.policy)
      requireStringMap(spec.vars, "spec.vars")
      if requireNonNull(spec.versions, "spec.versions") then validateVersions(spec.versions)
      if requireNonNull(spec.plan, "spec.plan") then validatePlan(spec.plan)

    private def validatePolicy(policy: InstallPolicy): Unit =
      val _ = requireNonNull(policy.mode, "spec.policy.mode")
      val _ = requireNonNull(policy.continueOnError, "spec.policy.continueOnError")
      requireNonBlankString(policy.appsDir, "spec.policy.appsDir")
      val _ = requireNonNull(policy.allowSudoSymlinks, "spec.policy.allowSudoSymlinks")
      requireOption(policy.allowDynamicLatestUrls, "spec.policy.allowDynamicLatestUrls")(_ => ())
      requireOption(policy.allowMissingChecksums, "spec.policy.allowMissingChecksums")(_ => ())
      requireOption(policy.stateFile, "spec.policy.stateFile")(_ => ())

    private def validateVersions(versions: Map[String, VersionSource]): Unit = versions.foreach:
      (name, source) =>
        if name == null then fail("spec.versions", nullMapKeyMessage)
        else validateVersionSource(source, s"spec.versions.$name")

    private def validateVersionSource(source: VersionSource, path: String): Unit =
      if requireNonNull(source, path) then
        source match
          case VersionSource.Pinned(value)       => val _ = requireNonNull(value, path)
          case VersionSource.Dynamic(kind, note) =>
            val _ = requireNonNull(kind, s"$path.dynamic.type")
            requireOption(note, s"$path.dynamic.note")(_ => ())
          case VersionSource.Resolver(kind, url) =>
            val _ = requireNonNull(kind, s"$path.resolver.type")
            requireNonBlankString(url, s"$path.resolver.url")

    private def validatePlan(plan: Vector[PlanEntry]): Unit = plan.zipWithIndex.foreach:
      (entry, idx) =>
        validatePlanEntry(entry, idx)

    private def validatePlanEntry(entry: PlanEntry, idx: Int): Unit =
      val entryPath = ManifestPath.planEntry(idx)
      if requireNonNull(entry, entryPath) then
        val _ = requireNonNull(entry.name, ManifestPath.planEntryName(idx))
        val _ = requireNonNull(entry.kind, s"$entryPath.kind")
        requireOption(entry.description, s"$entryPath.description")(_ => ())
        requireOption(entry.when, s"$entryPath.when")(validateWhen(_, s"$entryPath.when"))
        if requireNonNull(entry.spec, s"$entryPath.spec") then
          validateToolSpec(entry.spec, s"$entryPath.spec")

    private def validateToolSpec(spec: BinaryToolSpec, path: String): Unit =
      requireNonBlankString(spec.versionRef, s"$path.versionRef")
      requireNonBlankString(spec.installDir, s"$path.installDir")
      validateCreateDirectories(spec.createDirectories, s"$path.createDirectories")
      if requireNonNull(spec.download, s"$path.download") then
        validateDownload(spec.download, s"$path.download")
      validateExecutables(spec.executables, s"$path.executables")
      validateSymlinks(spec.symlinks, s"$path.symlinks")

    private def validateCreateDirectories(dirs: Vector[String], path: String): Unit =
      if requireNonNull(dirs, path) then
        dirs.zipWithIndex.foreach: (dir, idx) =>
          val _ = requireNonNull(dir, s"$path[$idx]")

    private def validateDownload(download: DownloadSpec, path: String): Unit =
      requireNonBlankString(download.url, s"$path.url")
      requireNonBlankString(download.filename, s"$path.filename")
      requireOption(download.checksum, s"$path.checksum")(validateChecksum(_, s"$path.checksum"))
      requireOption(download.archive, s"$path.archive")(validateArchive(_, s"$path.archive"))

    private def validateChecksum(checksum: ChecksumSpec, path: String): Unit =
      val _ = requireNonNull(checksum.algorithm, s"$path.algorithm")
      if requireNonNull(checksum.source, path) then
        checksum.source match
          case ChecksumSource.Literal(digest)      => val _ = requireNonNull(digest, s"$path.value")
          case ChecksumSource.Discovery(discovery) =>
            validateChecksumDiscovery(discovery, s"$path.discover")

    private def validateChecksumDiscovery(discovery: ChecksumDiscoverySpec, path: String): Unit =
      if requireNonNull(discovery, path) then
        val _ = requireNonNull(discovery.kind, s"$path.type")
        requireNonBlankString(discovery.url, s"$path.url")
        requireOption(discovery.file, s"$path.file")(_ => ())

    private def validateArchive(archive: ArchiveSpec, path: String): Unit =
      val _ = requireNonNull(archive.archiveType, s"$path.type")
      if requireNonNull(archive.extract, s"$path.extract") then
        validateExtractMappings(archive.extract.files, s"$path.extract.files")
        validateExtractMappings(archive.extract.directories, s"$path.extract.directories")

    private def validateExtractMappings(mappings: Vector[ExtractMapping], path: String): Unit =
      if requireNonNull(mappings, path) then
        mappings.zipWithIndex.foreach: (mapping, idx) =>
          val itemPath = s"$path[$idx]"
          if requireNonNull(mapping, itemPath) then
            requireNonBlankString(mapping.from, s"$itemPath.from")
            requireNonBlankString(mapping.to, s"$itemPath.to")

    private def validateExecutables(executables: Vector[ExecutableSpec], path: String): Unit =
      if requireNonNull(executables, path) then
        executables.zipWithIndex.foreach: (exe, idx) =>
          val itemPath = s"$path[$idx]"
          if requireNonNull(exe, itemPath) then
            requireNonBlankString(exe.path, s"$itemPath.path")
            requireOption(exe.mode, s"$itemPath.mode")(_ => ())

    private def validateSymlinks(symlinks: Vector[SymlinkSpec], path: String): Unit =
      if requireNonNull(symlinks, path) then
        symlinks.zipWithIndex.foreach: (link, idx) =>
          val itemPath = s"$path[$idx]"
          if requireNonNull(link, itemPath) then
            requireNonBlankString(link.path, s"$itemPath.path")
            requireNonBlankString(link.target, s"$itemPath.target")
            val _ = requireNonNull(link.privilege, s"$itemPath.sudo")

    private def validateWhen(when: WhenClause, path: String): Unit =
      requireOption(when.os, s"$path.os"): os =>
        requireOption(os.family, s"$path.os.family")(_ => ())
      requireOption(when.architecture, s"$path.architecture")(_ => ())
