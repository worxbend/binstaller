package binstaller.core

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import scala.util.Using

/** Byte-level builders for the zip, tar, tar.gz and tar.xz fixtures the extraction tests stream. */
private[core] trait ArchiveByteFixtures:

  protected def sha256(bytes: Array[Byte]): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    digest.map(byte => f"${byte & 0xff}%02x").mkString

  protected def zipArchive(entries: Vector[(String, String)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    Using.resource(ZipOutputStream(output)): zip =>
      entries.foreach:
        case (name, content) =>
          zip.putNextEntry(ZipEntry(name))
          zip.write(content.getBytes(StandardCharsets.UTF_8))
          zip.closeEntry()
    output.toByteArray

  /** Scala 3 has no octal literals, so file modes are written as their octal digits. */
  protected def octal(digits: String): Int = Integer.parseInt(digits, 8)

  /**
   * Hand-built STORED local headers, which `ZipOutputStream` refuses to write twice under one name,
   * followed by one central-directory record per `centralNames` entry and an end record. Each
   * central record points at the first local header of its name, so the central directory can list
   * a member once while the local headers repeat it, or the other way round. An empty
   * `centralNames` lists every local header's name, in order.
   */
  protected def zipArchiveWithDuplicateLocalEntries(
      entries: Vector[(String, String)],
      centralNames: Vector[String] = Vector.empty
  ): Array[Byte] =
    val output       = ByteArrayOutputStream()
    val localHeaders = entries.map:
      case (name, content) =>
        val header = StoredLocalHeader(name, content, output.size())
        writeLittleInt(output, 0x04034b50)
        writeLittleShort(output, 20)
        writeLittleShort(output, 0)
        writeLittleShort(output, 0)
        writeLittleShort(output, 0)
        writeLittleShort(output, 0)
        writeLittleInt(output, header.crc)
        writeLittleInt(output, header.contentBytes.length)
        writeLittleInt(output, header.contentBytes.length)
        writeLittleShort(output, header.nameBytes.length)
        writeLittleShort(output, 0)
        output.write(header.nameBytes)
        output.write(header.contentBytes)
        header
    val listed          = if centralNames.isEmpty then entries.map(_._1) else centralNames
    val directoryOffset = output.size()
    listed.foreach: name =>
      val header = localHeaders.find(_.name == name).getOrElse(
        throw IllegalArgumentException(s"no local header named $name")
      )
      writeLittleInt(output, 0x02014b50)
      writeLittleShort(output, 20)
      writeLittleShort(output, 20)
      writeLittleShort(output, 0)
      writeLittleShort(output, 0)
      writeLittleInt(output, 0)
      writeLittleInt(output, header.crc)
      writeLittleInt(output, header.contentBytes.length)
      writeLittleInt(output, header.contentBytes.length)
      writeLittleShort(output, header.nameBytes.length)
      writeLittleShort(output, 0)
      writeLittleShort(output, 0)
      writeLittleShort(output, 0)
      writeLittleShort(output, 0)
      writeLittleInt(output, 0)
      writeLittleInt(output, header.offset)
      output.write(header.nameBytes)
    writeEndRecord(output, listed.length, output.size() - directoryOffset, directoryOffset)
    output.toByteArray

  private final case class StoredLocalHeader(name: String, content: String, offset: Int):
    val nameBytes: Array[Byte]    = name.getBytes(StandardCharsets.UTF_8)
    val contentBytes: Array[Byte] = content.getBytes(StandardCharsets.UTF_8)

    val crc: Int =
      val checksum = CRC32()
      checksum.update(contentBytes)
      checksum.getValue.toInt

  private def writeEndRecord(
      output: ByteArrayOutputStream,
      records: Int,
      directorySize: Int,
      directoryOffset: Int
  ): Unit =
    writeLittleInt(output, 0x06054b50)
    writeLittleShort(output, 0)
    writeLittleShort(output, 0)
    writeLittleShort(output, records)
    writeLittleShort(output, records)
    writeLittleInt(output, directorySize)
    writeLittleInt(output, directoryOffset)
    writeLittleShort(output, 0)

  /**
   * A `ZipOutputStream` zip whose central-directory records for the names in `modes` claim the
   * given (host system, Unix st_mode) pair. `ZipOutputStream` itself always records host 0 (MS-DOS)
   * and no attributes, so the pair is patched into the "version made by" high byte and the high 16
   * bits of the external attributes, exactly where Info-ZIP and Go's archive/zip put them.
   */
  protected def zipArchiveWithUnixModes(
      entries: Vector[(String, String)],
      modes: Map[String, (Int, Int)],
      comment: String = ""
  ): Array[Byte] =
    val output = ByteArrayOutputStream()
    Using.resource(ZipOutputStream(output)): zip =>
      if comment.nonEmpty then zip.setComment(comment)
      entries.foreach:
        case (name, content) =>
          zip.putNextEntry(ZipEntry(name))
          zip.write(content.getBytes(StandardCharsets.UTF_8))
          zip.closeEntry()
    val bytes = output.toByteArray
    centralRecords(bytes, comment.getBytes(StandardCharsets.UTF_8).length).foreach:
      (record, name) =>
        modes.get(name).foreach: (host, stMode) =>
          bytes(record + 5) = host.toByte
          patchLittleEndian(bytes, record + 38, stMode.toLong << 16, 4)
    bytes

  /**
   * A copy of a comment-less zip whose central-directory name `name` starts with 0xFF, a byte that
   * is never valid UTF-8. The local header keeps the valid name.
   */
  protected def withMalformedCentralName(zip: Array[Byte], name: String): Array[Byte] =
    val bytes  = zip.clone()
    val record = centralRecords(bytes, 0).collectFirst:
      case (offset, `name`) => offset
    .getOrElse(throw IllegalArgumentException(s"no central record named $name"))
    bytes(record + 46) = 0xff.toByte
    bytes

  /**
   * The same comment-less zip with a ZIP64 end record and locator in front of an end record whose
   * counts, size and offset are saturated, as a writer must lay out an archive past 4 GiB or 65535
   * members. The central directory and every member are unchanged.
   */
  protected def asZip64(zip: Array[Byte]): Array[Byte] =
    val endRecord = zip.length - 22
    val records   = littleEndianAt(zip, endRecord + 10, 2)
    val size      = littleEndianAt(zip, endRecord + 12, 4)
    val offset    = littleEndianAt(zip, endRecord + 16, 4)
    val output    = ByteArrayOutputStream()
    output.write(zip, 0, endRecord)
    writeLittleInt(output, 0x06064b50)
    writeLittleLong(output, 44L)
    writeLittleShort(output, 45)
    writeLittleShort(output, 45)
    writeLittleInt(output, 0)
    writeLittleInt(output, 0)
    writeLittleLong(output, records)
    writeLittleLong(output, records)
    writeLittleLong(output, size)
    writeLittleLong(output, offset)
    writeLittleInt(output, 0x07064b50)
    writeLittleInt(output, 0)
    writeLittleLong(output, offset + size)
    writeLittleInt(output, 1)
    writeEndRecord(output, 0xffff, 0xffffffff, 0xffffffff)
    output.toByteArray

  /** A copy of a comment-less zip whose end-record field at `fieldOffset` holds `value`. */
  protected def withEndRecordField(
      zip: Array[Byte],
      fieldOffset: Int,
      value: Long,
      width: Int
  ): Array[Byte] =
    val bytes = zip.clone()
    patchLittleEndian(bytes, bytes.length - 22 + fieldOffset, value, width)
    bytes

  /** A copy of an [[asZip64]] archive whose locator points its ZIP64 end record at `value`. */
  protected def withLocatorOffset(zip64: Array[Byte], value: Long): Array[Byte] =
    val bytes = zip64.clone()
    patchLittleEndian(bytes, bytes.length - 22 - 20 + 8, value, 8)
    bytes

  /** The little-endian unsigned field of `width` bytes at `offset`. */
  protected def littleEndianAt(bytes: Array[Byte], offset: Int, width: Int): Long =
    (0 until width).foldLeft(0L): (value, index) =>
      value | ((bytes(offset + index) & 0xffL) << (8 * index))

  /** Each central-directory record's offset and name, walked from the end record. */
  private def centralRecords(zip: Array[Byte], commentLength: Int): Vector[(Int, String)] =
    val endRecord                   = zip.length - 22 - commentLength
    def field(record: Int, at: Int) = littleEndianAt(zip, record + at, 2).toInt
    def recordLength(record: Int)   = 46 + field(record, 28) + field(record, 30) + field(record, 32)
    def recordName(record: Int)     =
      String(zip, record + 46, field(record, 28), StandardCharsets.UTF_8)
    val first   = littleEndianAt(zip, endRecord + 16, 4).toInt
    val records = littleEndianAt(zip, endRecord + 10, 2).toInt
    Iterator.iterate(first)(record => record + recordLength(record))
      .take(records)
      .map(record => record -> recordName(record))
      .toVector

  private def patchLittleEndian(bytes: Array[Byte], offset: Int, value: Long, width: Int): Unit =
    (0 until width).foreach: index =>
      bytes(offset + index) = (value >>> (8 * index)).toByte

  protected def writeLittleShort(output: ByteArrayOutputStream, value: Int): Unit =
    output.write(value & 0xff)
    output.write((value >>> 8) & 0xff)

  protected def writeLittleInt(output: ByteArrayOutputStream, value: Int): Unit =
    writeLittleShort(output, value & 0xffff)
    writeLittleShort(output, (value >>> 16) & 0xffff)

  private def writeLittleLong(output: ByteArrayOutputStream, value: Long): Unit =
    writeLittleInt(output, value.toInt)
    writeLittleInt(output, (value >>> 32).toInt)

  protected def tarGzArchive(entries: Vector[(String, String)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    val gzip   = GZIPOutputStream(output)
    entries.foreach:
      case (name, content) =>
        val bytes = content.getBytes(StandardCharsets.UTF_8)
        gzip.write(tarHeader(name, bytes.length, '0'))
        gzip.write(bytes)
        val padding = (512 - (bytes.length % 512)) % 512
        gzip.write(Array.fill[Byte](padding)(0))
    gzip.write(Array.fill[Byte](1024)(0))
    gzip.close()
    output.toByteArray

  protected def tarXzArchive(entries: Vector[(String, String)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    val xz     = XZOutputStream(output, LZMA2Options())
    entries.foreach:
      case (name, content) =>
        val bytes = content.getBytes(StandardCharsets.UTF_8)
        xz.write(tarHeader(name, bytes.length, '0'))
        xz.write(bytes)
        val padding = (512 - (bytes.length % 512)) % 512
        xz.write(Array.fill[Byte](padding)(0))
    xz.write(Array.fill[Byte](1024)(0))
    xz.close()
    output.toByteArray

  /**
   * A tar.xz whose block header claims a 1 GiB LZMA2 dictionary. The payload is untouched: a
   * decoder sizes its window from this one header byte before it reads any data.
   */
  protected def tarXzArchiveDeclaringGiBDictionary(entries: Vector[(String, String)]): Array[Byte] =
    val archive           = tarXzArchive(entries)
    val blockHeaderStart  = 12
    val blockHeaderLength = ((archive(blockHeaderStart) & 0xff) + 1) * 4
    val checksumStart     = blockHeaderStart + blockHeaderLength - 4
    val gibDictionaryCode = 36
    archive(blockHeaderStart + 4) = gibDictionaryCode.toByte
    val checksum = CRC32()
    checksum.update(archive, blockHeaderStart, blockHeaderLength - 4)
    (0 until 4).foreach: index =>
      archive(checksumStart + index) = (checksum.getValue >>> (8 * index)).toByte
    archive

  protected def tarGzArchiveWithDirectories(
      directories: Vector[String],
      files: Vector[(String, String)]
  ): Array[Byte] =
    val output = ByteArrayOutputStream()
    val gzip   = GZIPOutputStream(output)
    directories.foreach: name =>
      gzip.write(tarHeader(name, 0, '5'))
    files.foreach:
      case (name, content) =>
        val bytes = content.getBytes(StandardCharsets.UTF_8)
        gzip.write(tarHeader(name, bytes.length, '0'))
        gzip.write(bytes)
        val padding = (512 - (bytes.length % 512)) % 512
        gzip.write(Array.fill[Byte](padding)(0))
    gzip.write(Array.fill[Byte](1024)(0))
    gzip.close()
    output.toByteArray

  /**
   * A tar.gz whose names are carried by GNU "@LongLink" pseudo-entries, exactly as GNU tar writes a
   * path that does not fit the 100-byte header field: the real header keeps only the truncated
   * name, so a reader that ignores the pseudo-entry sees the wrong member.
   */
  protected def tarGzArchiveWithLongNames(entries: Vector[(String, String)]): Array[Byte] =
    gzipped(longNameTarBytes(entries))

  /** The tar.xz form of [[tarGzArchiveWithLongNames]] — the shape zig's release artifact has. */
  protected def tarXzArchiveWithLongNames(entries: Vector[(String, String)]): Array[Byte] =
    xzCompressed(longNameTarBytes(entries))

  protected def longNameTarBytes(entries: Vector[(String, String)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    entries.foreach:
      case (name, content) =>
        writeLongNameEntry(output, name)
        writeTarMember(output, name, content)
    output.write(Array.fill[Byte](1024)(0))
    output.toByteArray

  /**
   * A tar.gz whose names arrive in PAX extended headers (typeflag 'x' with a "path" attribute), as
   * bsdtar and Go's archive/tar write them. As with the GNU form, the real header keeps only the
   * truncated name.
   */
  protected def tarGzArchiveWithPaxNames(entries: Vector[(String, String)]): Array[Byte] =
    gzipped(paxTarBytes(entries))

  protected def paxTarBytes(entries: Vector[(String, String)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    entries.foreach:
      case (name, content) =>
        writePaxHeader(output, 'x', Vector("path" -> name))
        writeTarMember(output, name, content)
    output.write(Array.fill[Byte](1024)(0))
    output.toByteArray

  /** One PAX extended header member: typeflag 'x' (per-entry) or 'g' (whole archive). */
  protected def writePaxHeader(
      output: OutputStream,
      entryType: Char,
      records: Vector[(String, String)]
  ): Unit =
    val payload = records.foldLeft(Array.empty[Byte]):
      case (accumulated, (key, value)) => accumulated ++ paxRecord(key, value)
    output.write(tarHeader("PaxHeaders.0/entry", payload.length, entryType))
    output.write(payload)
    output.write(Array.fill[Byte]((512 - (payload.length % 512)) % 512)(0))

  /**
   * One "<length> <key>=<value>\n" record. The length counts its own digits, so it is solved for
   * rather than computed once.
   */
  protected def paxRecord(key: String, value: String): Array[Byte] =
    val body   = s" $key=$value\n".getBytes(StandardCharsets.UTF_8)
    var length = body.length + 1
    while length.toString.length + body.length != length do
      length = length.toString.length + body.length
    length.toString.getBytes(StandardCharsets.UTF_8) ++ body

  /** One GNU long-name pseudo-entry: typeflag 'L' with the NUL-terminated real path as payload. */
  protected def writeLongNameEntry(output: OutputStream, name: String): Unit =
    val bytes = name.getBytes(StandardCharsets.UTF_8) :+ 0.toByte
    output.write(tarHeader("././@LongLink", bytes.length, 'L'))
    output.write(bytes)
    output.write(Array.fill[Byte]((512 - (bytes.length % 512)) % 512)(0))

  protected def gzipped(bytes: Array[Byte]): Array[Byte] =
    val output = ByteArrayOutputStream()
    val gzip   = GZIPOutputStream(output)
    gzip.write(bytes)
    gzip.close()
    output.toByteArray

  /**
   * One ustar file member: the header (whose name field keeps only the first 100 bytes, as the
   * format forces) followed by the payload padded out to the 512-byte record boundary.
   */
  protected def writeTarMember(
      output: OutputStream,
      name: String,
      content: String,
      mode: Int = 0
  ): Unit =
    val bytes = content.getBytes(StandardCharsets.UTF_8)
    output.write(tarHeader(name.take(100), bytes.length, '0', mode))
    output.write(bytes)
    output.write(Array.fill[Byte]((512 - (bytes.length % 512)) % 512)(0))

  /**
   * An uncompressed tar of (name, content, mode) file members, for callers to wrap in [[gzipped]]
   * or [[xzCompressed]]. A name longer than the 100-byte header field gets a GNU long-name
   * pseudo-entry first, as GNU tar writes it.
   */
  protected def tarBytesWithModes(entries: Vector[(String, String, Int)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    entries.foreach:
      case (name, content, mode) =>
        if name.length > 100 then writeLongNameEntry(output, name)
        writeTarMember(output, name, content, mode)
    output.write(Array.fill[Byte](1024)(0))
    output.toByteArray

  /**
   * Gzip whatever `write` puts into the tar, closing the archive with the two zero blocks that end
   * it. The writer is handed the compressing stream itself rather than a buffer: the entry-budget
   * fixture pushes tens of megabytes through it, which must never be staged uncompressed.
   *
   * Only the well-formed scaffolding belongs here. A test whose subject is a malformed header or
   * record still writes those bytes by hand inside the callback.
   */
  protected def gzippedTar(write: OutputStream => Unit): Array[Byte] =
    val output = ByteArrayOutputStream()
    val gzip   = GZIPOutputStream(output)
    try
      write(gzip)
      gzip.write(Array.fill[Byte](1024)(0))
    finally gzip.close()
    output.toByteArray

  protected def xzCompressed(bytes: Array[Byte]): Array[Byte] =
    val output = ByteArrayOutputStream()
    val xz     = XZOutputStream(output, LZMA2Options())
    xz.write(bytes)
    xz.close()
    output.toByteArray

  protected def tarGzArchiveWithEntryTypes(entries: Vector[(String, String, Char)]): Array[Byte] =
    val output = ByteArrayOutputStream()
    val gzip   = GZIPOutputStream(output)
    entries.foreach:
      case (name, content, entryType) =>
        val bytes = content.getBytes(StandardCharsets.UTF_8)
        gzip.write(tarHeader(name, bytes.length, entryType))
        if entryType == '0' then
          gzip.write(bytes)
          val padding = (512 - (bytes.length % 512)) % 512
          gzip.write(Array.fill[Byte](padding)(0))
    gzip.write(Array.fill[Byte](1024)(0))
    gzip.close()
    output.toByteArray

  /** A ustar header. A zero `mode` leaves the mode field all NUL, which reads as mode 0. */
  protected def tarHeader(name: String, size: Long, entryType: Char, mode: Int = 0): Array[Byte] =
    val header = Array.fill[Byte](512)(0)
    writeTarField(header, 0, 100, name)
    if mode != 0 then writeTarField(header, 100, 8, f"$mode%07o")
    writeTarField(header, 124, 12, f"$size%011o")
    header(156) = entryType.toByte
    header

  protected def writeTarField(header: Array[Byte], offset: Int, length: Int, value: String): Unit =
    val bytes = value.getBytes(StandardCharsets.UTF_8)
    Array.copy(bytes, 0, header, offset, math.min(bytes.length, length))
