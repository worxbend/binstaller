package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.http.HttpClient
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

/** Expected failure from a binary download. */
final case class BinaryDownloadError(
    url: String,
    message: String,
    provenance: Option[UrlProvenance] = None
)

/** Downloaded artifact bytes paired with effective URL metadata. Test-facing helper. */
private[core] final case class BinaryDownloadResult(bytes: Array[Byte], provenance: UrlProvenance)

/**
 * File-backed downloaded artifact used by the installation pipeline.
 *
 * Implements [[AutoCloseable]] so external callers can manage the owned temporary file with
 * `scala.util.Using.resource`.
 */
final case class BinaryDownloadArtifact(
    path: Path,
    provenance: UrlProvenance,
    sha256: Sha256Digest,
    sizeBytes: Long
) extends AutoCloseable:

  /**
   * Idempotently deregister JVM exit-deletion cleanup and perform best-effort deletion of `path`.
   */
  def discard(): Unit =
    DownloadArtifactFiles.deregisterExitDeletion(path)
    val _ = Try(Files.deleteIfExists(path))

  /** Alias for [[discard]] supporting `scala.util.Using.resource` management. */
  override def close(): Unit = discard()

/** Download progress events emitted by binary download clients. */
enum BinaryDownloadProgress:
  case Started(url: String, totalBytes: Option[Long])
  case Advanced(url: String, downloadedBytes: Long, totalBytes: Option[Long])
  case Finished(url: String, downloadedBytes: Long, totalBytes: Option[Long])

/** Observer for raw download progress events. */
trait BinaryDownloadProgressObserver:
  /** Receive one download progress event. */
  def onProgress(progress: BinaryDownloadProgress): Unit

/** Download progress observer constructors. */
object BinaryDownloadProgressObserver:
  /** Observer that ignores all progress events. */
  val none: BinaryDownloadProgressObserver = _ => ()

/**
 * Boundary for fetching a binary artifact.
 *
 * One abstract member on purpose. This used to offer five overlapping entry points — two `download`
 * and two `downloadWithProvenance` overloads plus the artifact method — chained together by
 * defaults, and one of those defaults was `progressObserver match { case _ => download(url) }`,
 * which silently threw the observer away with no warning from the compiler. An implementation could
 * satisfy the trait and never report progress, and the only way to find out was to watch a download
 * appear to hang.
 *
 * Core only ever needs the artifact, streamed to a file it owns, so that is the whole interface.
 */
trait BinaryDownloadClient:

  /** Stream an artifact to an owned temporary file. Callers must discard it after staging. */
  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver = BinaryDownloadProgressObserver.none
  ): Either[BinaryDownloadError, BinaryDownloadArtifact]

