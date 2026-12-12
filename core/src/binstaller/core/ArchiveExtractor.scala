package binstaller.core

import binstaller.config.ArchiveType
import binstaller.config.Diagnostics
import org.tukaani.xz.XZInputStream

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import scala.collection.mutable
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

private[core] enum ArchiveEntryKind:
  case File, Directory

private[core] final case class ArchiveExtractionLimits(
    maxExtractedBytes: Long,
    maxInflatedBytes: Long,
    maxEntries: Int,
    timeBudgetMillis: Long
)

private[core] object ArchiveExtractor:
  // Bytes actually written to disk (the extracted output). Shared with InstalledMetadata so local
  // checksum hashing accepts any extracted regular file up to this limit.
  private[core] val maxExtractedBytes: Long = 1024L * 1024L * 1024L

  // Bytes inflated from the compressed stream, whether written or merely skipped over to reach the
  // next entry. This is the decompression-bomb guard and is deliberately larger than the extracted
  // limit so a legitimate archive whose *written* output is small but whose unused members total
  // more than 1 GiB still extracts — while a bomb (which inflates at >100x) is still rejected.
  private val maxInflatedBytes: Long = 4L * 1024L * 1024L * 1024L

  // Backstops that bound work independently of the byte budgets so a pathological archive cannot
  // stall extraction with millions of tiny members or an unbounded inflation loop. The time budget
  // is generous: the byte/entry budgets are the real bomb guards, so this only catches degenerate
  // stalls and must not trip on a large legitimate archive extracted on a slow machine.
  private[core] val maxEntries: Int            = 65536
  private val extractionTimeBudgetMillis: Long = 300_000L

  // The decoder allocates the dictionary size the block header declares before it reads any data,
  // so a tiny archive can ask for gigabytes. `xz -9` needs about 65 MiB to decode.
  private val xzDecoderMemoryLimitKiB: Int = 256 * 1024

  private val defaultLimits = ArchiveExtractionLimits(
    maxExtractedBytes,
    maxInflatedBytes,
    maxEntries,
    extractionTimeBudgetMillis
  )

  /** Buffered read size for underlying archive files and gzip decompression streams. */
  private val decompressionBufferBytes: Int = 64 * 1024

  /** Shared copy/skip/drain buffer size owned once per extraction run. */
  private[core] val copyBufferBytes: Int = 64 * 1024

  // The time budget is sampled inside the streaming loops too, so one pathological member cannot
  // blow the budget between entry boundaries. 128 chunks of 64 KiB copyBufferBytes is 8 MiB.
  private val deadlineCheckIntervalChunks: Int = 128

  /**
   * Extract the manifest's selected members from an archive file into a staging directory.
   *
   * Always streamed from the file: the archive is never held in the JVM heap, so a multi-hundred
   * megabyte release artifact costs a buffer rather than its own size.
   */
  def extractFile(
      archive: ResolvedArchive,
      artifact: Path,
      stagingDir: Path,
      limits: ArchiveExtractionLimits = defaultLimits
  ): Either[String, Unit] = ArchiveCopyPlan.build(archive, stagingDir).flatMap: plan =>
    Try:
      val run = ExtractionRun(plan, stagingDir, limits)
      // Acquire the raw file stream, buffer, and decompressor inside Using.Manager so a corrupt
      // gzip/xz header or XZ MemoryLimitException thrown from a wrapper constructor still closes
      // the underlying file descriptor deterministically.
      Using.Manager: use =>
        val raw      = use(Files.newInputStream(artifact))
        val buffered = use(BufferedInputStream(raw, decompressionBufferBytes))
        archive.original.archiveType match
          case ArchiveType.Zip =>
            val zip = use(ZipInputStream(buffered))
            streamZipEntries(run, zip)
          case ArchiveType.TarGz =>
            val gzip = use(GZIPInputStream(buffered, decompressionBufferBytes))
            streamTarEntries(run, gzip)
          case ArchiveType.TarXz =>
            val xz = use(XZInputStream(buffered, xzDecoderMemoryLimitKiB))
            streamTarEntries(run, xz)
      .get
      run.finish()
    match
      case Success(_)     => Right(())
      case Failure(error) => Left(Diagnostics.describe(error))

  private def streamZipEntries(run: ExtractionRun, zip: ZipInputStream): Unit =
    var entry = zip.getNextEntry
    while entry != null do
      run.beginEntry()
      val name = ArchivePathSyntax.normalize(entry.getName).fold(
        message => throw IllegalArgumentException(message),
        identity
      )
      run.register(name)
      // Zip entry sizes are advisory and may be absent, so drain the actual inflated bytes and
      // charge the budget per chunk rather than trusting the declared size.
      if entry.isDirectory then streamToEof(zip, sink = None, run)
      else
        run.targetsFor(name) match
          case primary +: extras =>
            writingTo(primary): output =>
              streamToEof(zip, sink = Some(output), run)
            duplicateTo(primary, extras, run.budget)
          case _ => streamToEof(zip, sink = None, run)
      zip.closeEntry()
      entry = zip.getNextEntry

  private def streamTarEntries(run: ExtractionRun, input: InputStream): Unit =
    TarStreamReader.readEntries(input, run.budget, () => run.beginEntry()): (entry, content) =>
      run.register(entry.name)
      entry.kind match
        case ArchiveEntryKind.Directory =>
          // Directory members carry no payload, but skip through the budget defensively so a
          // bogus size cannot inflate unbounded.
          streamBounded(content, sink = None, entry.size, run)
        case ArchiveEntryKind.File => run.targetsFor(entry.name) match
            case primary +: extras =>
              // Charged before a single byte is written, so an oversized member is rejected rather
              // than partially extracted.
              run.budget.extract(entry.size)
              writingTo(primary): output =>
                streamBounded(content, sink = Some(output), entry.size, run, preCharged = true)
              duplicateTo(primary, extras, run.budget)
            case _ => streamBounded(content, sink = None, entry.size, run)

  private def ensureParent(target: Path): Unit =
    Option(target.getParent).foreach(parent => Files.createDirectories(parent))

  // Create the target's parent directories and open it for a full overwrite. TRUNCATE_EXISTING
  // matters: re-extracting over an older, longer file must not leave that file's tail behind, which
  // would silently produce a corrupt binary rather than a failure.
  private def writingTo(target: Path)(body: OutputStream => Unit): Unit =
    ensureParent(target)
    Using.resource(Files.newOutputStream(
      target,
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE
    ))(body)

  // Shared streaming loop for unknown-length streams (zip members): copies to `sink` when present
  // (charging extracted + inflated) or drains to /dev/null (charging inflated only).
  private def streamToEof(
      input: InputStream,
      sink: Option[OutputStream],
      run: ExtractionRun
  ): Unit =
    val buffer = run.copyBuffer
    var count  = input.read(buffer)
    var chunks = 0
    while count != -1 do
      sink match
        case Some(output) =>
          run.budget.extract(count.toLong)
          output.write(buffer, 0, count)
        case None => run.budget.inflate(count.toLong)
      chunks += 1
      if chunks == deadlineCheckIntervalChunks then
        run.checkDeadline()
        chunks = 0
      count = input.read(buffer)

  // Shared streaming loop for known-length streams (tar members): copies to `sink` or skips,
  // failing loudly on premature EOF and sampling the time budget every 8 MiB.
  private def streamBounded(
      input: InputStream,
      sink: Option[OutputStream],
      bytes: Long,
      run: ExtractionRun,
      preCharged: Boolean = false
  ): Unit =
    if !preCharged then run.budget.inflate(bytes)
    if bytes > 0L then
      val buffer    = run.copyBuffer
      var remaining = bytes
      var chunks    = 0
      while remaining > 0 do
        val count = input.read(buffer, 0, math.min(buffer.length.toLong, remaining).toInt)
        if count == -1 then
          throw IllegalArgumentException(TarStreamReader.unexpectedEndOfTarEntry)
        sink.foreach(_.write(buffer, 0, count))
        remaining -= count
        chunks += 1
        if chunks == deadlineCheckIntervalChunks then
          run.checkDeadline()
          chunks = 0

  // A disk-to-disk duplicate does not inflate the archive again, but it is additional extracted
  // output and must consume the on-disk byte budget.
  private def duplicateTo(
      source: Path,
      extras: Vector[Path],
      budget: ExtractedByteBudget
  ): Unit = if extras.nonEmpty then
    val bytes = Files.size(source)
    extras.foreach: target =>
      budget.writeCopy(bytes)
      ensureParent(target)
      val _ = Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)

