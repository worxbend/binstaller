package binstaller.core

import binstaller.config.ArchiveType
import binstaller.config.Diagnostics
import org.tukaani.xz.XZInputStream

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import scala.util.Try
import scala.util.Using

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
    val extracted = Try(ExtractionRun(plan, stagingDir, limits)).flatMap: run =>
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
      .map(_ => run.finish())
    extracted.toEither.left.map(Diagnostics.describe)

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
        if name == "." then
          throw IllegalArgumentException("archive file member must not name root directory '.'")
        run.targetsFor(name) match
          case primary +: extras =>
            writingTo(primary, run): output =>
              streamToEof(zip, sink = Some(output), run)
            duplicateTo(primary, extras, run)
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
              writingTo(primary, run): output =>
                streamBounded(content, sink = Some(output), entry.size, run, preCharged = true)
              duplicateTo(primary, extras, run)
            case _ => streamBounded(content, sink = None, entry.size, run)

  // Create the target's parent directories and open it for a full overwrite. TRUNCATE_EXISTING
  // matters: re-extracting over an older, longer file must not leave that file's tail behind, which
  // would silently produce a corrupt binary rather than a failure.
  private def writingTo(target: Path, run: ExtractionRun)(body: OutputStream => Unit): Unit =
    run.ensureParent(target)
    Using.resource(Files.newOutputStream(
      target,
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE
    ))(body)

  // Shared streaming loop for unknown-length streams (zip members): accumulates reads into the
  // run-owned 64 KiB `copyBuffer` before flushing to `sink` (eliminating unbuffered small writes
  // from ZipInputStream's 512-byte inflater buffer without allocating per-file BufferedOutputStreams)
  // or drains to /dev/null (charging inflated only).
  private def streamToEof(
      input: InputStream,
      sink: Option[OutputStream],
      run: ExtractionRun
  ): Unit =
    val buffer = run.copyBuffer
    val output = sink.orNull
    var chunks = 0
    if output == null then
      var count = input.read(buffer)
      while count != -1 do
        run.budget.inflate(count.toLong)
        chunks += 1
        if chunks == deadlineCheckIntervalChunks then
          run.checkDeadline()
          chunks = 0
        count = input.read(buffer)
    else
      var offset = 0
      var count  = input.read(buffer, 0, buffer.length)
      while count != -1 do
        run.budget.extract(count.toLong)
        offset += count
        if offset == buffer.length then
          output.write(buffer, 0, offset)
          offset = 0
        chunks += 1
        if chunks == deadlineCheckIntervalChunks then
          run.checkDeadline()
          chunks = 0
        count = input.read(buffer, offset, buffer.length - offset)
      if offset > 0 then output.write(buffer, 0, offset)

  // Shared streaming loop for known-length streams (tar members): accumulates into `run.copyBuffer`
  // when writing to `sink` (coalescing partial LZMA2/gzip reads into 64 KiB writes) or drains
  // without copying, failing loudly on premature EOF and sampling the time budget periodically.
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
      val output    = sink.orNull
      var remaining = bytes
      var chunks    = 0
      if output == null then
        while remaining > 0L do
          val count = input.read(buffer, 0, math.min(buffer.length.toLong, remaining).toInt)
          if count == -1 then
            throw IllegalArgumentException(TarStreamReader.unexpectedEndOfTarEntry)
          remaining -= count
          chunks += 1
          if chunks == deadlineCheckIntervalChunks then
            run.checkDeadline()
            chunks = 0
      else
        var offset = 0
        while remaining > 0L do
          val toRead = math.min((buffer.length - offset).toLong, remaining).toInt
          val count  = input.read(buffer, offset, toRead)
          if count == -1 then
            throw IllegalArgumentException(TarStreamReader.unexpectedEndOfTarEntry)
          offset += count
          remaining -= count
          if offset == buffer.length then
            output.write(buffer, 0, offset)
            offset = 0
          chunks += 1
          if chunks == deadlineCheckIntervalChunks then
            run.checkDeadline()
            chunks = 0
        if offset > 0 then output.write(buffer, 0, offset)

  // A disk-to-disk duplicate does not inflate the archive again, but it is additional extracted
  // output and must consume the on-disk byte budget.
  private def duplicateTo(
      source: Path,
      extras: Vector[Path],
      run: ExtractionRun
  ): Unit = if extras.nonEmpty then
    val bytes = Files.size(source)
    extras.foreach: target =>
      run.checkDeadline()
      run.budget.writeCopy(bytes)
      run.ensureParent(target)
      val _ = Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
