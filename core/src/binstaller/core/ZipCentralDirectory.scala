package binstaller.core

import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CharsetDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import scala.collection.mutable
import scala.util.Using

/**
 * The zip members whose central-directory record marks them as executable Unix files.
 *
 * ZipInputStream sees only local headers, and those carry no external attributes: the Unix mode
 * lives in the central directory, so it is read from the file before the members are streamed. Like
 * TarStreamReader, this reader throws IllegalArgumentException with a domain message, and
 * ArchiveExtractor's Try turns that into a Left.
 *
 * Records are checked against local headers only through their names: a member the central
 * directory leaves out keeps the default mode, and a record with no local header is ignored, so
 * neither is a reason to reject the archive.
 */
private[core] object ZipCentralDirectory:

  /** Where the directory starts, its size, its record count, and the position it must end at. */
  private final case class Location(offset: Long, size: Long, entries: Long, end: Long)

  // End of central directory record: its fixed part, and the longest comment that may follow it.
  private val endRecordSignature: Int = 0x06054b50
  private val endRecordLength: Int    = 22
  private val maxCommentLength: Int   = 0xffff

  // The ZIP64 locator sits directly before the end record and points at the ZIP64 end record, which
  // directly follows the central directory.
  private val zip64LocatorSignature: Int   = 0x07064b50
  private val zip64LocatorLength: Int      = 20
  private val zip64EndRecordSignature: Int = 0x06064b50
  private val zip64EndRecordLength: Int    = 56

  // A central-directory record's fixed part, followed by its name, extra field and comment.
  private val centralHeaderSignature: Int   = 0x02014b50
  private val centralHeaderLength: Int      = 46
  private val madeByOffset: Int             = 4
  private val nameLengthOffset: Int         = 28
  private val extraLengthOffset: Int        = 30
  private val commentLengthOffset: Int      = 32
  private val externalAttributesOffset: Int = 38

  // Hosts in "version made by" whose external attributes carry a Unix st_mode in their high 16
  // bits. Go's archive/zip also treats 19 (OS X) as Unix.
  private val unixHost: Int  = 3
  private val macOsHost: Int = 19

  // The st_mode file-type field (octal 0170000) and its regular-file value (octal 0100000).
  private val fileTypeMask: Int    = 0xf000
  private val regularFileType: Int = 0x8000

  // 65536 entries at under 200 bytes a record is about 12 MiB, so this leaves 5x headroom while
  // bounding the name sets held in memory, as TarStreamReader.maxMetadataBytes does for tar.
  private val maxCentralDirectoryBytes: Long = 64L * 1024L * 1024L

  private val streamBufferBytes: Int = 64 * 1024

  private val endRecordNotFoundMessage: String = "zip end of central directory record not found"
  private val malformedMessage: String         = "malformed zip central directory"
  private val multiDiskMessage: String         = "multi-disk zip archives are not supported"

  def executableMembers(artifact: Path, run: ExtractionRun): Set[String] =
    run.checkDeadline()
    val location = locate(artifact, run.budget.limits.maxEntries)
    scan(artifact, location, run)

  private def locate(artifact: Path, maxEntries: Int): Location =
    val fileSize = Files.size(artifact)
    if fileSize < endRecordLength then throw IllegalArgumentException(endRecordNotFoundMessage)
    val tailLength = math.min(
      fileSize,
      (endRecordLength + maxCommentLength + zip64LocatorLength).toLong
    ).toInt
    val tailStart = fileSize - tailLength
    val tail      = readAt(artifact, tailStart, tailLength)
    val endRecord = endRecordIndex(tail)
    val position  = tailStart + endRecord
    val location  =
      if hasZip64Locator(tail, endRecord) then zip64Location(artifact, tail, endRecord, position)
      else classicLocation(tail, endRecord, position)
    validated(location, maxEntries)

  // The end record is the last one whose comment (length at +20) ends exactly at the last byte of
  // the file, so a signature inside a real comment is passed over. Failing that, it is the last one
  // whose comment fits: a zip padded after its end record still installs, as it did before archive
  // modes were read and as the JDK's ZipFile allows. validated still requires the directory to line
  // up with that record, and the padding is never read. A crafted comment can still end in a fake
  // record, but the archive is untrusted anyway, so such a record can only change execute bits or
  // get the archive rejected.
  private def endRecordIndex(tail: ByteBuffer): Int = lastEndRecordIndex(tail, _ == tail.limit())
    .orElse(lastEndRecordIndex(tail, _ <= tail.limit()))
    .getOrElse(throw IllegalArgumentException(endRecordNotFoundMessage))

  private def lastEndRecordIndex(tail: ByteBuffer, acceptsCommentEnd: Int => Boolean): Option[Int] =
    (tail.limit() - endRecordLength to 0 by -1).find: index =>
      tail.getInt(index) == endRecordSignature &&
        acceptsCommentEnd(index + endRecordLength + unsignedShort(tail, index + 20))

  private def hasZip64Locator(tail: ByteBuffer, endRecord: Int): Boolean =
    endRecord >= zip64LocatorLength &&
      tail.getInt(endRecord - zip64LocatorLength) == zip64LocatorSignature

  // End record fields: this disk +4, the directory's first disk +6, records on this disk +8,
  // records in total +10, directory size +12, directory offset +16. The directory must end where
  // the end record starts.
  private def classicLocation(tail: ByteBuffer, endRecord: Int, position: Long): Location =
    val entries = unsignedShort(tail, endRecord + 10)
    if unsignedShort(tail, endRecord + 4) != 0 || unsignedShort(tail, endRecord + 6) != 0 ||
      unsignedShort(tail, endRecord + 8) != entries
    then throw IllegalArgumentException(multiDiskMessage)
    Location(
      offset = unsignedInt(tail, endRecord + 16),
      size = unsignedInt(tail, endRecord + 12),
      entries = entries.toLong,
      end = position
    )

  // Locator field: the ZIP64 end record's offset +8. ZIP64 end record fields: this disk +16, the
  // directory's first disk +20, records on this disk +24, records in total +32, directory size +40,
  // directory offset +48. The directory must end where the ZIP64 end record starts.
  private def zip64Location(
      artifact: Path,
      tail: ByteBuffer,
      endRecord: Int,
      position: Long
  ): Location =
    val recordOffset = tail.getLong(endRecord - zip64LocatorLength + 8)
    // Subtractive, so an offset near Long.MaxValue cannot overflow its way past the bound.
    if recordOffset < 0L || recordOffset > position - zip64LocatorLength - zip64EndRecordLength then
      throw malformed
    val record = readAt(artifact, recordOffset, zip64EndRecordLength)
    if record.getInt(0) != zip64EndRecordSignature then throw malformed
    val entries = record.getLong(32)
    if record.getInt(16) != 0 || record.getInt(20) != 0 || record.getLong(24) != entries then
      throw IllegalArgumentException(multiDiskMessage)
    Location(
      offset = record.getLong(48),
      size = record.getLong(40),
      entries = entries,
      end = recordOffset
    )

  // ZIP64 counts and sizes are signed on read, so negatives are refused first. With the size
  // bounded and both values non-negative, `end - size` cannot overflow.
  private def validated(location: Location, maxEntries: Int): Location =
    if location.entries < 0L || location.size < 0L then throw malformed
    if location.entries > maxEntries.toLong then
      throw IllegalArgumentException("archive exceeds max entry count")
    if location.size > maxCentralDirectoryBytes then
      throw IllegalArgumentException(
        s"zip central directory exceeds $maxCentralDirectoryBytes bytes"
      )
    if location.offset < 0L || location.offset != location.end - location.size then throw malformed
    location

  private def scan(artifact: Path, location: Location, run: ExtractionRun): Set[String] =
    val header = ByteBuffer.wrap(Array.ofDim[Byte](centralHeaderLength))
      .order(ByteOrder.LITTLE_ENDIAN)
    val decoder = StandardCharsets.UTF_8.newDecoder()
    // Borrowed for names: it is 64 KiB, at least the 65535-byte name maximum, and free because the
    // scan finishes before any member is copied through it.
    val names      = run.copyBuffer
    val seen       = mutable.HashSet.empty[String]
    val executable = Set.newBuilder[String]
    Using.resource(BufferedInputStream(Files.newInputStream(artifact), streamBufferBytes)): input =>
      input.skipNBytes(location.offset)
      var remaining = location.size
      var index     = 0L
      while index < location.entries do
        run.checkDeadline()
        remaining -= readHeader(input, header, remaining)
        val name = readName(input, header, names, decoder)
        if !seen.add(name) then throw IllegalArgumentException(s"duplicate archive member: $name")
        if recordsExecutableFile(header) then
          val _ = executable += name
        index += 1
    // Bytes left after the last record, such as a digital-signature record, are tolerated.
    executable.result()

  // Returns the record's whole length, which must fit in what is left of the directory: the reads
  // of its name, extra field and comment that follow then never leave it.
  private def readHeader(input: InputStream, header: ByteBuffer, remaining: Long): Int =
    readFully(input, header.array(), centralHeaderLength)
    if header.getInt(0) != centralHeaderSignature then throw malformed
    val length = centralHeaderLength +
      unsignedShort(header, nameLengthOffset) +
      unsignedShort(header, extraLengthOffset) +
      unsignedShort(header, commentLengthOffset)
    if length > remaining then throw malformed
    length

  // ZipInputStream refuses local names that are not UTF-8, so these are decoded as strictly: a
  // lenient decode would let distinct names alias each other through U+FFFD.
  private def readName(
      input: InputStream,
      header: ByteBuffer,
      names: Array[Byte],
      decoder: CharsetDecoder
  ): String =
    val length = unsignedShort(header, nameLengthOffset)
    readFully(input, names, length)
    input.skipNBytes(
      unsignedShort(header, extraLengthOffset).toLong + unsignedShort(header, commentLengthOffset)
    )
    val raw =
      try decoder.decode(ByteBuffer.wrap(names, 0, length)).toString
      catch case _: CharacterCodingException => throw malformed
    ArchivePathSyntax.normalize(raw).fold(
      message => throw IllegalArgumentException(message),
      identity
    )

  // Other hosts record no Unix mode. A symlink-typed entry is extracted by ZipInputStream as a plain
  // file holding the link text, and must not become executable.
  private def recordsExecutableFile(header: ByteBuffer): Boolean =
    val host     = unsignedShort(header, madeByOffset) >>> 8
    val mode     = header.getInt(externalAttributesOffset) >>> 16
    val fileType = mode & fileTypeMask
    (host == unixHost || host == macOsHost) &&
    (fileType == 0 || fileType == regularFileType) &&
    ArchiveMemberMode.grantsExecute(mode.toLong)

  // Every read here, as in scan, goes through Files.newInputStream, whose channel is uninterruptible,
  // unlike Files.newByteChannel's (JDK 21 and 25 FileSystemProvider.newInputStream). A cancel
  // therefore surfaces as checkDeadline's InterruptedException, never as a
  // ClosedByInterruptException extraction failure. Callers pass only validated positions, so the
  // skip never runs past the end of the file.
  private def readAt(artifact: Path, position: Long, length: Int): ByteBuffer =
    Using.resource(Files.newInputStream(artifact)): input =>
      input.skipNBytes(position)
      val bytes = Array.ofDim[Byte](length)
      readFully(input, bytes, length)
      ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

  private def readFully(input: InputStream, buffer: Array[Byte], length: Int): Unit =
    if input.readNBytes(buffer, 0, length) != length then throw malformed

  private def unsignedShort(buffer: ByteBuffer, index: Int): Int = buffer.getShort(index) & 0xffff

  private def unsignedInt(buffer: ByteBuffer, index: Int): Long = buffer.getInt(index) & 0xffffffffL

  private def malformed: IllegalArgumentException = IllegalArgumentException(malformedMessage)
