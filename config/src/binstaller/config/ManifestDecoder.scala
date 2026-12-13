package binstaller.config

import binstaller.config.YamlDecode.*

import scala.collection.immutable.VectorMap

private[config] object ManifestDecoder:

  def decode(value: YamlValue): DecodeResult[BinaryDistributionProfile] =
    DecodeResult.accumulateFrom(asMap(value, "$")): (root, acc) =>
      acc.report(unknownKeyErrors(root, "$", Set("apiVersion", "kind", "metadata", "spec")))
      val apiVersion = acc(enumValue(
        requiredString(root, "apiVersion", "apiVersion"),
        "apiVersion",
        ApiVersion.values.toVector,
        ApiVersion.V1Alpha1,
        _.value
      ))
      val kind = acc(enumValue(
        requiredString(root, "kind", "kind"),
        "kind",
        ManifestKind.values.toVector,
        ManifestKind.BinaryDistributionProfile,
        _.value
      ))
      val metadata = acc(decodeMetadata(requiredMap(root, "metadata", "metadata")))
      val spec     = acc(decodeSpec(requiredMap(root, "spec", "spec")))
      BinaryDistributionProfile(
        apiVersion = apiVersion,
        kind = kind,
        metadata = metadata,
        spec = spec
      )

  private def decodeMetadata(input: DecodeResult[YamlMap]): DecodeResult[ManifestMetadata] =
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.report(unknownKeyErrors(map, "metadata", Set("name", "labels", "annotations")))
      val name        = acc(requiredString(map, "name", "metadata.name"))
      val labels      = acc(optionalStringMap(map, "labels", "metadata.labels"))
      val annotations = acc(optionalStringMap(map, "annotations", "metadata.annotations"))
      ManifestMetadata(name, labels, annotations)

  private def decodeSpec(input: DecodeResult[YamlMap]): DecodeResult[ProfileSpec] =
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.report(unknownKeyErrors(map, "spec", Set("policy", "vars", "versions", "plan")))
      val policy   = acc(decodePolicy(requiredMap(map, "policy", "spec.policy")))
      val vars     = acc(optionalStringMap(map, "vars", "spec.vars"))
      val versions = acc(decodeVersions(requiredMap(map, "versions", "spec.versions")))
      val plan     = acc(decodePlan(requiredList(map, "plan", "spec.plan")))
      ProfileSpec(policy, vars, versions, plan)

  private def decodePolicy(input: DecodeResult[YamlMap]): DecodeResult[InstallPolicy] =
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.report(unknownKeyErrors(
        map,
        "spec.policy",
        Set(
          "mode",
          "continueOnError",
          "appsDir",
          "allowSudoSymlinks",
          "allowDynamicLatestUrls",
          "allowMissingChecksums",
          "stateFile"
        )
      ))
      val mode = acc(optionalEnumValue(
        optionalString(map, "mode", "spec.policy.mode"),
        "spec.policy.mode",
        PolicyMode.values.toVector,
        PolicyMode.Developer,
        _.value
      ))
      val continueOnError = acc(
        optionalBoolean(map, "continueOnError", "spec.policy.continueOnError", default = false)
          .map(PolicyOverride.fromBoolean)
      )
      val appsDir           = acc(requiredString(map, "appsDir", "spec.policy.appsDir"))
      val allowSudoSymlinks = acc(optionalBoolean(
        map,
        "allowSudoSymlinks",
        "spec.policy.allowSudoSymlinks",
        default = false
      ).map(PolicyOverride.fromBoolean))
      val allowDynamicLatestUrls = acc(optionalPolicyOverride(
        map,
        "allowDynamicLatestUrls",
        "spec.policy.allowDynamicLatestUrls"
      ))
      val allowMissingChecksums = acc(optionalPolicyOverride(
        map,
        "allowMissingChecksums",
        "spec.policy.allowMissingChecksums"
      ))
      val stateFile = acc(optionalString(map, "stateFile", "spec.policy.stateFile"))
      InstallPolicy(
        mode = mode,
        continueOnError = continueOnError,
        appsDir = appsDir,
        allowSudoSymlinks = allowSudoSymlinks,
        allowDynamicLatestUrls = allowDynamicLatestUrls,
        allowMissingChecksums = allowMissingChecksums,
        stateFile = stateFile
      )

  private def decodeVersions(input: DecodeResult[YamlMap])
      : DecodeResult[Map[String, VersionSource]] = DecodeResult.accumulateFrom(input): (map, acc) =>
    val entries = map.toVector.map:
      case (name, source) => name -> acc(decodeVersionSource(source, s"spec.versions.$name"))
    VectorMap.from(entries)

  private def decodeVersionSource(value: YamlValue, path: String): DecodeResult[VersionSource] =
    value match
      case YamlValue.Str(scalar) => DecodeResult.valid(VersionSource.Pinned(scalar))
      // YAML parses `1.2`/`3`/`true` as Double/Int/Boolean, silently dropping trailing zeros
      // (1.20 -> 1.2). Reject with a targeted message instead of the catch-all shape error so
      // authors are told to quote the version rather than being misled about the block shape.
      case YamlValue.Num(_) | YamlValue.Bool(_) => DecodeResult.invalid(
          VersionSource.Pinned(""),
          path,
          "version must be a quoted string; wrap numeric or boolean-looking versions in quotes " +
            "(e.g. \"1.20\")"
        )
      case YamlValue.Mapping(map) if map.contains("dynamic") =>
        DecodeResult.accumulate: acc =>
          acc.report(unknownKeyErrors(map, path, Set("dynamic")))
          acc(decodeDynamicVersion(requiredMap(map, "dynamic", s"$path.dynamic"), s"$path.dynamic"))
      case YamlValue.Mapping(map) if map.contains("resolver") =>
        DecodeResult.accumulate: acc =>
          acc.report(unknownKeyErrors(map, path, Set("resolver")))
          acc(decodeVersionResolver(
            requiredMap(map, "resolver", s"$path.resolver"),
            s"$path.resolver"
          ))
      case _ => DecodeResult.invalid(
          VersionSource.Pinned(""),
          path,
          "version source must be a pinned string, dynamic block, or resolver block"
        )

  private def decodeDynamicVersion(
      input: DecodeResult[YamlMap],
      path: String
  ): DecodeResult[VersionSource] = DecodeResult.accumulateFrom(input): (map, acc) =>
    acc.report(unknownKeyErrors(map, path, Set("type", "note")))
    val kind = acc(enumValue(
      requiredString(map, "type", s"$path.type"),
      s"$path.type",
      DynamicVersionKind.values.toVector,
      DynamicVersionKind.LatestUrl,
      _.value
    ))
    val note = acc(optionalString(map, "note", s"$path.note"))
    VersionSource.Dynamic(kind, note)

  private def decodeVersionResolver(
      input: DecodeResult[YamlMap],
      path: String
  ): DecodeResult[VersionSource] = DecodeResult.accumulateFrom(input): (map, acc) =>
    acc.report(unknownKeyErrors(map, path, Set("type", "url")))
    val kind = acc(enumValue(
      requiredString(map, "type", s"$path.type"),
      s"$path.type",
      VersionResolverKind.values.toVector,
      VersionResolverKind.HttpText,
      _.value
    ))
    val url = acc(requiredString(map, "url", s"$path.url"))
    VersionSource.Resolver(kind, url)

  private def decodePlan(input: DecodeResult[Vector[YamlValue]]): DecodeResult[Vector[PlanEntry]] =
    DecodeResult.accumulateFrom(input): (list, acc) =>
      list.zipWithIndex.map:
        case (value, index) =>
          acc(decodePlanEntry(asMap(value, ManifestPath.planEntry(index)), index))

  private def decodePlanEntry(input: DecodeResult[YamlMap], index: Int): DecodeResult[PlanEntry] =
    val path = ManifestPath.planEntry(index)
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.report(unknownKeyErrors(map, path, Set("name", "kind", "description", "when", "spec")))
      val name = acc(requiredToolName(map, "name", ManifestPath.planEntryName(index)))
      val kind = acc(enumValue(
        requiredString(map, "kind", s"$path.kind"),
        s"$path.kind",
        PlanKind.values.toVector,
        PlanKind.BinaryTool,
        _.value
      ))
      val description = acc(optionalString(map, "description", s"$path.description"))
      val when        = acc(optionalWhen(map, s"$path.when"))
      val spec        = acc(decodeBinaryToolSpec(requiredMap(map, "spec", s"$path.spec"), path))
      PlanEntry(
        name = name,
        kind = kind,
        description = description,
        when = when,
        spec = spec
      )

  private def optionalWhen(map: YamlMap, path: String): DecodeResult[Option[WhenClause]] =
    optionalBlock(map, "when", path, Set("os", "architecture")): (whenMap, acc) =>
      val os           = acc(optionalOs(whenMap, s"$path.os"))
      val architecture = acc(optionalString(whenMap, "architecture", s"$path.architecture"))
      WhenClause(os, architecture)

  private def optionalOs(map: YamlMap, path: String): DecodeResult[Option[OsClause]] =
    optionalBlock(map, "os", path, Set("family")): (osMap, acc) =>
      OsClause(acc(optionalString(osMap, "family", s"$path.family")))

  private def decodeBinaryToolSpec(
      input: DecodeResult[YamlMap],
      entryPath: String
  ): DecodeResult[BinaryToolSpec] =
    val path = s"$entryPath.spec"
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.report(unknownKeyErrors(
        map,
        path,
        Set(
          "versionRef",
          "installDir",
          "createDirectories",
          "download",
          "installer",
          "executables",
          "symlinks"
        )
      ))
      val versionRef        = acc(requiredString(map, "versionRef", s"$path.versionRef"))
      val installDir        = acc(requiredString(map, "installDir", s"$path.installDir"))
      val createDirectories =
        acc(optionalStringList(map, "createDirectories", s"$path.createDirectories"))
      val download = acc(decodeDownload(requiredMap(map, "download", s"$path.download"), path))
      acc(unsupportedInstaller(map, s"$path.installer"))
      val executables =
        acc(decodeExecutables(requiredList(map, "executables", s"$path.executables"), path))
      val symlinks = acc(decodeSymlinks(optionalList(map, "symlinks", s"$path.symlinks"), path))
      BinaryToolSpec(
        versionRef = versionRef,
        installDir = installDir,
        createDirectories = createDirectories,
        download = download,
        executables = executables,
        symlinks = symlinks
      )

  private def decodeDownload(
      input: DecodeResult[YamlMap],
      specPath: String
  ): DecodeResult[DownloadSpec] =
    val path = s"$specPath.download"
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.report(unknownKeyErrors(map, path, Set("url", "filename", "checksum", "archive")))
      val url      = acc(requiredString(map, "url", s"$path.url"))
      val filename = acc(requiredString(map, "filename", s"$path.filename"))
      val checksum = acc(optionalChecksum(map, s"$path.checksum"))
      val archive  = acc(optionalArchive(map, s"$path.archive"))
      DownloadSpec(url, filename, checksum, archive)

  private def optionalChecksum(map: YamlMap, path: String): DecodeResult[Option[ChecksumSpec]] =
    map.get("checksum") match
      case None        => DecodeResult.valid(None)
      case Some(value) => DecodeResult.accumulateFrom(asMap(value, path)): (checksumMap, acc) =>
          acc.report(unknownKeyErrors(checksumMap, path, Set("algorithm", "value", "discover")))
          val algorithm = acc(enumValue(
            requiredString(checksumMap, "algorithm", s"$path.algorithm"),
            s"$path.algorithm",
            ChecksumAlgorithm.values.toVector,
            ChecksumAlgorithm.Sha256,
            _.value
          ))
          val rawChecksum = acc(optionalString(checksumMap, "value", s"$path.value"))
          val discover    = acc(optionalChecksumDiscovery(checksumMap, s"$path.discover"))
          // Which keys the user wrote decides the "value or discover" shape rules, not what they
          // decoded to: a value of the wrong type or a malformed digest is a bad value, never a
          // missing one.
          acc.report(checksumShapeErrors(path, checksumMap))
          parseLiteralChecksum(path, rawChecksum, acc) match
            case Some(digest) => Some(ChecksumSpec(algorithm, digest))
            case None         => discover.map(ChecksumSpec.discovery(algorithm, _))

  private def parseLiteralChecksum(
      path: String,
      rawChecksum: Option[String],
      acc: DecodeResult.Accumulator
  ): Option[Sha256Digest] = rawChecksum.flatMap: value =>
    Sha256Digest.fromString(value) match
      case Right(digest) => Some(digest)
      case Left(_)       =>
        acc.report(Vector(ValidationError(
          s"$path.value",
          "sha256 checksum must be 64 hexadecimal characters"
        )))
        None

  private def optionalChecksumDiscovery(
      map: YamlMap,
      path: String
  ): DecodeResult[Option[ChecksumDiscoverySpec]] =
    optionalBlock(map, "discover", path, Set("type", "url", "file")): (sourceMap, acc) =>
      val kind = acc(enumValue(
        requiredString(sourceMap, "type", s"$path.type"),
        s"$path.type",
        ChecksumDiscoveryKind.values.toVector,
        ChecksumDiscoveryKind.Sha256Sum,
        _.value
      ))
      val url  = acc(requiredString(sourceMap, "url", s"$path.url"))
      val file = acc(optionalString(sourceMap, "file", s"$path.file"))
      ChecksumDiscoverySpec(kind, url, file)

  private def checksumShapeErrors(path: String, checksumMap: YamlMap): Vector[ValidationError] =
    (checksumMap.contains("value"), checksumMap.contains("discover")) match
      case (true, true) =>
        Vector(ValidationError(path, "checksum must declare either value or discover, not both"))
      case (false, false) =>
        Vector(ValidationError(path, "checksum must declare value or discover"))
      case _ => Vector.empty

  private def optionalArchive(map: YamlMap, path: String): DecodeResult[Option[ArchiveSpec]] =
    optionalBlock(map, "archive", path, Set("type", "extract")): (archiveMap, acc) =>
      val archiveType = acc(enumValue(
        requiredString(archiveMap, "type", s"$path.type"),
        s"$path.type",
        ArchiveType.values.toVector,
        ArchiveType.Zip,
        _.value
      ))
      val extract =
        acc(decodeArchiveExtract(requiredMap(archiveMap, "extract", s"$path.extract"), path))
      ArchiveSpec(archiveType, extract)

  private def decodeArchiveExtract(
      input: DecodeResult[YamlMap],
      archivePath: String
  ): DecodeResult[ArchiveExtract] = DecodeResult.accumulateFrom(input): (map, acc) =>
    acc.report(unknownKeyErrors(map, s"$archivePath.extract", Set("files", "directories")))
    val files = acc(decodeExtractMappings(
      optionalList(map, "files", s"$archivePath.extract.files"),
      s"$archivePath.extract.files"
    ))
    val directories = acc(decodeExtractMappings(
      optionalList(map, "directories", s"$archivePath.extract.directories"),
      s"$archivePath.extract.directories"
    ))
    ArchiveExtract(files, directories)

  private def decodeExtractMappings(
      input: DecodeResult[Vector[YamlValue]],
      path: String
  ): DecodeResult[Vector[ExtractMapping]] =
    decodeItems(input, path, Set("from", "to")): (item, itemPath, acc) =>
      val from = acc(requiredString(item, "from", s"$itemPath.from"))
      val to   = acc(requiredString(item, "to", s"$itemPath.to"))
      ExtractMapping(from, to)

  private def unsupportedInstaller(map: YamlMap, path: String): DecodeResult[Unit] =
    map.get("installer") match
      case None    => DecodeResult.valid(())
      case Some(_) => DecodeResult.invalid(
          (),
          path,
          // Installer scripts are deliberately rejected at config load so no later boundary has
          // to decide whether arbitrary manifest text is executable.
          "installer scripts are not supported; use direct binary or archive download"
        )

  private def decodeExecutables(
      input: DecodeResult[Vector[YamlValue]],
      specPath: String
  ): DecodeResult[Vector[ExecutableSpec]] =
    decodeItems(input, s"$specPath.executables", Set("path", "mode")): (item, itemPath, acc) =>
      val file = acc(requiredString(item, "path", s"$itemPath.path"))
      val mode = acc(optionalMode(item, s"$itemPath.mode"))
      ExecutableSpec(file, mode)

  private def decodeSymlinks(
      input: DecodeResult[Vector[YamlValue]],
      specPath: String
  ): DecodeResult[Vector[SymlinkSpec]] =
    decodeItems(input, s"$specPath.symlinks", Set("path", "target", "sudo")):
      (item, itemPath, acc) =>
        val file   = acc(requiredString(item, "path", s"$itemPath.path"))
        val target = acc(requiredString(item, "target", s"$itemPath.target"))
        val sudo   = acc(optionalBoolean(item, "sudo", s"$itemPath.sudo", default = false)
          .map(SymlinkPrivilege.fromBoolean))
        SymlinkSpec(file, target, sudo)

  private def optionalMode(map: YamlMap, path: String): DecodeResult[Option[ExecutableMode]] =
    map.get("mode") match
      case None                       => DecodeResult.valid(None)
      case Some(YamlValue.Str(value)) => ExecutableMode.fromString(value) match
          case Right(mode)   => DecodeResult.valid(Some(mode))
          case Left(message) => DecodeResult.invalid(None, path, message)
      // Unquoted `0755` is the number 755 in YAML, so the leading zero is already gone here.
      case Some(_) =>
        DecodeResult.invalid(None, path, "mode must be a quoted string, e.g. \"0755\"")

  private def optionalPolicyOverride(
      map: YamlMap,
      key: String,
      path: String
  ): DecodeResult[Option[PolicyOverride]] = map.get(key) match
    case None                        => DecodeResult.valid(None)
    case Some(YamlValue.Bool(value)) => DecodeResult.valid(Some(PolicyOverride.fromBoolean(value)))
    case Some(_)                     => DecodeResult.invalid(None, path, "value must be a boolean")

  /**
   * Decode an optional nested block, rejecting unknown keys inside it.
   *
   * Every optional block in this manifest follows the same shape: absent means `None`; present
   * means it must be a map, its keys must all be recognised, and only then are its fields read.
   * Spelling that out per block is how a new block quietly acquires an unchecked key set — the
   * decoder still compiles and still works, it just silently accepts typos, which is the one thing
   * this file exists to prevent.
   */
  private def optionalBlock[A](
      map: YamlMap,
      key: String,
      path: String,
      allowed: Set[String]
  )(decode: (YamlMap, DecodeResult.Accumulator) => A): DecodeResult[Option[A]] = map.get(key) match
    case None        => DecodeResult.valid(None)
    case Some(value) => DecodeResult.accumulateFrom(asMap(value, path)): (blockMap, acc) =>
        acc.report(unknownKeyErrors(blockMap, path, allowed))
        Some(decode(blockMap, acc))

  /**
   * Decode a list of uniform items, rejecting unknown keys inside each one.
   *
   * The item path (`<path>[<index>]`) is built once and handed to the caller, rather than being
   * re-interpolated for the item, its unknown-key report and each of its fields — which is where an
   * index or a label goes wrong without any test noticing, because the value still decodes and only
   * the path in the error message is off.
   */
  private def decodeItems[A](
      input: DecodeResult[Vector[YamlValue]],
      path: String,
      allowed: Set[String]
  )(decodeItem: (YamlMap, String, DecodeResult.Accumulator) => A): DecodeResult[Vector[A]] =
    DecodeResult.accumulateFrom(input): (list, acc) =>
      list.zipWithIndex.map:
        case (value, index) =>
          val itemPath = s"$path[$index]"
          val decoded  = DecodeResult.accumulateFrom(asMap(value, itemPath)): (item, itemAcc) =>
            itemAcc.report(unknownKeyErrors(item, itemPath, allowed))
            decodeItem(item, itemPath, itemAcc)
          acc(decoded)

  /**
   * Decode a tool name, rejecting an unsafe one here rather than downstream.
   *
   * Producing the sentinel on failure keeps decoding total, so the rest of the manifest's errors
   * are still accumulated and reported in the same pass.
   */
  private def requiredToolName(map: YamlMap, key: String, path: String): DecodeResult[ToolName] =
    val decoded = requiredString(map, key, path)
    if decoded.errors.nonEmpty then DecodeResult(ToolName.invalidSentinel, decoded.errors)
    else
      val raw = decoded.value
      ToolName.fromString(raw) match
        case Right(name)   => DecodeResult.valid(name)
        case Left(message) => DecodeResult.invalid(ToolName.invalidSentinel, path, message)

  private val unknownFieldPrefix = "unknown field "

  /** Whether `error` reports a key the schema does not have, rather than a failed value. */
  def isUnknownField(error: ValidationError): Boolean = error.message.startsWith(unknownFieldPrefix)

  private def unknownKeyErrors(
      map: YamlMap,
      path: String,
      allowed: Set[String]
  ): Vector[ValidationError] = map.keySet.diff(allowed).toVector.sorted.map: key =>
    val fieldPath = if path == "$" then key else s"$path.$key"
    ValidationError(fieldPath, s"$unknownFieldPrefix'$key'")
