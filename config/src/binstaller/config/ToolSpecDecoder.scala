package binstaller.config

import binstaller.config.YamlDecode.*

private[config] object ToolSpecDecoder:

  private[config] val checksumAlgorithmEnum =
    YamlEnum(ChecksumAlgorithm.values.toVector, ChecksumAlgorithm.Sha256, _.value)

  private[config] val checksumDiscoveryKindEnum =
    YamlEnum(ChecksumDiscoveryKind.values.toVector, ChecksumDiscoveryKind.Sha256Sum, _.value)

  private[config] val archiveTypeEnum =
    YamlEnum(ArchiveType.values.toVector, ArchiveType.Zip, _.value)

  def decodeBinaryToolSpec(
      input: DecodeResult[YamlMap],
      entryPath: String
  ): DecodeResult[BinaryToolSpec] =
    val path = s"$entryPath.spec"
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.reportIssues(unknownKeyErrors(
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
      acc.reportIssues(unknownKeyErrors(map, path, Set("url", "filename", "checksum", "archive")))
      val url      = acc(requiredString(map, "url", s"$path.url"))
      val filename = acc(requiredString(map, "filename", s"$path.filename"))
      val checksum = acc(optionalChecksum(map, s"$path.checksum"))
      val archive  = acc(optionalArchive(map, s"$path.archive"))
      DownloadSpec(url, filename, checksum, archive)

  private def optionalChecksum(map: YamlMap, path: String): DecodeResult[Option[ChecksumSpec]] =
    map.get("checksum") match
      case None        => DecodeResult.valid(None)
      case Some(value) => DecodeResult.accumulateFrom(asMap(value, path)): (checksumMap, acc) =>
          acc.reportIssues(unknownKeyErrors(
            checksumMap,
            path,
            Set("algorithm", "value", "discover")
          ))
          val algorithm =
            acc(requiredEnum(checksumMap, "algorithm", s"$path.algorithm", checksumAlgorithmEnum))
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
      val kind = acc(requiredEnum(sourceMap, "type", s"$path.type", checksumDiscoveryKindEnum))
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
      val archiveType = acc(requiredEnum(archiveMap, "type", s"$path.type", archiveTypeEnum))
      val extract     =
        acc(decodeArchiveExtract(requiredMap(archiveMap, "extract", s"$path.extract"), path))
      ArchiveSpec(archiveType, extract)

  private def decodeArchiveExtract(
      input: DecodeResult[YamlMap],
      archivePath: String
  ): DecodeResult[ArchiveExtract] = DecodeResult.accumulateFrom(input): (map, acc) =>
    acc.reportIssues(unknownKeyErrors(map, s"$archivePath.extract", Set("files", "directories")))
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