/** Binary download client constructors. */
object BinaryDownloadClient:

  /**
   * JDK HTTP implementation with HTTPS, redirects, timeout, size, and body-time limits.
   *
   * Prefer [[useJdk]] or [[BinaryInstaller.useDefault]] when deterministic `HttpClient` cleanup
   * matters.
   */
  def jdk: BinaryDownloadClient = jdk(BinaryDownloadLimits.default)

  /**
   * JDK HTTP implementation configured with explicit body size and timeout limits.
   *
   * Defers allocating the underlying `HttpClient` until the first request.
   */
  def jdk(limits: BinaryDownloadLimits): BinaryDownloadClient = new BinaryDownloadClient:
    private lazy val delegate: BinaryDownloadClient =
      JdkBinaryDownloadClient(RuntimeHttpClient.create(), limits)

    def downloadArtifactWithProvenance(
        url: String,
        progressObserver: BinaryDownloadProgressObserver
    ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
      delegate.downloadArtifactWithProvenance(url, progressObserver)

  /** Use a JDK binary download client backed by an owned `HttpClient` closed after `use`. */
  def useJdk[A](use: BinaryDownloadClient => A): A = useJdk(BinaryDownloadLimits.default)(use)

  /** Use a JDK binary download client with explicit limits and deterministic `HttpClient` close. */
  def useJdk[A](limits: BinaryDownloadLimits)(use: BinaryDownloadClient => A): A =
    Using.resource(LazyManagedHttpClient()): managedClient =>
      use(JdkBinaryDownloadClient.lazyClient(() => managedClient.acquire(), limits = limits))

/** Runtime limits applied while reading downloaded artifact bodies. */
final case class BinaryDownloadLimits(maxBytes: Long, bodyTimeout: Duration)

/** Default binary-download limit values and smart constructor. */
object BinaryDownloadLimits:

  /** Conservative default sized for developer tools while bounding memory and stalled bodies. */
  val default: BinaryDownloadLimits = BinaryDownloadLimits(
    maxBytes = 512L * 1024L * 1024L,
    bodyTimeout = Duration.ofMinutes(30)
  )

  /**
   * Validate and construct binary download limits.
   *
   * Requires `maxBytes >= 1` and a non-null, positive, non-overflowing `bodyTimeout`.
   */
  def validated(maxBytes: Long, bodyTimeout: Duration): Either[String, BinaryDownloadLimits] =
    if maxBytes < 1L then Left(s"download maxBytes must be at least 1, got $maxBytes")
    else if bodyTimeout == null then Left("download bodyTimeout must not be null")
    else if bodyTimeout.isZero || bodyTimeout.isNegative then
      Left(s"download bodyTimeout must be positive, got $bodyTimeout")
    else if Try(bodyTimeout.toNanos).isFailure then
      Left(s"download bodyTimeout exceeds maximum supported duration: $bodyTimeout")
    else Right(BinaryDownloadLimits(maxBytes, bodyTimeout))

  // One wording for an oversized body, so lock inspection and the installer cannot drift apart.
  private[core] def maxSizeMessage(actualBytes: Long, maxBytes: Long): String =
    s"download size $actualBytes exceeds max allowed $maxBytes bytes"

  private[core] def timeoutMessage(timeout: Duration): String =
    s"download body timed out after ${RuntimeHttpBody.formatTimeout(timeout)}"

  private[core] def invalidLimitsMessage(limits: BinaryDownloadLimits): Option[String] =
    if limits == null then Some("download limits must not be null")
    else if limits.maxBytes < 1L then
      Some(s"download maxBytes must be at least 1, got ${limits.maxBytes}")
    else if limits.bodyTimeout == null then Some("download bodyTimeout must not be null")
    else None

private[core] final class JdkBinaryDownloadClient private (
    clientProvider: () => HttpClient,
    limits: BinaryDownloadLimits,
    hostGuard: String => Either[String, Unit],
    val artifactFiles: DownloadArtifactFiles
) extends BinaryDownloadClient:

  /** Read a downloaded artifact fully into memory. Test-facing: the install pipeline streams. */
  def downloadWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver = BinaryDownloadProgressObserver.none
  ): Either[BinaryDownloadError, BinaryDownloadResult] = downloadArtifactWithProvenance(
    url,
    progressObserver
  ).flatMap: artifact =>
    try Right(BinaryDownloadResult(Files.readAllBytes(artifact.path), artifact.provenance))
    catch
      case error: Exception =>
        Left(BinaryDownloadError(url, Diagnostics.describe(error), Some(artifact.provenance)))
    finally artifact.discard()

  override def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] = RuntimeHttpClient.withSuccessfulStream(
    clientProvider,
    url,
    hostGuard,
    (message, provenance) => BinaryDownloadError(url, message, provenance)
  )(result => readBodyToFile(result.provenance, result.response, progressObserver))

  private def readBodyToFile(
      provenance: UrlProvenance,
      response: HttpResponse[InputStream],
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    BinaryDownloadLimits.invalidLimitsMessage(limits) match
      case Some(message) =>
        RuntimeHttpBody.closeAfterFailure(response.body())
        Left(BinaryDownloadError(provenance.initialUrl, message, Some(provenance)))
      case None =>
        val temporaryPath        = new AtomicReference[Option[Path]](None)
        var ownershipTransferred = false
        try
          val downloaded = RuntimeHttpBody.readBoundedWithDeadline(
            response,
            limits.maxBytes,
            limits.bodyTimeout,
            onOversized = length =>
              BinaryDownloadError(
                provenance.initialUrl,
                BinaryDownloadLimits.maxSizeMessage(length, limits.maxBytes),
                Some(provenance)
              ),
            onTimeout = BinaryDownloadError(
              provenance.initialUrl,
              BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout),
              Some(provenance)
            ),
            onFailure = error =>
              BinaryDownloadError(
                provenance.initialUrl,
                Diagnostics.describe(error),
                Some(provenance)
              )
          ): (input, totalBytes) =>
            val tempPath = artifactFiles.create()
            temporaryPath.set(Some(tempPath))
            writeBodyToTemporaryFile(
              tempPath,
              provenance,
              input,
              totalBytes,
              progressObserver
            ).map(_ -> totalBytes)
          // Emit Finished only AFTER both outputStream.close() and response.body().close()
          // have completed cleanly, so a flush/truncation failure never marks the download as
          // completed before failing.
          val result = downloaded.flatMap: (artifact, totalBytes) =>
            notifyDownloadFinished(artifact, totalBytes, provenance, progressObserver)
          ownershipTransferred = result.isRight
          result
        finally
          // The deadline joins its reader before returning, so this also owns files from a
          // reader cancelled after its last write, or from a response/output close that failed.
          if !ownershipTransferred then cleanupTemporaryArtifact(temporaryPath.get())

  private def notifyDownloadFinished(
      artifact: BinaryDownloadArtifact,
      totalBytes: Option[Long],
      provenance: UrlProvenance,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    if progressObserver eq BinaryDownloadProgressObserver.none then Right(artifact)
    else
      Try(
        progressObserver.onProgress(
          BinaryDownloadProgress.Finished(
            artifact.provenance.withoutRedirectQueries.finalUrl,
            artifact.sizeBytes,
            totalBytes
          )
        )
      ) match
        case Success(())    => Right(artifact)
        case Failure(error) => Left(BinaryDownloadError(
            provenance.initialUrl,
            Diagnostics.describe(error),
            Some(provenance)
          ))

  private def cleanupTemporaryArtifact(temporaryPath: Option[Path]): Unit =
    temporaryPath.foreach: path =>
      DownloadArtifactFiles.deregisterExitDeletion(path)
      val _ = Try(Files.deleteIfExists(path))

  private def writeBodyToTemporaryFile(
      tempPath: Path,
      provenance: UrlProvenance,
      input: InputStream,
      totalBytes: Option[Long],
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    val rawOutput = Files.newOutputStream(
      tempPath,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE
    )
    val outputStream = BufferedOutputStream(rawOutput, 64 * 1024)
    var outcome: Option[Either[BinaryDownloadError, BinaryDownloadArtifact]] = None
    try
      val result = BoundedBinaryBodyReader.writeUnfinished(
        provenance.withoutRedirectQueries.finalUrl,
        input,
        outputStream,
        totalBytes,
        limits,
        progressObserver
      ).map((digest, size) => BinaryDownloadArtifact(tempPath, provenance, digest, size))
        .left.map(_.copy(url = provenance.initialUrl, provenance = Some(provenance)))
      outcome = Some(result)
      result
    finally
      outcome match
        case Some(Right(_)) => outputStream.close()
        case _              => val _ = Try(outputStream.close())

private[core] object JdkBinaryDownloadClient:

  def apply(
      client: HttpClient,
      limits: BinaryDownloadLimits = BinaryDownloadLimits.default,
      hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
      artifactFiles: DownloadArtifactFiles = DownloadArtifactFiles.systemTemp
  ): JdkBinaryDownloadClient =
    new JdkBinaryDownloadClient(() => client, limits, hostGuard, artifactFiles)

  def lazyClient(
      clientProvider: () => HttpClient,
      limits: BinaryDownloadLimits = BinaryDownloadLimits.default,
      hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
      artifactFiles: DownloadArtifactFiles = DownloadArtifactFiles.systemTemp
  ): JdkBinaryDownloadClient =
    new JdkBinaryDownloadClient(clientProvider, limits, hostGuard, artifactFiles)

private[core] object BoundedBinaryBodyReader:

  private[core] val progressCoalesceMinBytes: Long = 256L * 1024L
  private[core] val progressCoalesceMinNanos: Long = Duration.ofMillis(50).toNanos

  /** Stream, hash, and emit `Finished` progress once the full body has been written. */
  def write(
      url: String,
      input: InputStream,
      output: OutputStream,
      totalBytes: Option[Long],
      limits: BinaryDownloadLimits,
      progressObserver: BinaryDownloadProgressObserver,
      nowNanos: () => Long = () => System.nanoTime()
  ): Either[BinaryDownloadError, (Sha256Digest, Long)] =
    writeUnfinished(url, input, output, totalBytes, limits, progressObserver, nowNanos).flatMap:
      case result @ (_, total) =>
        if progressObserver eq BinaryDownloadProgressObserver.none then Right(result)
        else
          Try(
            progressObserver.onProgress(BinaryDownloadProgress.Finished(url, total, totalBytes))
          ) match
            case Success(())    => Right(result)
            case Failure(error) => Left(BinaryDownloadError(url, Diagnostics.describe(error)))

  /**
   * Stream and hash the body while emitting `Started`/`Advanced` progress, leaving `Finished` to
   * callers that close and flush the underlying streams first.
   */
  def writeUnfinished(
      url: String,
      input: InputStream,
      output: OutputStream,
      totalBytes: Option[Long],
      limits: BinaryDownloadLimits,
      progressObserver: BinaryDownloadProgressObserver,
      nowNanos: () => Long = () => System.nanoTime()
  ): Either[BinaryDownloadError, (Sha256Digest, Long)] =
    validateWritePreconditions(url, totalBytes, limits).flatMap: _ =>
      Try(streamAndDigest(url, input, output, totalBytes, limits, progressObserver, nowNanos)) match
        case Success(result) => result
        case Failure(error)  => Left(BinaryDownloadError(url, Diagnostics.describe(error)))

  private def validateWritePreconditions(
      url: String,
      totalBytes: Option[Long],
      limits: BinaryDownloadLimits
  ): Either[BinaryDownloadError, Unit] = BinaryDownloadLimits.invalidLimitsMessage(limits) match
    case Some(message) => Left(BinaryDownloadError(url, message))
    case None if limits.bodyTimeout.isZero || limits.bodyTimeout.isNegative =>
      Left(BinaryDownloadError(url, BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout)))
    case None => totalBytes match
        case Some(length) if length > limits.maxBytes =>
          Left(BinaryDownloadError(
            url,
            BinaryDownloadLimits.maxSizeMessage(length, limits.maxBytes)
          ))
        case _ => Right(())

  private def streamAndDigest(
      url: String,
      input: InputStream,
      output: OutputStream,
      totalBytes: Option[Long],
      limits: BinaryDownloadLimits,
      progressObserver: BinaryDownloadProgressObserver,
      nowNanos: () => Long
  ): Either[BinaryDownloadError, (Sha256Digest, Long)] =
    val startNanos        = nowNanos()
    val timeoutNanos      = RuntimeHttpBody.clampPositiveNanos(limits.bodyTimeout)
    val digest            = Sha256.newMessageDigest()
    val buffer            = Sha256.newBuffer()
    val reportProgress    = progressObserver ne BinaryDownloadProgressObserver.none
    var total             = 0L
    var emittedAdvanced   = false
    var lastProgressBytes = 0L
    var lastProgressNanos = startNanos
    var failure           = Option.empty[BinaryDownloadError]
    if reportProgress then
      progressObserver.onProgress(BinaryDownloadProgress.Started(url, totalBytes))
    var count = input.read(buffer)
    while count != -1 && failure.isEmpty do
      val now = nowNanos()
      if isPastDeadline(now, startNanos, timeoutNanos) then
        failure =
          Some(BinaryDownloadError(url, BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout)))
      else
        total += count
        if total > limits.maxBytes then
          failure = Some(BinaryDownloadError(
            url,
            BinaryDownloadLimits.maxSizeMessage(total, limits.maxBytes)
          ))
        else
          output.write(buffer, 0, count)
          digest.update(buffer, 0, count)
          if reportProgress && shouldEmitProgress(
              emittedAdvanced,
              total,
              lastProgressBytes,
              now,
              lastProgressNanos
            )
          then
            emittedAdvanced = true
            lastProgressBytes = total
            lastProgressNanos = now
            progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, total, totalBytes))
          count = input.read(buffer)
    failure match
      case Some(error)                                                  => Left(error)
      case None if isPastDeadline(nowNanos(), startNanos, timeoutNanos) =>
        Left(BinaryDownloadError(url, BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout)))
      case None => Right(Sha256Digest.trusted(Sha256.hex(digest.digest())) -> total)

  private def shouldEmitProgress(
      emittedAdvanced: Boolean,
      totalBytes: Long,
      lastProgressBytes: Long,
      nowNanos: Long,
      lastProgressNanos: Long
  ): Boolean = !emittedAdvanced ||
    (totalBytes - lastProgressBytes >= progressCoalesceMinBytes) ||
    (nowNanos - lastProgressNanos >= progressCoalesceMinNanos)

  // Elapsed subtraction is wrap-safe across System.nanoTime() rollover and cannot overflow when
  // timeoutNanos is Long.MaxValue.
  private def isPastDeadline(now: Long, start: Long, timeoutNanos: Long): Boolean = now - start >
    timeoutNanos
