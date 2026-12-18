package binstaller.core

import binstaller.config.ArchiveType
import binstaller.config.Diagnostics
import org.tukaani.xz.XZInputStream

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import scala.util.Try
import scala.util.Using

private[core] object ArchiveExtractor:
  private type CreationMode = FileAttribute[java.util.Set[PosixFilePermission]]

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

  // Every target is created with a constant mode chosen by one archive bit: whether the member is
  // executable. An executable member asks for every permission so the umask alone decides, exactly
  // as mkdir does for a directory (0755 under umask 022); any other member asks for what any new
  // file gets (0644 under the same umask). Nothing else from the archive's mode reaches disk: no
  // setuid, setgid or sticky bit, and no write bit.
  private val executableCreationMode: CreationMode =
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx"))

  private val plainCreationMode: CreationMode =
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-rw-rw-"))

  private val createOptions: java.util.Set[OpenOption] = java.util.Set.of(
    StandardOpenOption.CREATE,
    StandardOpenOption.WRITE,
    LinkOption.NOFOLLOW_LINKS
  )

  /**
   * Extract the manifest's selected members from an archive file into a staging directory.
   *
   * Always streamed from the file: the archive is never held in the JVM heap, so a multi-hundred
   * megabyte release artifact costs a buffer rather than its own size. A zip first gets one bounded
   * pass over its central directory (at most 64 MiB and `maxEntries` records), the only place its
   * members' Unix modes are recorded.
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
            val executables = ZipCentralDirectory.executableMembers(artifact, run)
            val zip         = use(ZipInputStream(buffered))
            streamZipEntries(run, zip, executables)
          case ArchiveType.TarGz =>
            val gzip = use(GZIPInputStream(buffered, decompressionBufferBytes))
            streamTarEntries(run, gzip)
          case ArchiveType.TarXz =>
            val xz = use(XZInputStream(buffered, xzDecoderMemoryLimitKiB))
            streamTarEntries(run, xz)
      .map(_ => run.finish())
    extracted.toEither.left.map(Diagnostics.describe)

  private def streamZipEntries(
      run: ExtractionRun,
      zip: ZipInputStream,
      executables: Set[String]
  ): Unit =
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
      if entry.isDirectory then drainToEof(zip, run)
      else
        if name == "." then
          throw IllegalArgumentException("archive file member must not name root directory '.'")
        run.targetsFor(name) match
          case primary +: extras =>
            val mode = creationMode(executables.contains(name))
            writingTo(primary, mode, run): output =>
              copyToEof(zip, output, run)
            duplicateTo(primary, extras, mode, run)
          case _ => drainToEof(zip, run)
      zip.closeEntry()
      entry = zip.getNextEntry

  private def streamTarEntries(run: ExtractionRun, input: InputStream): Unit =
    TarStreamReader.readEntries(input, run.budget, () => run.beginEntry()): (entry, content) =>
      run.register(entry.name)
      entry.kind match
        case ArchiveEntryKind.Directory =>
          // Directory members carry no payload, but skip through the budget defensively so a
          // bogus size cannot inflate unbounded.
          drainBounded(content, entry.size, run)
        case ArchiveEntryKind.File => run.targetsFor(entry.name) match
            case primary +: extras =>
              val mode = creationMode(entry.executable)
              // Charged before a single byte is written, so an oversized member is rejected rather
              // than partially extracted.
              run.budget.extract(entry.size)
              writingTo(primary, mode, run): output =>
                copyPreChargedBounded(content, output, entry.size, run)
              duplicateTo(primary, extras, mode, run)
            case _ => drainBounded(content, entry.size, run)

  private def creationMode(executable: Boolean): CreationMode =
    if executable then executableCreationMode else plainCreationMode

  // Create the target with `mode`, then open it for a full overwrite. TRUNCATE_EXISTING matters:
  // re-extracting over an older, longer file must not leave that file's tail behind, which would
  // silently produce a corrupt binary rather than a failure. Extraction never creates links, so a
  // link at a target's own name was planted, and both opens refuse to write through it.
  private def writingTo(target: Path, mode: CreationMode, run: ExtractionRun)(
      body: OutputStream => Unit
  ): Unit =
    run.ensureParent(target)
    create(target, mode)
    Using.resource(Files.newOutputStream(
      target,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE,
      LinkOption.NOFOLLOW_LINKS
    ))(body)

  // Files.newOutputStream cannot pass a creation mode. Files.newByteChannel can, but its channel is
  // interruptible, so it only creates the file and is closed with no I/O on it: the copy goes
  // through the uninterruptible newOutputStream, so a cancel stays an InterruptedException. Staging
  // is fresh and ExtractionRun.recordTarget claims each target once, so this always creates the
  // file; one that already existed would keep its mode.
  private def create(target: Path, mode: CreationMode): Unit =
    Files.newByteChannel(target, createOptions, mode).close()

  private def tickChunk(chunks: Int, run: ExtractionRun): Int =
    val next = chunks + 1
    if next == deadlineCheckIntervalChunks then
      run.checkDeadline()
      0
    else next

  private def drainToEof(input: InputStream, run: ExtractionRun): Unit =
    val buffer = run.copyBuffer
    var chunks = 0
    var count  = input.read(buffer)
    while count != -1 do
      run.budget.inflate(count.toLong)
      chunks = tickChunk(chunks, run)
      count = input.read(buffer)

  // Accumulates reads into the run-owned 64 KiB `copyBuffer` before flushing to `output`,
  // eliminating unbuffered small writes from ZipInputStream's 512-byte inflater buffer without
  // allocating per-file BufferedOutputStreams.
  private def copyToEof(input: InputStream, output: OutputStream, run: ExtractionRun): Unit =
    val buffer = run.copyBuffer
    var chunks = 0
    var offset = 0
    var count  = input.read(buffer, 0, buffer.length)
    while count != -1 do
      run.budget.extract(count.toLong)
      offset += count
      if offset == buffer.length then
        output.write(buffer, 0, offset)
        offset = 0
      chunks = tickChunk(chunks, run)
      count = input.read(buffer, offset, buffer.length - offset)
    if offset > 0 then output.write(buffer, 0, offset)

  private def drainBounded(input: InputStream, bytes: Long, run: ExtractionRun): Unit =
    run.budget.inflate(bytes)
    val buffer    = run.copyBuffer
    var remaining = bytes
    var chunks    = 0
    while remaining > 0L do
      val count = input.read(buffer, 0, math.min(buffer.length.toLong, remaining).toInt)
      if count == -1 then
        throw IllegalArgumentException(TarStreamReader.unexpectedEndOfTarEntry)
      remaining -= count
      chunks = tickChunk(chunks, run)

  // Coalesces partial LZMA2/gzip reads into 64 KiB writes to `output` for a known-length tar
  // member whose byte budget has already been charged before opening the target file.
  private def copyPreChargedBounded(
      input: InputStream,
      output: OutputStream,
      bytes: Long,
      run: ExtractionRun
  ): Unit =
    val buffer    = run.copyBuffer
    var remaining = bytes
    var offset    = 0
    var chunks    = 0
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
      chunks = tickChunk(chunks, run)
    if offset > 0 then output.write(buffer, 0, offset)

  // A disk-to-disk duplicate does not inflate the archive again, but it is additional extracted
  // output and must consume the on-disk byte budget. Each duplicate is created with the primary's
  // mode, so a member is executable at all of its targets or at none, by construction rather than
  // by a platform copy's unspecified attribute handling. Files.copy(Path, OutputStream) reads
  // through the uninterruptible newInputStream, so the kernel copy and cancel semantics are kept.
  private def duplicateTo(
      source: Path,
      extras: Vector[Path],
      mode: CreationMode,
      run: ExtractionRun
  ): Unit = if extras.nonEmpty then
    val bytes = Files.size(source)
    extras.foreach: target =>
      run.checkDeadline()
      run.budget.writeCopy(bytes)
      if Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) then
        throw IllegalArgumentException(s"archive target path is an existing directory: $target")
      writingTo(target, mode, run): output =>
        val _ = Files.copy(source, output)
