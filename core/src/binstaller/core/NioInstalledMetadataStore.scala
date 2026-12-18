package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Objects
import scala.collection.mutable
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

/** Host NIO storage adapter for `.binstaller-version` and `.binstaller-checksum` files. */
private[core] object NioInstalledMetadataStore:

  private val maxVersionFileBytes: Int = 64 * 1024

  // Sized to accommodate ArchiveExtractor.maxEntries (65,536) multi-file toolchains such as Zig
  // while still bounding untrusted disk reads against memory exhaustion.
  private val maxChecksumFileBytes: Long = 16L * 1024L * 1024L

  private val maxInstalledFileBytes: Long =
    math.max(BinaryDownloadLimits.default.maxBytes, ArchiveExtractor.maxExtractedBytes)

  /**
   * Walk `root` without following symlinks and compute the SHA-256 of every regular non-metadata
   * file, sorted by `/`-normalized relative path.
   */
  def computeFileChecksums(root: Path): Either[String, Vector[InstalledFileChecksum]] =
    val normalizedRoot = root.toAbsolutePath.normalize()
    Try:
      val collected = Vector.newBuilder[(String, Path)]
      val visitor   = new SimpleFileVisitor[Path]:
        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          if Thread.currentThread().isInterrupted then
            throw new InterruptedException("installed metadata scan interrupted")
          if attrs.isRegularFile && !attrs.isSymbolicLink then
            val relPath = normalizedRoot.relativize(file)
            if file == normalizedRoot || !InstalledMetadata.isReservedMetadataTarget(relPath) then
              val relative = InstalledMetadata.normalizeRelativePath(relPath)
              val _        = collected += (relative -> file)
          FileVisitResult.CONTINUE
      val _ = Files.walkFileTree(normalizedRoot, visitor)
      collected.result()
    match
      case Failure(error) => Left(Diagnostics.describe(error))
      case Success(files) => digestAll(files.sortBy(_._1))

  /**
   * Compute checksums and write both metadata files to `stagingDir`, refusing symlinks.
   *
   * `installSpecSha256` is recorded in `.binstaller-checksum` so a later skip can prove the install
   * was produced by the same resolved spec.
   */
  def writeToStagingDir(
      stagingDir: Path,
      version: String,
      artifactSha256: Sha256Digest,
      installSpecSha256: Sha256Digest
  ): Either[String, InstalledMetadata] =
    // Checked before any file is touched: the version file is written first, so a late failure
    // would leave a half-written staging directory behind.
    val validInstallSpec =
      Objects.requireNonNull(installSpecSha256, "installSpecSha256 must not be null")
    val normalizedStaging = stagingDir.toAbsolutePath.normalize()
    val versionPath       = normalizedStaging.resolve(InstalledMetadata.versionFileName)
    val checksumPath      = normalizedStaging.resolve(InstalledMetadata.checksumFileName)
    for
      _ <- Either.cond(
        Files.isDirectory(normalizedStaging, LinkOption.NOFOLLOW_LINKS),
        (),
        "staging directory must be a non-symlink directory"
      )
      normalizedVersion <- InstalledMetadata
        .parseVersionFile(version)
        .toRight(s"invalid version value for ${InstalledMetadata.versionFileName}")
      _ <- rejectExistingMetadataTarget(versionPath, InstalledMetadata.versionFileName)
      _ <- rejectExistingMetadataTarget(checksumPath, InstalledMetadata.checksumFileName)
      fileChecksums <- computeFileChecksums(normalizedStaging)
      metadata =
        InstalledMetadata(normalizedVersion, artifactSha256, fileChecksums, Some(validInstallSpec))
      written <- writeMetadataFiles(versionPath, checksumPath, metadata)
    yield written

  /** Read `.binstaller-version` from `installDir` without following symlinks. */
  def readVersion(installDir: Path): Option[String] =
    val normalizedDir = installDir.toAbsolutePath.normalize()
    if !Files.isDirectory(normalizedDir, LinkOption.NOFOLLOW_LINKS) then None
    else
      readBoundedUtf8File(
        normalizedDir.resolve(InstalledMetadata.versionFileName),
        maxVersionFileBytes
      ).flatMap(InstalledMetadata.parseVersionFile)

  /**
   * Read both `.binstaller-version` and `.binstaller-checksum` without following symlinks.
   *
   * `installSpecSha256` is `None` when the checksum file has no install-spec header.
   */
  def read(installDir: Path): Option[InstalledMetadata] =
    val normalizedDir = installDir.toAbsolutePath.normalize()
    if !Files.isDirectory(normalizedDir, LinkOption.NOFOLLOW_LINKS) then None
    else
      for
        version <- readVersion(normalizedDir)
        parsed  <- readChecksumFileStreaming(
          normalizedDir.resolve(InstalledMetadata.checksumFileName),
          maxChecksumFileBytes
        )
      yield InstalledMetadata(
        version,
        parsed.artifactSha256,
        parsed.fileChecksums,
        parsed.installSpecSha256
      )

  /**
   * Verify every file recorded in `metadata` exists as a non-symlink regular file matching SHA-256.
   */
  def verifyChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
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
            isRegularFileWithinLimit(resolved, maxInstalledFileBytes) &&
            digestRegularFile(resolved, messageDigest, buffer).contains(entry.sha256)

  /** Whether either metadata filename exists (including as a symlink) in `installDir`. */
  def hasAnyMetadataFile(installDir: Path): Boolean = InstalledMetadata.metadataFileNames.exists:
    name =>
      Try(Files.exists(installDir.resolve(name), LinkOption.NOFOLLOW_LINKS)).getOrElse(false)

  private[core] final class BoundedInputStream(underlying: InputStream, maxBytes: Long)
      extends InputStream:
    private var readSoFar: Long   = 0L
    private var exceeded: Boolean = false

    def isExceeded: Boolean = exceeded

    override def read(): Int =
      if exceeded then -1
      else
        val value = underlying.read()
        if value == -1 then -1
        else if readSoFar >= maxBytes then
          exceeded = true
          -1
        else
          readSoFar += 1L
          value

    override def read(buffer: Array[Byte], offset: Int, length: Int): Int =
      val _ = Objects.checkFromIndexSize(offset, length, buffer.length)
      if length == 0 then 0
      else if exceeded then -1
      else
        val remaining = maxBytes - readSoFar
        val maxRead   = if remaining >= length.toLong then length else (remaining + 1L).toInt
        val count     = underlying.read(buffer, offset, maxRead)
        if count > 0 then
          if readSoFar + count.toLong > maxBytes then
            exceeded = true
            -1
          else
            readSoFar += count.toLong
            count
        else count

    override def close(): Unit = underlying.close()

  private def rejectExistingMetadataTarget(path: Path, fileName: String): Either[String, Unit] =
    if Files.isSymbolicLink(path) then
      Left(s"refusing to write $fileName through a symbolic link")
    else if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      Left(s"refusing to overwrite pre-existing $fileName in staging directory")
    else Right(())

  // Stream `.binstaller-checksum` line-by-line through a byte-bounded UTF-8 reader so peak heap
  // stays O(line) even for 16 MiB / 65,536-entry toolchains.
  private[core] def readChecksumFileStreaming(
      path: Path,
      maxBytes: Long
  ): Option[ChecksumFileContents] =
    if !isRegularFileWithinLimit(path, maxBytes) then None
    else
      Using.Manager: use =>
        val raw = use(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))
        parseBoundedChecksumStream(raw, maxBytes)
      .toOption.flatten

  private[core] def parseBoundedChecksumStream(
      input: InputStream,
      maxBytes: Long
  ): Option[ChecksumFileContents] = Using.Manager: use =>
    val bounded = use(BoundedInputStream(input, maxBytes))
    val reader  = use(BufferedReader(InputStreamReader(bounded, PersistedJson.strictUtf8Decoder())))
    val parsed  = InstalledMetadata.parseChecksumLines(reader)
    if bounded.isExceeded then None else parsed
  .toOption.flatten

  // Single `lstat` probe rejecting symlinks, non-regular files, and pre-existing oversized files
  // before opening/hashing them; callers still enforce streaming byte caps as TOCTOU guards.
  private def isRegularFileWithinLimit(path: Path, maxBytes: Long): Boolean = Try:
    val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    attrs.isRegularFile && !attrs.isSymbolicLink && attrs.size() <= maxBytes
  .getOrElse(false)

  private def digestAll(
      files: Vector[(String, Path)]
  ): Either[String, Vector[InstalledFileChecksum]] =
    val messageDigest = Sha256.newMessageDigest()
    val buffer        = Sha256.newBuffer()
    val builder       = Vector.newBuilder[InstalledFileChecksum]
    var error         = Option.empty[String]
    val iter          = files.iterator
    while iter.hasNext && error.isEmpty do
      if Thread.currentThread().isInterrupted then
        throw new InterruptedException("installed metadata hashing interrupted")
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
      InstalledMetadata.renderVersionFile(metadata.version),
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )
    Using.resource(Files.newBufferedWriter(
      checksumPath,
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )): writer =>
      InstalledMetadata.writeChecksumFile(
        writer,
        metadata.artifactSha256,
        metadata.installSpecSha256,
        metadata.fileChecksums
      )
    metadata
  match
    case Success(written) => Right(written)
    case Failure(error)   => Left(Diagnostics.describe(error))

  private def readBoundedUtf8File(path: Path, maxBytes: Int): Option[String] =
    if !isRegularFileWithinLimit(path, maxBytes.toLong) then None
    else
      Try:
        Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)): input =>
          val bytes = input.readNBytes(maxBytes + 1)
          if bytes.length > maxBytes then None
          else decodeStrictUtf8(bytes)
      .toOption.flatten

  private def decodeStrictUtf8(bytes: Array[Byte]): Option[String] =
    Try(PersistedJson.strictUtf8Decoder().decode(ByteBuffer.wrap(bytes)).toString).toOption