private[core] object ArchivePathSyntax:

  def normalize(value: String): Either[String, String] =
    val path = value.stripSuffix("/")
    // Archive names are treated as POSIX-like relative paths independent of host OS. The shared
    // syntax rules reject empties, controls, backslashes, drive prefixes, and traversal; absolute
    // roots are rejected below, before copy planning.
    if path == "." then Right(path)
    else
      PathSyntaxRules.validate(path).left.map(archivePathViolation(_, value)).flatMap: _ =>
        if Path.of(path).isAbsolute then Left(s"archive path is absolute: $value")
        else
          val normalized = path.split('/').toVector
            .filterNot(segment => segment.isEmpty || segment == ".")
          if normalized.isEmpty then Right(".")
          else Right(normalized.mkString("/"))

  def resolveInside(root: Path, relative: String): Either[String, Path] =
    val clean = if relative.isEmpty then "." else relative
    validateRelativeTarget(clean).flatMap: _ =>
      SafePaths.resolveInside(root, clean, allowCurrentDirectory = true)

  def join(parent: String, child: String): String = parent match
    case "" | "."                     => child
    case value if value.endsWith("/") => s"$value$child"
    case value                        => s"$value/$child"

  private def validateRelativeTarget(value: String): Either[String, Unit] =
    if value == "." then Right(())
    else normalize(value).map(_ => ())

  private def archivePathViolation(violation: PathSyntaxRules.Violation, value: String): String =
    violation match
      case PathSyntaxRules.Violation.Empty             => "archive path must not be empty"
      case PathSyntaxRules.Violation.ControlCharacters =>
        s"archive path contains control character: $value"
      case PathSyntaxRules.Violation.Backslashes       => s"archive path contains backslash: $value"
      case PathSyntaxRules.Violation.DrivePrefixed     => s"archive path is drive-prefixed: $value"
      case PathSyntaxRules.Violation.TraversalSegments =>
        s"archive path escapes staging directory: $value"

