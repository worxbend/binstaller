package binstaller.core

import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * One tar member as extraction sees it. `executable` is whether the header mode grants execute to
 * anyone; nothing else of the mode is kept.
 */
private[core] final case class TarEntry(
    name: String,
    kind: ArchiveEntryKind,
    size: Long,
    executable: Boolean
)

private[core] object TarStreamReader:

  private final case class PaxOverrides(path: Option[String], size: Option[String])

  private val paxPathKeyBytes: Array[Byte] = "path".getBytes(StandardCharsets.US_ASCII)
  private val paxSizeKeyBytes: Array[Byte] = "size".getBytes(StandardCharsets.US_ASCII)

  private val blockSize: Int      = 512
  private val nameOffset: Int     = 0
  private val nameLength: Int     = 100
  private val modeOffset: Int     = 100
  private val modeLength: Int     = 8
  private val sizeOffset: Int     = 124
  private val sizeLength: Int     = 12
  private val typeFlagOffset: Int = 156
  private val prefixOffset: Int   = 345
  private val prefixLength: Int   = 155

  private[core] val unexpectedEndOfTarEntry: String = "unexpected end of tar entry"
  private val negativeSizeMessage: String           = "tar entry declares a negative size"
  private val invalidSizeMessage: String            = "invalid tar entry size"
  private val invalidModeMessage: String            = "invalid tar entry mode"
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
        case 'L' =>
          pendingName = Some(gnuLongName(readMetadata(input, declared, budget, headerBuffer)))
        case 'K' =>
          // A long *link* target. The member it names is a link and is rejected on its own header
          // below; consume the payload so that rejection reports the link, not stray bytes.
          val _ = readMetadata(input, declared, budget, headerBuffer)
        case 'x' =>
          val overrides = parsePaxOverrides(readMetadata(input, declared, budget, headerBuffer))
          overrides.path.foreach(value => pendingName = Some(value))
          overrides.size.foreach(value => pendingSize = Some(paxSize(value, budget)))
        case 'g' => val _ = readMetadata(input, declared, budget, headerBuffer)
        case _   =>
          val effectiveSize = pendingSize.getOrElse(declared)
          budget.checkDeclaredInflated(effectiveSize)
          val entry = tarEntry(headerBuffer, effectiveSize, pendingName)
          pendingName = None
          pendingSize = None
          handle(entry, input)
          skipPadding(input, tarPadding(entry.size), headerBuffer)

  /** Read a metadata member whole, charging its payload to `budget` and validating padding EOF. */
  private def readMetadata(
      input: InputStream,
      size: Long,
      budget: ExtractedByteBudget,
      scratchBuffer: Array[Byte]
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
    skipPadding(input, tarPadding(size), scratchBuffer)
    bytes

  private def gnuLongName(payload: Array[Byte]): String = tarStringRaw(payload, 0, payload.length)

  // Single-pass PAX parser: validates framing of every extended-header record identically while
  // decoding UTF-8 values only for the two keys (`path` and `size`) that tar extraction consults.
  private def parsePaxOverrides(payload: Array[Byte]): PaxOverrides =
    var path   = Option.empty[String]
    var size   = Option.empty[String]
    var offset = 0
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
      val keyLen = equals - bodyStart
      if bytesMatch(payload, bodyStart, keyLen, paxPathKeyBytes) then
        path = Some(new String(
          payload,
          equals + 1,
          bodyEnd - equals - 1,
          StandardCharsets.UTF_8
        ))
      else if bytesMatch(payload, bodyStart, keyLen, paxSizeKeyBytes) then
        size = Some(new String(
          payload,
          equals + 1,
          bodyEnd - equals - 1,
          StandardCharsets.UTF_8
        ))
      offset = end
    PaxOverrides(path, size)

  private def bytesMatch(
      bytes: Array[Byte],
      offset: Int,
      length: Int,
      expected: Array[Byte]
  ): Boolean =
    if length != expected.length then false
    else
      var index   = 0
      var matches = true
      while index < length && matches do
        if bytes(offset + index) != expected(index) then matches = false
        index += 1
      matches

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
    if kind == ArchiveEntryKind.File && source == "." then
      throw IllegalArgumentException("archive file member must not name root directory '.'")
    // Only file members' modes are consulted, so a directory header with an odd mode is no reason
    // to refuse the archive; every file member's mode is validated, mapped or not, as its size is.
    // A base-256 byte (0x80 or above) is not an octal digit and is rejected: no writer uses
    // base-256 for a mode. PAX defines no mode keyword, and the 'L', 'K', 'x' and 'g'
    // pseudo-entries never reach this point.
    val executable = kind == ArchiveEntryKind.File &&
      ArchiveMemberMode.grantsExecute(tarOctal(header, modeOffset, modeLength, invalidModeMessage))
    TarEntry(source, kind, size, executable)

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
      else tarOctal(header, offset, length, invalidSizeMessage)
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

  private def tarOctal(
      header: Array[Byte],
      offset: Int,
      length: Int,
      invalidMessage: String
  ): Long =
    val end   = indexOfByteOrEnd(header, 0.toByte, offset, offset + length)
    val start = skipLeadingSpaces(header, offset, end)
    if start == end then 0L
    else
      val digitEnd = indexOfByteOrEnd(header, ' '.toByte, start, end)
      val value    = parseOctalDigits(header, start, digitEnd, invalidMessage)
      requireTrailingSpaces(header, digitEnd, end, invalidMessage)
      value

  private def indexOfByteOrEnd(bytes: Array[Byte], value: Byte, from: Int, until: Int): Int =
    var index = from
    while index < until && bytes(index) != value do index += 1
    index

  private def skipLeadingSpaces(bytes: Array[Byte], from: Int, until: Int): Int =
    var index = from
    while index < until && bytes(index) == ' '.toByte do index += 1
    index

  private def parseOctalDigits(
      header: Array[Byte],
      from: Int,
      until: Int,
      invalidMessage: String
  ): Long =
    var value = 0L
    var index = from
    while index < until do
      val byte = header(index)
      if byte < '0'.toByte || byte > '7'.toByte then
        throw IllegalArgumentException(invalidMessage)
      val digit = (byte - '0'.toByte).toLong
      if value > (Long.MaxValue - digit) / 8L then
        throw IllegalArgumentException(invalidMessage)
      value = (value << 3) | digit
      index += 1
    value

  private def requireTrailingSpaces(
      header: Array[Byte],
      from: Int,
      until: Int,
      invalidMessage: String
  ): Unit =
    var index = from
    while index < until do
      if header(index) != ' '.toByte then
        throw IllegalArgumentException(invalidMessage)
      index += 1

  private def tarPadding(size: Long): Int =
    val remainder = (size % blockSize.toLong).toInt
    if remainder == 0 then 0 else blockSize - remainder

  // Drain tar block padding into the caller-owned 512-byte headerBuffer instead of calling
  // InputStream.skip: XZInputStream does not override skip(), so skip() would allocate a fresh
  // byte[] on every non-512-aligned entry.
  private def skipPadding(input: InputStream, bytes: Int, scratchBuffer: Array[Byte]): Unit =
    var remaining = bytes
    while remaining > 0 do
      val count = input.read(scratchBuffer, 0, math.min(remaining, scratchBuffer.length))
      if count == -1 then throw IllegalArgumentException(truncatedArchiveMessage)
      remaining -= count
