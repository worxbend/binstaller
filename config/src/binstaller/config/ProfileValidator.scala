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
    val structural = structuralErrors(profile)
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

  private def structuralErrors(profile: BinaryDistributionProfile): Vector[ValidationError] =
    val acc = Vector.newBuilder[ValidationError]

    def fail(path: String, message: String): Unit =
      val _ = acc += ValidationError(path, message)

    def requireNonNull(value: AnyRef, path: String): Boolean =
      if value == null then
        fail(path, "value must not be null")
        false
      else true

    def requireNonBlankString(value: String, path: String): Unit =
      if value == null then fail(path, "required string must not be null")
      else if value.trim.isEmpty then fail(path, "required string must not be empty")

    def requireOption[A <: AnyRef](opt: Option[A], path: String)(onSome: A => Unit): Unit =
      if opt == null then fail(path, "value must not be null")
      else
        opt.foreach: inner =>
          if inner == null then fail(path, "value must not be null")
          else onSome(inner)

    def requireStringMap(map: Map[String, String], path: String): Unit =
      if requireNonNull(map, path) then
        map.foreach: (key, value) =>
          if key == null then fail(path, "map key must not be null")
          else if value == null then fail(s"$path.$key", "value must not be null")

    def validateExtractMappings(mappings: Vector[ExtractMapping], path: String): Unit =
      if requireNonNull(mappings, path) then
        mappings.zipWithIndex.foreach: (mapping, idx) =>
          val itemPath = s"$path[$idx]"
          if requireNonNull(mapping, itemPath) then
            requireNonBlankString(mapping.from, s"$itemPath.from")
            requireNonBlankString(mapping.to, s"$itemPath.to")

    def validateChecksum(checksum: ChecksumSpec, path: String): Unit =
      val _ = requireNonNull(checksum.algorithm, s"$path.algorithm")
      if requireNonNull(checksum.source, path) then
        checksum.source match
          case ChecksumSource.Literal(digest)      => val _ = requireNonNull(digest, s"$path.value")
          case ChecksumSource.Discovery(discovery) =>
            val discoverPath = s"$path.discover"
            if requireNonNull(discovery, discoverPath) then
              val _ = requireNonNull(discovery.kind, s"$discoverPath.type")
              requireNonBlankString(discovery.url, s"$discoverPath.url")
              requireOption(discovery.file, s"$discoverPath.file")(_ => ())

    def validateArchive(archive: ArchiveSpec, path: String): Unit =
      val _ = requireNonNull(archive.archiveType, s"$path.type")
      if requireNonNull(archive.extract, s"$path.extract") then
        validateExtractMappings(archive.extract.files, s"$path.extract.files")
        validateExtractMappings(archive.extract.directories, s"$path.extract.directories")

    def validateToolSpec(spec: BinaryToolSpec, path: String): Unit =
      requireNonBlankString(spec.versionRef, s"$path.versionRef")
      requireNonBlankString(spec.installDir, s"$path.installDir")
      if requireNonNull(spec.createDirectories, s"$path.createDirectories") then
        spec.createDirectories.zipWithIndex.foreach: (dir, idx) =>
          val _ = requireNonNull(dir, s"$path.createDirectories[$idx]")
      if requireNonNull(spec.download, s"$path.download") then
        val dlPath = s"$path.download"
        requireNonBlankString(spec.download.url, s"$dlPath.url")
        requireNonBlankString(spec.download.filename, s"$dlPath.filename")
        requireOption(spec.download.checksum, s"$dlPath.checksum")(
          validateChecksum(_, s"$dlPath.checksum")
        )
        requireOption(spec.download.archive, s"$dlPath.archive")(
          validateArchive(_, s"$dlPath.archive")
        )
      if requireNonNull(spec.executables, s"$path.executables") then
        spec.executables.zipWithIndex.foreach: (exe, idx) =>
          val itemPath = s"$path.executables[$idx]"
          if requireNonNull(exe, itemPath) then
            requireNonBlankString(exe.path, s"$itemPath.path")
            requireOption(exe.mode, s"$itemPath.mode")(_ => ())
      if requireNonNull(spec.symlinks, s"$path.symlinks") then
        spec.symlinks.zipWithIndex.foreach: (link, idx) =>
          val itemPath = s"$path.symlinks[$idx]"
          if requireNonNull(link, itemPath) then
            requireNonBlankString(link.path, s"$itemPath.path")
            requireNonBlankString(link.target, s"$itemPath.target")
            val _ = requireNonNull(link.privilege, s"$itemPath.sudo")

    def validateWhen(when: WhenClause, path: String): Unit =
      requireOption(when.os, s"$path.os"): os =>
        requireOption(os.family, s"$path.os.family")(_ => ())
      requireOption(when.architecture, s"$path.architecture")(_ => ())

    val _ = requireNonNull(profile.apiVersion, "apiVersion")
    val _ = requireNonNull(profile.kind, "kind")
    if requireNonNull(profile.metadata, "metadata") then
      val _ = requireNonNull(profile.metadata.name, "metadata.name")
      requireStringMap(profile.metadata.labels, "metadata.labels")
      requireStringMap(profile.metadata.annotations, "metadata.annotations")
    if requireNonNull(profile.spec, "spec") then
      if requireNonNull(profile.spec.policy, "spec.policy") then
        val policy = profile.spec.policy
        val _      = requireNonNull(policy.mode, "spec.policy.mode")
        val _      = requireNonNull(policy.continueOnError, "spec.policy.continueOnError")
        requireNonBlankString(policy.appsDir, "spec.policy.appsDir")
        val _ = requireNonNull(policy.allowSudoSymlinks, "spec.policy.allowSudoSymlinks")
        requireOption(policy.allowDynamicLatestUrls, "spec.policy.allowDynamicLatestUrls")(_ => ())
        requireOption(policy.allowMissingChecksums, "spec.policy.allowMissingChecksums")(_ => ())
        requireOption(policy.stateFile, "spec.policy.stateFile")(_ => ())
      requireStringMap(profile.spec.vars, "spec.vars")
      if requireNonNull(profile.spec.versions, "spec.versions") then
        profile.spec.versions.foreach: (name, source) =>
          if name == null then fail("spec.versions", "map key must not be null")
          else
            val versionPath = s"spec.versions.$name"
            if requireNonNull(source, versionPath) then
              source match
                case VersionSource.Pinned(value)       => val _ = requireNonNull(value, versionPath)
                case VersionSource.Dynamic(kind, note) =>
                  val _ = requireNonNull(kind, s"$versionPath.dynamic.type")
                  requireOption(note, s"$versionPath.dynamic.note")(_ => ())
                case VersionSource.Resolver(kind, url) =>
                  val _ = requireNonNull(kind, s"$versionPath.resolver.type")
                  requireNonBlankString(url, s"$versionPath.resolver.url")
      if requireNonNull(profile.spec.plan, "spec.plan") then
        profile.spec.plan.zipWithIndex.foreach: (entry, idx) =>
          val entryPath = ManifestPath.planEntry(idx)
          if requireNonNull(entry, entryPath) then
            val _ = requireNonNull(entry.name, ManifestPath.planEntryName(idx))
            val _ = requireNonNull(entry.kind, s"$entryPath.kind")
            requireOption(entry.description, s"$entryPath.description")(_ => ())
            requireOption(entry.when, s"$entryPath.when")(validateWhen(_, s"$entryPath.when"))
            if requireNonNull(entry.spec, s"$entryPath.spec") then
              validateToolSpec(entry.spec, s"$entryPath.spec")

    acc.result()