private[core] final case class ArchiveDirPrefix(
    source: String,
    targetRoot: Path,
    origin: String
):
  // Member names are normalized without "." segments, so none starts with "./". The archive root
  // therefore covers every member through the empty prefix.
  val prefix: String = if source == "." then "" else s"$source/"

private[core] final case class ArchiveCopyPlan(
    fileTargets: Map[String, Path],
    fileOrigins: Map[String, String],
    directoryPrefixes: Vector[ArchiveDirPrefix]
)

private[core] object ArchiveCopyPlan:

  def build(archive: ResolvedArchive, stagingDir: Path): Either[String, ArchiveCopyPlan] =
    for
      files <- collectEither(archive.files.map: mapping =>
        for
          source <- ArchivePathSyntax.normalize(mapping.from)
          target <- ArchivePathSyntax.resolveInside(stagingDir, mapping.to)
        yield (source, mapping.from, target))
      directories <- collectEither(archive.directories.map: mapping =>
        for
          source     <- ArchivePathSyntax.normalize(mapping.from)
          targetRoot <- ArchivePathSyntax.resolveInside(stagingDir, mapping.to)
        yield ArchiveDirPrefix(source, targetRoot, mapping.from))
      _ <- rejectDuplicateSources(files.map((source, _, _) => source) ++ directories.map(_.source))
    yield
      val fileTargets = files.map((source, _, target) => source -> target).toMap
      val fileOrigins = files.map((source, origin, _) => source -> origin).toMap
      ArchiveCopyPlan(fileTargets, fileOrigins, directories)

  private def rejectDuplicateSources(sources: Vector[String]): Either[String, Unit] =
    val seen = mutable.HashSet.empty[String]
    sources.find(source => !seen.add(source)) match
      case Some(source) => Left(s"duplicate archive source: $source")
      case None         => Right(())

  private def collectEither[A](values: Vector[Either[String, A]]): Either[String, Vector[A]] =
    val builder = Vector.newBuilder[A]
    var failure = Option.empty[String]
    val iter    = values.iterator
    while iter.hasNext && failure.isEmpty do
      iter.next() match
        case Right(value)  => val _ = builder += value
        case Left(message) => failure = Some(message)
    failure.toLeft(builder.result())

