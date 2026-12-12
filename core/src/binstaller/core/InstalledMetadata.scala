package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

/** One installed file's relative path paired with its SHA-256 digest. */
final case class InstalledFileChecksum(relativePath: String, sha256: Sha256Digest)

/** Version and integrity metadata persisted inside an installed tool directory. */
final case class InstalledMetadata(
    version: String,
    artifactSha256: Sha256Digest,
    fileChecksums: Vector[InstalledFileChecksum]
)

/** Rendering, parsing, and safe NIO operations for installed version and checksum files. */
object InstalledMetadata:

  val versionFileName: String        = ".binstaller-version"
  val checksumFileName: String       = ".binstaller-checksum"
  val metadataFileNames: Set[String] = Set(versionFileName, checksumFileName)

  private val checksumHeaderLine: String   = "# binstaller-checksum v1"
  private val artifactHeaderKey: String    = "# artifact-sha256:"
  private val artifactHeaderPrefix: String = "# artifact-sha256: "
  private val maxVersionFileBytes: Long    = 64L * 1024L
  private val maxChecksumFileBytes: Long   = 1024L * 1024L

  /** Render `.binstaller-version` as a single trimmed line terminated by a newline. */
  def renderVersionFile(version: String): String = s"${trimSpaces(version)}\n"

  /** Parse `.binstaller-version` as a trimmed non-empty single line without ISO control chars. */
  def parseVersionFile(content: String): Option[String] =
    val withoutTrailingEol = content.stripSuffix("\n").stripSuffix("\r")
    val trimmed            = trimSpaces(withoutTrailingEol)
    if trimmed.isEmpty || trimmed.exists(Character.isISOControl) then None
    else Some(trimmed)

  /** Render `.binstaller-checksum` in sha256sum-compatible format with artifact-digest header. */
  def renderChecksumFile(
      artifactSha256: Sha256Digest,
      fileChecksums: Vector[InstalledFileChecksum]
  ): String =
    val header = Vector(
      checksumHeaderLine,
      s"$artifactHeaderPrefix${artifactSha256.value}"
    )
    val entries = fileChecksums.sortBy(_.relativePath).map(renderChecksumLine)
    (header ++ entries).mkString("", "\n", "\n")

  /**
   * Parse `.binstaller-checksum`, requiring an `# artifact-sha256:` header and at least one valid,
   * unique, traversal-free file entry.
   */
  def parseChecksumFile(content: String): Option[(Sha256Digest, Vector[InstalledFileChecksum])] =
    val initial = ParseState(None, Vector.empty, Set.empty)
    val parsed  = content.linesIterator.foldLeft(Option(initial)): (stateOpt, line) =>
      stateOpt.flatMap(stepChecksumLine(_, line))

    parsed.flatMap: state =>
      state.artifactSha256.filter(_ => state.entries.nonEmpty).map(_ -> state.entries)

  /**
   * Walk `root` without following symlinks and compute the SHA-256 of every regular non-metadata
   * file, sorted by `/`-normalized relative path.
   */
  private[core] def computeFileChecksums(root: Path)
      : Either[String, Vector[InstalledFileChecksum]] =
    val normalizedRoot = root.toAbsolutePath.normalize()
    Try:
      Using.resource(Files.walk(normalizedRoot)): stream =>
        stream
          .iterator()
          .asScala
          .filter(path =>
            !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
          )
          .map(path => normalizeRelativePath(normalizedRoot.relativize(path)) -> path)
          .filter((relative, _) => !metadataFileNames.contains(relative))
          .toVector
    match
      case Failure(error) => Left(Diagnostics.describe(error))
      case Success(files) =>
        val sorted = files.sortBy(_._1)
        digestAll(sorted)

  /** Compute checksums and write both metadata files to `stagingDir`, refusing symlinks. */
  private[core] def writeToStagingDir(
      stagingDir: Path,
      version: String,
      artifactSha256: Sha256Digest
  ): Either[String, InstalledMetadata] =
    val normalizedStaging = stagingDir.toAbsolutePath.normalize()
    val versionPath       = normalizedStaging.resolve(versionFileName)
    val checksumPath      = normalizedStaging.resolve(checksumFileName)
    parseVersionFile(version) match
      case None                    => Left(s"invalid version value for $versionFileName")
      case Some(normalizedVersion) =>
        if Files.isSymbolicLink(versionPath) then
          Left(s"refusing to write $versionFileName through a symbolic link")
        else if Files.isSymbolicLink(checksumPath) then
          Left(s"refusing to write $checksumFileName through a symbolic link")
        else
          computeFileChecksums(normalizedStaging).flatMap: fileChecksums =>
            val metadata = InstalledMetadata(normalizedVersion, artifactSha256, fileChecksums)
            writeMetadataFiles(versionPath, checksumPath, metadata)

  /** Read `.binstaller-version` from `installDir` without following symlinks. */
  private[core] def readVersion(installDir: Path): Option[String] =
    readBoundedUtf8File(installDir.resolve(versionFileName), maxVersionFileBytes)
      .flatMap(parseVersionFile)

  /** Read both `.binstaller-version` and `.binstaller-checksum` without following symlinks. */
  private[core] def read(installDir: Path): Option[InstalledMetadata] =
    for
      version     <- readVersion(installDir)
      rawChecksum <- readBoundedUtf8File(
        installDir.resolve(checksumFileName),
        maxChecksumFileBytes
      )
      (artifactSha256, fileChecksums) <- parseChecksumFile(rawChecksum)
    yield InstalledMetadata(version, artifactSha256, fileChecksums)

  /**
   * Verify every file recorded in `metadata` exists as a non-symlink regular file matching SHA-256.
   */
  private[core] def verifyChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
    val normalizedRoot = installDir.toAbsolutePath.normalize()
    metadata.fileChecksums.nonEmpty && metadata.fileChecksums.forall: entry =>
      SafePaths.resolveInside(normalizedRoot, entry.relativePath).exists: resolved =>
        !hasSymlinkSegment(normalizedRoot, resolved) &&
          Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS) &&
          digestRegularFile(resolved).contains(entry.sha256)

  /** Whether either metadata filename exists (including as a symlink) in `installDir`. */
  private[core] def hasAnyMetadataFile(installDir: Path): Boolean = metadataFileNames.exists:
    name =>
      Try(Files.exists(installDir.resolve(name), LinkOption.NOFOLLOW_LINKS)).getOrElse(false)

  private final case class ParseState(
      artifactSha256: Option[Sha256Digest],
      entries: Vector[InstalledFileChecksum],
      seenNormalizedPaths: Set[String]
  )

  private def stepChecksumLine(state: ParseState, line: String): Option[ParseState] =
    if line.isEmpty then Some(state)
    else if line.startsWith(artifactHeaderKey) then parseArtifactHeader(state, line)
    else if line.startsWith("#") then Some(state)
    else parseEntryLine(state, line)

  private def parseArtifactHeader(state: ParseState, line: String): Option[ParseState] =
    if state.artifactSha256.isDefined || !line.startsWith(artifactHeaderPrefix) then None
    else
      val rawDigest = line.stripPrefix(artifactHeaderPrefix)
      Sha256Digest.fromString(rawDigest).toOption.map(digest =>
        state.copy(artifactSha256 = Some(digest))
      )

  private def parseEntryLine(state: ParseState, line: String): Option[ParseState] =
    val escaped = line.startsWith("\\")
    val body    = if escaped then line.drop(1) else line
    if body.length <= 66 then None
    else
      val separator = body.substring(64, 66)
      if separator != "  " && separator != " *" then None
      else
        val rawPath = body.substring(66)
        for
          digest    <- Sha256Digest.fromString(body.substring(0, 64)).toOption
          path      <- if escaped then unescapePath(rawPath) else Some(rawPath)
          validated <- RelativeInstallPath.fromString(path, allowCurrentDirectory = false).toOption
          normalized = normalizeRelativePath(validated.path)
          if !state.seenNormalizedPaths.contains(normalized)
        yield state.copy(
          entries = state.entries :+ InstalledFileChecksum(path, digest),
          seenNormalizedPaths = state.seenNormalizedPaths + normalized
        )

  private def renderChecksumLine(entry: InstalledFileChecksum): String =
    if needsEscaping(entry.relativePath) then
      s"\\${entry.sha256.value}  ${escapePath(entry.relativePath)}"
    else s"${entry.sha256.value}  ${entry.relativePath}"

  private def needsEscaping(path: String): Boolean =
    path.exists(ch => ch == '\\' || ch == '\n' || ch == '\r')

  private def escapePath(path: String): String =
    val builder = new java.lang.StringBuilder(path.length)
    var index   = 0
    while index < path.length do
      path.charAt(index) match
        case '\\' => val _ = builder.append("\\\\")
        case '\n' => val _ = builder.append("\\n")
        case '\r' => val _ = builder.append("\\r")
        case ch   => val _ = builder.append(ch)
      index += 1
    builder.toString

  private def unescapePath(value: String): Option[String] =
    @tailrec
    def loop(index: Int, acc: List[Char]): Option[String] =
      if index >= value.length then Some(acc.reverse.mkString)
      else if value.charAt(index) == '\\' then
        if index + 1 >= value.length then None
        else
          value.charAt(index + 1) match
            case '\\' => loop(index + 2, '\\' :: acc)
            case 'n'  => loop(index + 2, '\n' :: acc)
            case 'r'  => loop(index + 2, '\r' :: acc)
            case _    => None
      else loop(index + 1, value.charAt(index) :: acc)

    loop(0, Nil)

  private def trimSpaces(value: String): String =
    var start = 0
    var end   = value.length
    while start < end && value.charAt(start) == ' ' do start += 1
    while end > start && value.charAt(end - 1) == ' ' do end -= 1
    value.substring(start, end)

  private def normalizeRelativePath(path: Path): String =
    path.iterator().asScala.map(_.toString).mkString("/")

  private def digestAll(
      files: Vector[(String, Path)]
  ): Either[String, Vector[InstalledFileChecksum]] =
    val builder = Vector.newBuilder[InstalledFileChecksum]
    var error   = Option.empty[String]
    val iter    = files.iterator
    while iter.hasNext && error.isEmpty do
      val (relative, path) = iter.next()
      digestRegularFile(path) match
        case Right(digest) => val _ = builder += InstalledFileChecksum(relative, digest)
        case Left(message) => error = Some(s"$relative: $message")
    error.toLeft(builder.result())

  private def digestRegularFile(path: Path): Either[String, Sha256Digest] = Try:
    Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)): input =>
      Sha256.digestStream(input, BinaryDownloadLimits.default.maxBytes).map(_._1)
  match
    case Success(result) => result
    case Failure(error)  => Left(Diagnostics.describe(error))

  private def writeMetadataFiles(
      versionPath: Path,
      checksumPath: Path,
      metadata: InstalledMetadata
  ): Either[String, InstalledMetadata] = Try:
    val _ = Files.writeString(
      versionPath,
      renderVersionFile(metadata.version),
      StandardCharsets.UTF_8
    )
    val _ = Files.writeString(
      checksumPath,
      renderChecksumFile(metadata.artifactSha256, metadata.fileChecksums),
      StandardCharsets.UTF_8
    )
    metadata
  match
    case Success(written) => Right(written)
    case Failure(error)   => Left(Diagnostics.describe(error))

  private def readBoundedUtf8File(path: Path, maxBytes: Long): Option[String] = Try:
    if !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) then None
    else
      Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)): input =>
        readBoundedBytes(input, maxBytes).flatMap(decodeStrictUtf8)
  .toOption.flatten

  private def readBoundedBytes(input: java.io.InputStream, maxBytes: Long): Option[Array[Byte]] =
    val output = new ByteArrayOutputStream()
    val buffer = Array.ofDim[Byte](8 * 1024)
    var total  = 0L
    var count  = input.read(buffer)
    while count != -1 do
      total += count
      if total > maxBytes then return None
      output.write(buffer, 0, count)
      count = input.read(buffer)
    Some(output.toByteArray)

  private def decodeStrictUtf8(bytes: Array[Byte]): Option[String] =
    val decoder = StandardCharsets.UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    Try(decoder.decode(ByteBuffer.wrap(bytes)).toString).toOption

  private def hasSymlinkSegment(root: Path, resolved: Path): Boolean =
    val relative = root.relativize(resolved)
    var current  = root
    val segments = relative.iterator()
    while segments.hasNext do
      current = current.resolve(segments.next())
      if Files.isSymbolicLink(current) then return true
    false
