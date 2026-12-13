package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import scala.collection.mutable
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
  // Sized to accommodate ArchiveExtractor.maxEntries (65,536) multi-file toolchains such as Zig
  // while still bounding untrusted disk reads against memory exhaustion.
  private val maxChecksumFileBytes: Long = 16L * 1024L * 1024L

  private val maxInstalledFileBytes: Long =
    math.max(BinaryDownloadLimits.default.maxBytes, ArchiveExtractor.maxExtractedBytes)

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
    Using.resource(BufferedReader(StringReader(content)))(parseChecksumLines)

  /**
   * Walk `root` without following symlinks and compute the SHA-256 of every regular non-metadata
   * file, sorted by `/`-normalized relative path.
   */
  private[core] def computeFileChecksums(root: Path)
      : Either[String, Vector[InstalledFileChecksum]] =
    val normalizedRoot = root.toAbsolutePath.normalize()
    Try:
      val collected = Vector.newBuilder[(String, Path)]
      val visitor   = new SimpleFileVisitor[Path]:
        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          if attrs.isRegularFile && !attrs.isSymbolicLink then
            val relative = normalizeRelativePath(normalizedRoot.relativize(file))
            if !metadataFileNames.contains(relative) then
              val _ = collected += (relative -> file)
          FileVisitResult.CONTINUE
      val _ = Files.walkFileTree(normalizedRoot, visitor)
      collected.result()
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
    if !Files.isDirectory(normalizedStaging, LinkOption.NOFOLLOW_LINKS) then
      Left("staging directory must be a non-symlink directory")
    else
      val versionPath  = normalizedStaging.resolve(versionFileName)
      val checksumPath = normalizedStaging.resolve(checksumFileName)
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
    val normalizedDir = installDir.toAbsolutePath.normalize()
    if !Files.isDirectory(normalizedDir, LinkOption.NOFOLLOW_LINKS) then None
    else
      readBoundedUtf8File(normalizedDir.resolve(versionFileName), maxVersionFileBytes)
        .flatMap(parseVersionFile)

  /** Read both `.binstaller-version` and `.binstaller-checksum` without following symlinks. */
  private[core] def read(installDir: Path): Option[InstalledMetadata] =
    val normalizedDir = installDir.toAbsolutePath.normalize()
    if !Files.isDirectory(normalizedDir, LinkOption.NOFOLLOW_LINKS) then None
    else
      for
        version                         <- readVersion(normalizedDir)
        (artifactSha256, fileChecksums) <- readChecksumFileStreaming(
          normalizedDir.resolve(checksumFileName),
          maxChecksumFileBytes
        )
      yield InstalledMetadata(version, artifactSha256, fileChecksums)

  /**
   * Verify every file recorded in `metadata` exists as a non-symlink regular file matching SHA-256.
   */
  private[core] def verifyChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
    val normalizedRoot = installDir.toAbsolutePath.normalize()
    if !Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS) ||
      metadata.fileChecksums.isEmpty
    then false
    else
      val messageDigest = Sha256.newMessageDigest()
      val buffer        = Sha256.newBuffer()
      val verifiedDirs  = mutable.HashSet[Path](normalizedRoot)
      metadata.fileChecksums.forall: entry =>
        SafePaths.resolveInsideNormalized(normalizedRoot, entry.relativePath).exists: resolved =>
          !SafePaths.hasSymlinkParent(normalizedRoot, resolved, verifiedDirs) &&
            Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS) &&
            digestRegularFile(resolved, messageDigest, buffer).contains(entry.sha256)

  /** Whether either metadata filename exists (including as a symlink) in `installDir`. */
  private[core] def hasAnyMetadataFile(installDir: Path): Boolean = metadataFileNames.exists:
    name =>
      Try(Files.exists(installDir.resolve(name), LinkOption.NOFOLLOW_LINKS)).getOrElse(false)

  /** Normalize a relative path string into `/`-separated form for checksum coverage matching. */
  private[core] def normalizeRelativePathString(rawPath: String): Option[String] =
    RelativeInstallPath.fromString(rawPath, allowCurrentDirectory = false).toOption
      .map(validated => normalizeRelativePath(validated.path))

  private final class ChecksumLimitExceededException extends RuntimeException

  private final class BoundedInputStream(underlying: InputStream, maxBytes: Long)
      extends InputStream:
    private var readSoFar = 0L

    override def read(): Int =
      val value = underlying.read()
      if value != -1 then charge(1L)
      value

    override def read(buffer: Array[Byte], offset: Int, length: Int): Int =
      val count = underlying.read(buffer, offset, length)
      if count > 0 then charge(count.toLong)
      count

    override def close(): Unit = underlying.close()

    private def charge(bytes: Long): Unit =
      readSoFar += bytes
      if readSoFar > maxBytes then throw ChecksumLimitExceededException()

  // Stream `.binstaller-checksum` line-by-line through a byte-bounded UTF-8 reader so peak heap
  // stays O(line) even for 16 MiB / 65,536-entry toolchains.
  private def readChecksumFileStreaming(
      path: Path,
      maxBytes: Long
  ): Option[(Sha256Digest, Vector[InstalledFileChecksum])] =
    if !Try(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).getOrElse(false) then None
    else
      Using.Manager: use =>
        val raw     = use(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))
        val bounded = use(BoundedInputStream(raw, maxBytes))
        val decoder = StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = use(BufferedReader(InputStreamReader(bounded, decoder)))
        parseChecksumLines(reader)
      .toOption.flatten

  private def parseChecksumLines(
      reader: BufferedReader
  ): Option[(Sha256Digest, Vector[InstalledFileChecksum])] =
    var artifactSha256 = Option.empty[Sha256Digest]
    val entries        = Vector.newBuilder[InstalledFileChecksum]
    val seenNormalized = mutable.HashSet.empty[String]
    var valid          = true
    var line           = reader.readLine()
    while line != null && valid do
      if line.isEmpty then ()
      else if line.startsWith(artifactHeaderKey) then
        parseArtifactHeader(artifactSha256, line) match
          case Some(digest) => artifactSha256 = Some(digest)
          case None         => valid = false
      else if line.startsWith("#") then ()
      else
        parseEntryLine(line, seenNormalized) match
          case Some(entry) => val _ = entries += entry
          case None        => valid = false
      if valid then line = reader.readLine()
    if valid then
      val collected = entries.result()
      artifactSha256.filter(_ => collected.nonEmpty).map(_ -> collected)
    else None

  private def parseArtifactHeader(
      existing: Option[Sha256Digest],
      line: String
  ): Option[Sha256Digest] =
    if existing.isDefined || !line.startsWith(artifactHeaderPrefix) then None
    else
      val rawDigest = line.stripPrefix(artifactHeaderPrefix)
      Sha256Digest.fromString(rawDigest).toOption

  private def parseEntryLine(
      line: String,
      seenNormalizedPaths: mutable.HashSet[String]
  ): Option[InstalledFileChecksum] =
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
          if seenNormalizedPaths.add(normalized)
        yield InstalledFileChecksum(path, digest)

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
    val builder = new java.lang.StringBuilder(value.length)
    var index   = 0
    var valid   = true
    while index < value.length && valid do
      val ch = value.charAt(index)
      if ch == '\\' then
        if index + 1 >= value.length then valid = false
        else
          value.charAt(index + 1) match
            case '\\' =>
              val _ = builder.append('\\')
              index += 2
            case 'n' =>
              val _ = builder.append('\n')
              index += 2
            case 'r' =>
              val _ = builder.append('\r')
              index += 2
            case _ => valid = false
      else
        val _ = builder.append(ch)
        index += 1
    if valid then Some(builder.toString) else None

  private def trimSpaces(value: String): String =
    var start = 0
    var end   = value.length
    while start < end && value.charAt(start) == ' ' do start += 1
    while end > start && value.charAt(end - 1) == ' ' do end -= 1
    value.substring(start, end)

  private[core] def normalizeRelativePath(path: Path): String =
    path.iterator().asScala.map(_.toString).mkString("/")

  private def digestAll(
      files: Vector[(String, Path)]
  ): Either[String, Vector[InstalledFileChecksum]] =
    val messageDigest = Sha256.newMessageDigest()
    val buffer        = Sha256.newBuffer()
    val builder       = Vector.newBuilder[InstalledFileChecksum]
    var error         = Option.empty[String]
    val iter          = files.iterator
    while iter.hasNext && error.isEmpty do
      val (relative, path) = iter.next()
      digestRegularFile(path, messageDigest, buffer) match
        case Right(digest) => val _ = builder += InstalledFileChecksum(relative, digest)
        case Left(message) => error = Some(s"$relative: $message")
    error.toLeft(builder.result())

  private def digestRegularFile(
      path: Path,
      messageDigest: MessageDigest,
      buffer: Array[Byte]
  ): Either[String, Sha256Digest] = Try:
    Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)): input =>
      Sha256
        .digestStream(
          input,
          maxInstalledFileBytes,
          messageDigest,
          buffer,
          onLimitExceeded = (actual, limit) =>
            s"installed file size $actual exceeds max allowed $limit bytes"
        )
        .map(_._1)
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
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE,
      LinkOption.NOFOLLOW_LINKS
    )
    Using.resource(Files.newBufferedWriter(
      checksumPath,
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE,
      LinkOption.NOFOLLOW_LINKS
    )): writer =>
      writeChecksumFileStreaming(writer, metadata.artifactSha256, metadata.fileChecksums)
    metadata
  match
    case Success(written) => Right(written)
    case Failure(error)   => Left(Diagnostics.describe(error))

  private def writeChecksumFileStreaming(
      writer: BufferedWriter,
      artifactSha256: Sha256Digest,
      fileChecksums: Vector[InstalledFileChecksum]
  ): Unit =
    writer.write(checksumHeaderLine)
    writer.write('\n')
    writer.write(artifactHeaderPrefix)
    writer.write(artifactSha256.value)
    writer.write('\n')
    val ordered =
      if isSortedByRelativePath(fileChecksums) then fileChecksums
      else fileChecksums.sortBy(_.relativePath)
    ordered.foreach: entry =>
      if needsEscaping(entry.relativePath) then
        writer.write('\\')
        writer.write(entry.sha256.value)
        writer.write("  ")
        writer.write(escapePath(entry.relativePath))
      else
        writer.write(entry.sha256.value)
        writer.write("  ")
        writer.write(entry.relativePath)
      writer.write('\n')

  private def isSortedByRelativePath(entries: Vector[InstalledFileChecksum]): Boolean =
    var index  = 1
    var sorted = true
    while index < entries.length && sorted do
      if entries(index - 1).relativePath > entries(index).relativePath then sorted = false
      index += 1
    sorted

  private def readBoundedUtf8File(path: Path, maxBytes: Long): Option[String] = Try:
    if !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) then None
    else
      Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)): input =>
        readBoundedBytes(input, maxBytes).flatMap(decodeStrictUtf8)
  .toOption.flatten

  private def readBoundedBytes(input: InputStream, maxBytes: Long): Option[Array[Byte]] =
    val output   = new ByteArrayOutputStream()
    val buffer   = Array.ofDim[Byte](8 * 1024)
    var total    = 0L
    var exceeded = false
    var count    = input.read(buffer)
    while count != -1 && !exceeded do
      total += count
      if total > maxBytes then exceeded = true
      else
        output.write(buffer, 0, count)
        count = input.read(buffer)
    if exceeded then None else Some(output.toByteArray)

  private def decodeStrictUtf8(bytes: Array[Byte]): Option[String] =
    val decoder = StandardCharsets.UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    Try(decoder.decode(ByteBuffer.wrap(bytes)).toString).toOption