private[core] final class ExtractionRun(
    plan: ArchiveCopyPlan,
    stagingDir: Path,
    limits: ArchiveExtractionLimits
):
  val budget: ExtractedByteBudget = ExtractedByteBudget(limits)
  val copyBuffer: Array[Byte]     = Array.ofDim[Byte](ArchiveExtractor.copyBufferBytes)

  private val normalizedStagingDir: Path = stagingDir.toAbsolutePath.normalize()

  private val deadlineNanos: Long = System.nanoTime() +
    TimeUnit.MILLISECONDS.toNanos(limits.timeBudgetMillis)

  private val seenSources        = mutable.HashSet.empty[String]
  private val usedTargets        = mutable.HashSet.empty[Path]
  private val matchedFiles       = mutable.HashSet.empty[String]
  private val matchedDirectories = mutable.HashSet.empty[String]
  private var entryCount         = 0

  def beginEntry(): Unit =
    entryCount += 1
    if entryCount > limits.maxEntries then
      throw IllegalArgumentException("archive exceeds max entry count")
    checkDeadline()

  // nanoTime rather than currentTimeMillis: the budget measures elapsed work and must not move
  // with wall-clock adjustments. Subtraction is overflow-safe across a nanoTime wrap.
  def checkDeadline(): Unit = if System.nanoTime() - deadlineNanos > 0L then
    throw IllegalArgumentException("archive extraction exceeded time budget")

  def register(name: String): Unit = if !seenSources.add(name) then
    throw IllegalArgumentException(s"duplicate archive member: $name")

  def targetsFor(name: String): Vector[Path] =
    val fileTarget = plan.fileTargets.get(name) match
      case Some(target) =>
        val _ = matchedFiles.add(name)
        Vector(target)
      case None => Vector.empty
    val directoryTargets = plan.directoryPrefixes.flatMap: prefix =>
      if name.startsWith(prefix.prefix) then
        val _        = matchedDirectories.add(prefix.prefix)
        val relative = name.stripPrefix(prefix.prefix)
        // `name` has already passed ArchivePathSyntax.normalize (POSIX relative, no traversal or
        // control chars) and `prefix.targetRoot` passed resolveInside(stagingDir, mapping.to).
        val target =
          if relative.isEmpty || relative == "." then prefix.targetRoot
          else
            val resolved = prefix.targetRoot.resolve(relative).normalize()
            if resolved.startsWith(prefix.targetRoot) &&
              resolved.startsWith(normalizedStagingDir)
            then resolved
            else throw IllegalArgumentException(s"archive path escapes staging directory: $name")
        Vector(target)
      else Vector.empty
    val targets = fileTarget ++ directoryTargets
    targets.foreach: target =>
      if !usedTargets.add(target) then
        throw IllegalArgumentException(s"multiple archive members map to $target")
    targets

  def finish(): Unit =
    plan.fileOrigins.foreach: (source, origin) =>
      if !matchedFiles.contains(source) then
        throw IllegalArgumentException(s"archive member not found: $origin")
    plan.directoryPrefixes.foreach: prefix =>
      if !matchedDirectories.contains(prefix.prefix) then
        throw IllegalArgumentException(s"archive directory not found: ${prefix.origin}")

