package binstaller.core

import java.io.InputStream
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import ox.CancellableFork
import ox.OxUnsupervised
import ox.forkCancellable
import ox.unsupervised
import scala.jdk.OptionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

private[core] object RuntimeHttpBody:

  private enum ReaderOutcome[+E, +A]:
    case Completed(result: Either[E, A])
    case Failed(error: Throwable)
    case Aborted

  private enum DeadlineOutcome[+E, +A]:
    case ReaderDone(outcome: ReaderOutcome[E, A])
    case TimedOut

  def contentLength(response: HttpResponse[?]): Option[Long] = response
    .headers()
    .firstValue("Content-Length")
    .toScala
    .flatMap(_.trim.toLongOption)
    .filter(_ >= 0L)

  def closeAfterFailure(body: InputStream): Unit =
    val _ = Try(body.close())

  /**
   * Shared bounded-body HTTP lifecycle: rejects responses whose declared `Content-Length` exceeds
   * `maxBytes` (closing the body deterministically), otherwise reads under `readWithDeadline` and
   * converts any `NonFatal` read or close failure via `onFailure`.
   */
  def readBoundedWithDeadline[E, A](
      response: HttpResponse[InputStream],
      maxBytes: Long,
      bodyTimeout: Duration,
      onOversized: Long => E,
      onTimeout: => E,
      onFailure: Throwable => E
  )(read: (InputStream, Option[Long]) => Either[E, A]): Either[E, A] =
    val declaredLength = contentLength(response)
    declaredLength match
      case Some(length) if length > maxBytes =>
        closeAfterFailure(response.body())
        Left(onOversized(length))
      case _ => Try(readWithDeadline(
          response.body(),
          bodyTimeout,
          onTimeout
        )(read(_, declaredLength))) match
          case Success(result) => result
          case Failure(error)  => Left(onFailure(error))

  def readWithDeadline[E, A](
      body: InputStream,
      timeout: Duration,
      timeoutFailure: => E
  )(read: InputStream => Either[E, A]): Either[E, A] =
    if timeout == null || TimeoutDuration.isNonPositive(timeout) then
      closeAfterFailure(body)
      Left(timeoutFailure)
    else if Thread.currentThread().isInterrupted then
      closeAfterFailure(body)
      throw new InterruptedException("HTTP body read interrupted")
    else
      var outcome: Option[Either[E, A]] = None
      try
        val result = raceReadWithTimeout(body, timeout, timeoutFailure)(read)
        outcome = Some(result)
        result
      finally
        // On a completed Right transfer, propagate close() errors so truncated/corrupt streams
        // fail loudly. On a Left failure or thrown/interrupted exit, close best-effort so a
        // secondary close IOException never masks the primary error or cancellation.
        outcome match
          case Some(Right(_)) => body.close()
          case _              => closeAfterFailure(body)

  // Explicit race inside `unsupervised` so a timeout or parent cancellation closes `body` BEFORE
  // joining the reader fork, unblocking non-interruptible InputStream.read() implementations.
  private def raceReadWithTimeout[E, A](
      body: InputStream,
      timeout: Duration,
      timeoutFailure: => E
  )(read: InputStream => Either[E, A]): Either[E, A] =
    val completed = new CompletableFuture[DeadlineOutcome[E, A]]()
    unsupervised:
      var readerFinished = false
      val reader         = spawnReader(body, completed, read)
      try
        val timer = spawnTimer(timeout, completed)
        try
          completed.get() match
            case DeadlineOutcome.TimedOut =>
              closeAfterFailure(body)
              reader.cancelNow()
              Left(timeoutFailure)
            case DeadlineOutcome.ReaderDone(outcome) =>
              readerFinished = true
              timer.cancelNow()
              resolveReaderOutcome(outcome, reader, timeoutFailure)
        catch
          case interrupted: InterruptedException =>
            closeAfterFailure(body)
            reader.cancelNow()
            timer.cancelNow()
            throw interrupted
      finally
        // Guarantee `body` is closed before `unsupervised` joins `reader` on any abnormal exit
        // (including timer fork failure or fatal errors) so non-interruptible InputStream.read()
        // cannot deadlock scope teardown.
        if !readerFinished then
          closeAfterFailure(body)
          reader.cancelNow()

  private def spawnReader[E, A](
      body: InputStream,
      completed: CompletableFuture[DeadlineOutcome[E, A]],
      read: InputStream => Either[E, A]
  )(using OxUnsupervised): CancellableFork[Unit] = forkCancellable:
    var delivered = false
    try
      val value = read(body)
      delivered = true
      val _ = completed.complete(DeadlineOutcome.ReaderDone(ReaderOutcome.Completed(value)))
    catch
      case NonFatal(error) =>
        delivered = true
        val _ = completed.complete(DeadlineOutcome.ReaderDone(ReaderOutcome.Failed(error)))
    finally
      if !delivered then
        val _ = completed.complete(DeadlineOutcome.ReaderDone(ReaderOutcome.Aborted))

  private def spawnTimer[E, A](
      timeout: Duration,
      completed: CompletableFuture[DeadlineOutcome[E, A]]
  )(using OxUnsupervised): CancellableFork[Unit] = forkCancellable:
    try
      Thread.sleep(timeout)
      val _ = completed.complete(DeadlineOutcome.TimedOut)
    catch
      case _: InterruptedException => ()

  private def resolveReaderOutcome[E, A](
      outcome: ReaderOutcome[E, A],
      reader: CancellableFork[Unit],
      timeoutFailure: => E
  ): Either[E, A] = outcome match
    case ReaderOutcome.Completed(value) => value
    case ReaderOutcome.Failed(error)    => throw error
    case ReaderOutcome.Aborted          =>
      reader.join()
      Left(timeoutFailure)
