package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import scala.util.Failure
import scala.util.Success
import scala.util.Try

private[core] object BoundedBinaryBodyReader:

  private[core] val progressCoalesceMinBytes: Long      = 256L * 1024L
  private[core] val progressCoalesceMinNanos: Long      = Duration.ofMillis(50).toNanos
  private[core] val nullProgressObserverMessage: String = "progressObserver must not be null"

  private[core] final case class StreamSpec(
      url: String,
      totalBytes: Option[Long],
      limits: BinaryDownloadLimits,
      progressObserver: BinaryDownloadProgressObserver,
      nowNanos: () => Long = () => System.nanoTime()
  )

  private final case class StreamDeadline(startNanos: Long, timeoutNanos: Long):
    // Elapsed subtraction is wrap-safe across System.nanoTime() rollover and cannot overflow when
    // timeoutNanos is Long.MaxValue.
    def isExceededAt(now: Long): Boolean = now - startNanos > timeoutNanos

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

  private[core] def notifyFinished(
      progressUrl: String,
      downloadedBytes: Long,
      totalBytes: Option[Long],
      progressObserver: BinaryDownloadProgressObserver,
      onFailure: Throwable => BinaryDownloadError
  ): Either[BinaryDownloadError, Unit] =
    if progressObserver == null then
      Left(onFailure(new NullPointerException(nullProgressObserverMessage)))
    else if progressObserver eq BinaryDownloadProgressObserver.none then Right(())
    else
      Try(
        progressObserver.onProgress(
          BinaryDownloadProgress.Finished(progressUrl, downloadedBytes, totalBytes)
        )
      ) match
        case Success(())    => Right(())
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
    val spec = StreamSpec(url, totalBytes, limits, progressObserver, nowNanos)
    writeUnfinished(input, output, spec).flatMap:
      case result @ (_, total) => notifyFinished(
          progressUrl = url,
          downloadedBytes = total,
          totalBytes = totalBytes,
          progressObserver = progressObserver,
          onFailure = error => BinaryDownloadError(url, Diagnostics.describe(error))
        ).map(_ => result)

  /**
   * Stream and hash the body while emitting `Started`/`Advanced` progress, leaving `Finished` to
   * callers that close and flush the underlying streams first.
   */
  def writeUnfinished(
      input: InputStream,
      output: OutputStream,
      spec: StreamSpec
  ): Either[BinaryDownloadError, (Sha256Digest, Long)] = validateWritePreconditions(spec).flatMap:
    _ =>
      Try(streamAndDigest(input, output, spec)) match
        case Success(result) => result
        case Failure(error)  => Left(BinaryDownloadError(spec.url, Diagnostics.describe(error)))

  private def validateWritePreconditions(spec: StreamSpec): Either[BinaryDownloadError, Unit] =
    if spec.progressObserver == null then
      Left(BinaryDownloadError(spec.url, nullProgressObserverMessage))
    else
      BinaryDownloadLimits.invalidLimitsMessage(spec.limits) match
        case Some(message) => Left(BinaryDownloadError(spec.url, message))
        case None          => spec.totalBytes match
            case Some(length) if length > spec.limits.maxBytes =>
              Left(BinaryDownloadError(
                spec.url,
                BinaryDownloadLimits.maxSizeMessage(length, spec.limits.maxBytes)
              ))
            case _ => Right(())

  private def streamAndDigest(
      input: InputStream,
      output: OutputStream,
      spec: StreamSpec
  ): Either[BinaryDownloadError, (Sha256Digest, Long)] =
    val startNanos = spec.nowNanos()
    val deadline   =
      StreamDeadline(startNanos, TimeoutDuration.clampPositiveNanos(spec.limits.bodyTimeout))
    val digest   = Sha256.newMessageDigest()
    val buffer   = Sha256.newBuffer()
    val progress = ProgressCoalescer(spec.url, spec.totalBytes, spec.progressObserver, startNanos)
    var total    = 0L
    var failure  = Option.empty[BinaryDownloadError]
    progress.emitStarted()
    checkInterrupted()
    var count = input.read(buffer)
    while count != -1 && failure.isEmpty do
      checkInterrupted()
      val now = spec.nowNanos()
      failure = checkChunkLimits(spec, deadline, now, total + count)
      if failure.isEmpty then
        total += count
        output.write(buffer, 0, count)
        digest.update(buffer, 0, count)
        progress.emitAdvancedIfDue(total, now)
        count = input.read(buffer)
    failure match
      case Some(error)                                    => Left(error)
      case None if deadline.isExceededAt(spec.nowNanos()) => Left(timeoutError(spec))
      case None => Right(Sha256Digest.trusted(Sha256.hex(digest.digest())) -> total)

  private def checkInterrupted(): Unit = if Thread.currentThread().isInterrupted then
    throw new InterruptedException("binary download interrupted")

  private def timeoutError(spec: StreamSpec): BinaryDownloadError =
    BinaryDownloadError(spec.url, BinaryDownloadLimits.timeoutMessage(spec.limits.bodyTimeout))

  private def checkChunkLimits(
      spec: StreamSpec,
      deadline: StreamDeadline,
      now: Long,
      nextTotal: Long
  ): Option[BinaryDownloadError] =
    if deadline.isExceededAt(now) then Some(timeoutError(spec))
    else if nextTotal > spec.limits.maxBytes then
      Some(BinaryDownloadError(
        spec.url,
        BinaryDownloadLimits.maxSizeMessage(nextTotal, spec.limits.maxBytes)
      ))
    else None