private[core] final class ExtractedByteBudget private (val limits: ArchiveExtractionLimits):
  private var extracted = 0L
  private var inflated  = 0L

  /** Charge bytes that are inflated AND written to disk (a copied member). */
  def extract(bytes: Long): Unit =
    inflate(bytes)
    extracted = plus(extracted, bytes)
    validateExtractedSize(extracted, limits.maxExtractedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  /** Charge bytes written by a disk-to-disk copy without charging inflation a second time. */
  def writeCopy(bytes: Long): Unit =
    extracted = plus(extracted, bytes)
    validateExtractedSize(extracted, limits.maxExtractedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  /** Charge bytes that are inflated but not written (a skipped, drained, or metadata member). */
  def inflate(bytes: Long): Unit =
    inflated = plus(inflated, bytes)
    validateInflatedSize(inflated, limits.maxInflatedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  def checkDeclaredInflated(bytes: Long): Unit =
    validateInflatedSize(bytes, limits.maxInflatedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  private def plus(current: Long, bytes: Long): Long =
    if bytes < 0L || current > Long.MaxValue - bytes then -1L else current + bytes

  private def validateExtractedSize(bytes: Long, limit: Long): Either[String, Unit] =
    if bytes >= 0 && bytes <= limit then Right(())
    else Left(s"archive exceeds extracted byte limit of $limit bytes")

  private def validateInflatedSize(bytes: Long, limit: Long): Either[String, Unit] =
    if bytes >= 0 && bytes <= limit then Right(())
    else Left(s"archive exceeds inflated byte limit of $limit bytes")

private[core] object ExtractedByteBudget:

  def apply(limits: ArchiveExtractionLimits): ExtractedByteBudget = new ExtractedByteBudget(limits)

private[core] final case class TarEntry(name: String, kind: ArchiveEntryKind, size: Long)

private[core] object TarStreamReader:

  private val blockSize: Int      = 512
  private val nameOffset: Int     = 0
  private val nameLength: Int     = 100
  private val sizeOffset: Int     = 124
  private val sizeLength: Int     = 12
  private val typeFlagOffset: Int = 156
  private val prefixOffset: Int   = 345
  private val prefixLength: Int   = 155

  private[core] val unexpectedEndOfTarEntry: String = "unexpected end of tar entry"
  private val negativeSizeMessage: String           = "tar entry declares a negative size"
  private val truncatedArchiveMessage: String       = "truncated tar archive"

  // A path too long for the 100-byte header field is stored in a GNU 'L'/'K' pseudo-entry or a
  // PAX 'x'/'g' extended header. Payloads are read whole into memory, so they are capped far above
  // PATH_MAX (4096) and also charged against the extraction inflated-byte budget.
  private val maxMetadataBytes: Long = 8192L

  def readEntries(
      input: InputStream,
      budget: ExtractedByteBudget,
      beginHeader: () => Unit
  )(handle: (TarEntry, InputStream) => Unit): Unit =
    val headerBuffer                = Array.ofDim[Byte](blockSize)
    var pendingName: Option[String] = None
    var pendingSize: Option[Long]   = None
    while readTarBlock(input, headerBuffer) && !isZeroBlock(headerBuffer) do
      // Counted before the payload is touched, so a stream of nothing but metadata headers trips
      // the entry-count and time budgets instead of looping forever without reaching a member.
      beginHeader()
      val entryType = headerBuffer(typeFlagOffset).toChar
      val declared  = tarSize(headerBuffer, sizeOffset, sizeLength)
      entryType match
        case 'L' => pendingName = Some(gnuLongName(readMetadata(input, declared, budget)))
        case 'K' =>
          // A long *link* target. The member it names is a link and is rejected on its own header
          // below; consume the payload so that rejection reports the link, not stray bytes.
          val _ = readMetadata(input, declared, budget)
        case 'x' =>
          val records = paxRecords(readMetadata(input, declared, budget))
          records.get("path").foreach(value => pendingName = Some(value))
          records.get("size").foreach(value => pendingSize = Some(paxSize(value, budget)))
        case 'g' => val _ = readMetadata(input, declared, budget)
        case _   =>
          val effectiveSize = pendingSize.getOrElse(declared)
          budget.checkDeclaredInflated(effectiveSize)
          val entry = tarEntry(headerBuffer, effectiveSize, pendingName)
          pendingName = None
          pendingSize = None
          handle(entry, input)
          skipPadding(input, tarPadding(entry.size))

  /** Read a metadata member whole, charging its payload to `budget` and validating padding EOF. */
  private def readMetadata(
      input: InputStream,
      size: Long,
      budget: ExtractedByteBudget
  ): Array[Byte] =
    if size > maxMetadataBytes then
      throw IllegalArgumentException(s"tar metadata entry exceeds $maxMetadataBytes bytes")
    budget.inflate(size)
    val bytes  = Array.ofDim[Byte](size.toInt)
    var offset = 0
    while offset < bytes.length do
      val count = input.read(bytes, offset, bytes.length - offset)
      if count == -1 then throw IllegalArgumentException(unexpectedEndOfTarEntry)
      offset = offset + count
    skipPadding(input, tarPadding(size))
    bytes

  private def gnuLongName(payload: Array[Byte]): String = tarStringRaw(payload, 0, payload.length)

  private def paxRecords(payload: Array[Byte]): Map[String, String] =
    val records = mutable.Map.empty[String, String]
    var offset  = 0
    while offset < payload.length do
      val space = indexOfByte(payload, ' '.toByte, offset, payload.length)
      if space < 0 then throw malformedPaxRecord
      val length = paxRecordLength(payload, offset, space)
      if length > payload.length - offset then throw malformedPaxRecord
      val end = offset + length
      if payload(end - 1) != '\n'.toByte then throw malformedPaxRecord
      val bodyStart = space + 1
      val bodyEnd   = end - 1
      val equals    = indexOfByte(payload, '='.toByte, bodyStart, bodyEnd)
      if equals < 0 then throw malformedPaxRecord
      val key   = new String(payload, bodyStart, equals - bodyStart, StandardCharsets.UTF_8)
      val value = new String(
        payload,
        equals + 1,
        bodyEnd - equals - 1,
        StandardCharsets.UTF_8
      )
      val _ = records.put(key, value)
      offset = end
    records.toMap

  private def paxRecordLength(payload: Array[Byte], offset: Int, space: Int): Int =
    if space == offset then throw malformedPaxRecord
    var value = 0
    var index = offset
    while index < space do
      val digit = payload(index) - '0'.toByte
      if digit < 0 || digit > 9 then throw malformedPaxRecord
      if value > (Int.MaxValue - digit) / 10 then throw malformedPaxRecord
      value = value * 10 + digit
      index += 1
    if value <= space - offset + 1 then throw malformedPaxRecord
    value

  private def paxSize(value: String, budget: ExtractedByteBudget): Long =
    val size =
      try java.lang.Long.parseLong(value.trim)
      catch case _: NumberFormatException => throw malformedPaxRecord
    if size < 0 then throw IllegalArgumentException(negativeSizeMessage)
    budget.checkDeclaredInflated(size)
    size

  private def malformedPaxRecord: IllegalArgumentException =
    IllegalArgumentException("malformed tar extended header record")

  private def indexOfByte(bytes: Array[Byte], value: Byte, from: Int, until: Int): Int =
    var index = from
    while index < until && bytes(index) != value do index += 1
    if index == until then -1 else index

  private def isZeroBlock(block: Array[Byte]): Boolean =
    var index = 0
    while index < block.length && block(index) == 0.toByte do index += 1
    index == block.length

  private def tarEntry(header: Array[Byte], size: Long, longName: Option[String]): TarEntry =
    val fullName = longName match
      case Some(value) => value
      case None        =>
        // Do not call `.trim` on tar filename/prefix fields: Java String.trim strips all bytes
        // <= 0x20 (including ESC, CR, LF, TAB), which would silently hide control characters from
        // PathSyntaxRules.validate instead of rejecting them.
        val name   = tarStringRaw(header, nameOffset, nameLength)
        val prefix = tarStringRaw(header, prefixOffset, prefixLength)
        if prefix.isEmpty then name else s"$prefix/$name"
    val source = ArchivePathSyntax.normalize(fullName).fold(
      message => throw IllegalArgumentException(message),
      identity
    )
    val kind = header(typeFlagOffset).toChar match
      case 0 | '0'   => ArchiveEntryKind.File
      case '5'       => ArchiveEntryKind.Directory
      case '1' | '2' => throw IllegalArgumentException(s"unsafe archive link entry: $source")
      case other => throw IllegalArgumentException(s"unsupported tar entry type '$other': $source")
    TarEntry(source, kind, size)

  private def readTarBlock(input: InputStream, buffer: Array[Byte]): Boolean =
    var offset = 0
    var eof    = false
    while offset < buffer.length && !eof do
      val count = input.read(buffer, offset, buffer.length - offset)
      if count == -1 then
        if offset == 0 then eof = true
        else throw IllegalArgumentException(truncatedArchiveMessage)
      else offset = offset + count
    !eof

  private def tarStringRaw(header: Array[Byte], offset: Int, length: Int): String =
    val limit = offset + length
    var end   = offset
    while end < limit && header(end) != 0.toByte do end += 1
    if end == offset then ""
    else new String(header, offset, end - offset, StandardCharsets.UTF_8)

  private def tarSize(header: Array[Byte], offset: Int, length: Int): Long =
    val first = header(offset) & 0xff
    val size  =
      if (first & 0x80) != 0 then decodeBase256(header, offset, length)
      else tarOctal(header, offset, length)
    if size < 0 then throw IllegalArgumentException(negativeSizeMessage)
    size

  private def decodeBase256(header: Array[Byte], offset: Int, length: Int): Long =
    if (header(offset) & 0x40) != 0 then
      throw IllegalArgumentException(negativeSizeMessage)
    var value = 0L
    var index = 0
    while index < length do
      val raw = if index == 0 then header(offset) & 0x7f else header(offset + index) & 0xff
      if value > (Long.MaxValue >>> 8) then
        throw IllegalArgumentException("tar entry size exceeds supported range")
      value = (value << 8) | raw.toLong
      index += 1
    value

  private def tarOctal(header: Array[Byte], offset: Int, length: Int): Long =
    val value = tarStringRaw(header, offset, length).trim
    if value.isEmpty then 0L else java.lang.Long.parseLong(value, 8)

  private def tarPadding(size: Long): Long =
    val remainder = size % blockSize.toLong
    if remainder == 0L then 0L else blockSize.toLong - remainder

  private def skipPadding(input: InputStream, bytes: Long): Unit =
    var remaining = bytes
    while remaining > 0 do
      val skipped = input.skip(remaining)
      if skipped <= 0 then
        if input.read() == -1 then throw IllegalArgumentException(truncatedArchiveMessage)
        else remaining -= 1
      else remaining -= skipped
