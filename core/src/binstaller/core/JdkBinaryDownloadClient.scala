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
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    BinaryDownloadLimits.invalidLimitsMessage(limits) match
      case Some(message) => Left(BinaryDownloadError(url, message, None))
      case None if TimeoutDuration.isNonPositive(limits.bodyTimeout) =>
        Left(BinaryDownloadError(
          url,
          BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout),
          None
        ))
      case None => RuntimeHttpClient.withSuccessfulStream(
          clientProvider,
          url,
          hostGuard,
          (message, provenance) => BinaryDownloadError(url, message, provenance)
        )(result => readBodyToFile(result.provenance, result.response, progressObserver))

  private def downloadError(provenance: UrlProvenance)(message: String): BinaryDownloadError =
    BinaryDownloadError(provenance.initialUrl, message, Some(provenance))

  private def readBodyToFile(
      provenance: UrlProvenance,
      response: HttpResponse[InputStream],
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    val temporaryPath        = new AtomicReference[Option[Path]](None)
    var ownershipTransferred = false
    try
      val downloaded =
        streamBodyToTemporaryFile(provenance, response, progressObserver, temporaryPath)
      // Emit Finished only AFTER both outputStream.close() and response.body().close()
      // have completed cleanly, so a flush/truncation failure never marks the download as
      // completed before failing.
      val result = downloaded.flatMap: (artifact, totalBytes) =>
        BoundedBinaryBodyReader.notifyFinished(
          progressUrl = artifact.provenance.withoutRedirectQueries.finalUrl,
          downloadedBytes = artifact.sizeBytes,
          totalBytes = totalBytes,
          progressObserver = progressObserver,
          value = artifact,
          onFailure = error => downloadError(provenance)(Diagnostics.describe(error))
        )
      ownershipTransferred = result.isRight
      result
    finally
      // The deadline joins its reader before returning, so this also owns files from a
      // reader cancelled after its last write, or from a response/output close that failed.
      if !ownershipTransferred then temporaryPath.get().foreach(DownloadArtifactFiles.discard)

  private def streamBodyToTemporaryFile(
      provenance: UrlProvenance,
      response: HttpResponse[InputStream],
      progressObserver: BinaryDownloadProgressObserver,
      temporaryPath: AtomicReference[Option[Path]]
  ): Either[BinaryDownloadError, (BinaryDownloadArtifact, Option[Long])] =
    val fail = downloadError(provenance)
    RuntimeHttpBody.readBoundedWithDeadline(
      response,
      limits.maxBytes,
      limits.bodyTimeout,
      onOversized = length => fail(BinaryDownloadLimits.maxSizeMessage(length, limits.maxBytes)),
      onTimeout = fail(BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout)),
      onFailure = error => fail(Diagnostics.describe(error))
    ): (input, totalBytes) =>
      val tempPath = artifactFiles.create()
      temporaryPath.set(Some(tempPath))
      writeBodyToTemporaryFile(tempPath, provenance, input, totalBytes, progressObserver)
        .map(_ -> totalBytes)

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
    val outputStream = BufferedOutputStream(rawOutput, Sha256.bufferBytes)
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

  private final class ProgressCoalescer(
      url: String,
      totalBytes: Option[Long],
      progressObserver: BinaryDownloadProgressObserver,
      startNanos: Long
  ):
    private val enabled: Boolean  = progressObserver ne BinaryDownloadProgressObserver.none
    private var emittedAdvanced   = false
    private var lastProgressBytes = 0L
    private var lastProgressNanos = startNanos

    def emitStarted(): Unit =
      if enabled then progressObserver.onProgress(BinaryDownloadProgress.Started(url, totalBytes))

    def emitAdvancedIfDue(downloadedBytes: Long, nowNanos: Long): Unit =
      if enabled && isDue(downloadedBytes, nowNanos) then
        emittedAdvanced = true
        lastProgressBytes = downloadedBytes
        lastProgressNanos = nowNanos
        progressObserver.onProgress(
          BinaryDownloadProgress.Advanced(url, downloadedBytes, totalBytes)
        )

    private def isDue(downloadedBytes: Long, nowNanos: Long): Boolean = !emittedAdvanced ||
      (downloadedBytes - lastProgressBytes >= progressCoalesceMinBytes) ||
      (nowNanos - lastProgressNanos >= progressCoalesceMinNanos)

  private[core] def notifyFinished[A](
      progressUrl: String,
      downloadedBytes: Long,
      totalBytes: Option[Long],
      progressObserver: BinaryDownloadProgressObserver,
      value: A,
      onFailure: Throwable => BinaryDownloadError
  ): Either[BinaryDownloadError, A] =
    if progressObserver eq BinaryDownloadProgressObserver.none then Right(value)
    else
      Try(
        progressObserver.onProgress(
          BinaryDownloadProgress.Finished(progressUrl, downloadedBytes, totalBytes)
        )
      ) match
        case Success(())    => Right(value)
        case Failure(error) => Left(onFailure(error))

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
      case result @ (_, total) => notifyFinished(
          progressUrl = url,
          downloadedBytes = total,
          totalBytes = totalBytes,
          progressObserver = progressObserver,
          value = result,
          onFailure = error => BinaryDownloadError(url, Diagnostics.describe(error))
        )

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
    val startNanos   = nowNanos()
    val timeoutNanos = TimeoutDuration.clampPositiveNanos(limits.bodyTimeout)
    val digest       = Sha256.newMessageDigest()
    val buffer       = Sha256.newBuffer()
    val progress     = ProgressCoalescer(url, totalBytes, progressObserver, startNanos)
    var total        = 0L
    var failure      = Option.empty[BinaryDownloadError]
    progress.emitStarted()
    if Thread.currentThread().isInterrupted then
      throw new InterruptedException("binary download interrupted")
    var count = input.read(buffer)
    while count != -1 && failure.isEmpty do
      if Thread.currentThread().isInterrupted then
        throw new InterruptedException("binary download interrupted")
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
          progress.emitAdvancedIfDue(total, now)
          count = input.read(buffer)
    failure match
      case Some(error)                                                  => Left(error)
      case None if isPastDeadline(nowNanos(), startNanos, timeoutNanos) =>
        Left(BinaryDownloadError(url, BinaryDownloadLimits.timeoutMessage(limits.bodyTimeout)))
      case None => Right(Sha256Digest.trusted(Sha256.hex(digest.digest())) -> total)

  // Elapsed subtraction is wrap-safe across System.nanoTime() rollover and cannot overflow when
  // timeoutNanos is Long.MaxValue.
  private def isPastDeadline(now: Long, start: Long, timeoutNanos: Long): Boolean = now - start >
    timeoutNanos
