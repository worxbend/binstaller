package binstaller.core

import binstaller.config.Diagnostics

import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import ox.forkCancellable
import ox.unsupervised
import scala.annotation.tailrec
import scala.jdk.OptionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

private[core] object RuntimeHttpClient:
  val requestTimeout: Duration = Duration.ofSeconds(30)

  def create(): HttpClient = HttpClient.newBuilder()
    .connectTimeout(requestTimeout)
    .followRedirects(HttpClient.Redirect.NEVER)
    .build()

  private val redirectStatuses = Set(301, 302, 303, 307, 308)
  private val maxRedirects     = 10

  // Every redirect failure has to release the connection before returning the error. Repeating
  // `response.body().close()` at each exit is how one of them eventually gets forgotten and leaks
  // a connection from the pool, so failing and closing is a single operation here.
  private def failClosing(
      response: HttpResponse[InputStream],
      message: String,
      provenance: UrlProvenance
  ): Either[(String, UrlProvenance), Nothing] =
    RuntimeHttpBody.closeAfterFailure(response.body())
    Left(message -> provenance)

  /**
   * The one GET pipeline every client shares: https check, redirects, 2xx guard, then hand the
   * still-open response to `read`, which owns reading and closing the body and reporting its own
   * failures. Non-2xx bodies are closed here; `error` builds the caller's domain error from a
   * message and the provenance observed so far, if any.
   *
   * `hostGuard` is injectable so tests can drive the redirect and status logic against a stubbed
   * transport without live DNS. Production passes the fail-closed resolved check as
   * defense-in-depth.
   */
  def withSuccessfulStream[E, A](
      client: HttpClient,
      url: String,
      hostGuard: String => Either[String, Unit],
      error: (String, Option[UrlProvenance]) => E
  )(read: RuntimeHttpResponse => Either[E, A]): Either[E, A] = RuntimeUrl.httpsUri(url) match
    case Left(message)     => Left(error(message, None))
    case Right(initialUri) =>
      val followed =
        try Right(follow(client, url, hostGuard, initialUri, Vector.empty, maxRedirects))
        catch
          case interrupted: InterruptedException => throw interrupted
          case NonFatal(cause)                   => Left(Diagnostics.describe(cause))
      followed match
        case Right(Right(result))
            if result.response.statusCode() >= 200 && result.response.statusCode() < 300 =>
          var returned = false
          try
            val outcome = read(result)
            returned = true
            outcome
          finally
            if !returned then RuntimeHttpBody.closeAfterFailure(result.response.body())
        case Right(Right(result)) =>
          RuntimeHttpBody.closeAfterFailure(result.response.body())
          Left(error(s"HTTP ${result.response.statusCode()}", Some(result.provenance)))
        case Right(Left((message, provenance))) =>
          Left(error(message, Option.when(provenance.redirected)(provenance)))
        case Left(message) => Left(error(message, None))

  // Lives beside `withSuccessfulStream` rather than nested inside it: as a local `def` its own
  // branching aggregated into the enclosing method on top of a nesting surcharge, which read as
  // one method doing far more than it does.
  @tailrec
  private def follow(
      client: HttpClient,
      initialUrl: String,
      hostGuard: String => Either[String, Unit],
      current: URI,
      redirects: Vector[UrlRedirectHop],
      remaining: Int
  ): Either[(String, UrlProvenance), RuntimeHttpResponse] =
    val provenance = UrlProvenance(initialUrl, current.toString, redirects)
    hostGuard(current.getHost) match
      case Left(message) => Left(message -> provenance)
      case Right(())     =>
        val request = HttpRequest.newBuilder(current).timeout(requestTimeout).GET().build()
        val sent    =
          try Right(client.send(request, HttpResponse.BodyHandlers.ofInputStream()))
          catch
            case interrupted: InterruptedException => throw interrupted
            case NonFatal(cause)                   => Left(Diagnostics.describe(cause))
        sent match
          case Left(message)   => Left(message -> provenance)
          case Right(response) =>
            if !redirectStatuses(response.statusCode()) then
              // The caller streams this body, so it must stay open. Provenance lists only hops
              // this loop followed: a redirect the transport followed itself would skip the
              // per-hop https and host checks, so the client is built with Redirect.NEVER and no
              // such history is read.
              Right(RuntimeHttpResponse(response, provenance))
            else if remaining == 0 then
              failClosing(response, s"HTTP redirect limit exceeded ($maxRedirects)", provenance)
            else
              // Kept as a `match` rather than a for-comprehension: the recursive call below has to
              // stay in tail position, and moving it inside a `flatMap` lambda breaks `@tailrec`.
              redirectTarget(current, response) match
                case Left(message) => failClosing(response, message, provenance)
                case Right(uri)    =>
                  val hop = UrlRedirectHop(current.toString, uri.toString, response.statusCode())
                  RuntimeHttpBody.closeAfterFailure(response.body())
                  follow(client, initialUrl, hostGuard, uri, redirects :+ hop, remaining - 1)

  // Deliberately leaves `response` open on every path, success and failure alike: the body belongs
  // to the caller, which releases it through `failClosing`. Closing here would double-close it.
  private def redirectTarget(
      current: URI,
      response: HttpResponse[InputStream]
  ): Either[String, URI] = response.headers().firstValue("Location").toScala
    .filter(_.trim.nonEmpty) match
    case None           => Left(s"HTTP ${response.statusCode()} redirect is missing Location")
    case Some(location) =>
      // A malformed Location makes URI.resolve throw IllegalArgumentException; treat it as a
      // failed redirect rather than letting it escape the download boundary uncaught.
      Try(current.resolve(location).toString).toEither
        .left.map(error => s"invalid redirect Location: ${Diagnostics.describe(error)}")
        .flatMap(RuntimeUrl.httpsUri(_).left.map(message => s"unsafe redirect target: $message"))

private[core] final case class RuntimeHttpResponse(
    response: HttpResponse[InputStream],
    provenance: UrlProvenance
)

private[core] object RuntimeHttpBody:

  private enum DeadlineOutcome[+E, +A]:
    case Completed(result: Either[E, A])
    case Failed(error: Throwable)
    case Aborted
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
   * Total conversion of a positive `Duration` to nanoseconds, clamping overflow to `Long.MaxValue`.
   */
  def clampPositiveNanos(timeout: Duration): Long =
    if timeout == null || timeout.isZero || timeout.isNegative then 0L
    else Try(timeout.toNanos).getOrElse(Long.MaxValue)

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
      timeoutFailure: E
  )(read: InputStream => Either[E, A]): Either[E, A] =
    if timeout == null || timeout.isZero || timeout.isNegative then
      closeAfterFailure(body)
      Left(timeoutFailure)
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
      timeoutFailure: E
  )(read: InputStream => Either[E, A]): Either[E, A] =
    val completed = new CompletableFuture[DeadlineOutcome[E, A]]()
    unsupervised:
      var readerFinished = false
      val reader         = forkCancellable:
        var delivered = false
        try
          val value = read(body)
          delivered = true
          val _ = completed.complete(DeadlineOutcome.Completed(value))
        catch
          case NonFatal(error) =>
            delivered = true
            val _ = completed.complete(DeadlineOutcome.Failed(error))
        finally
          if !delivered then
            val _ = completed.complete(DeadlineOutcome.Aborted)
      try
        val timer = forkCancellable:
          try
            Thread.sleep(timeout)
            val _ = completed.complete(DeadlineOutcome.TimedOut)
          catch
            case _: InterruptedException => ()
        try
          completed.get() match
            case DeadlineOutcome.Completed(value) =>
              readerFinished = true
              timer.cancelNow()
              value
            case DeadlineOutcome.Failed(error) =>
              readerFinished = true
              timer.cancelNow()
              throw error
            case DeadlineOutcome.Aborted =>
              readerFinished = true
              timer.cancelNow()
              reader.join()
              Left(timeoutFailure)
            case DeadlineOutcome.TimedOut =>
              closeAfterFailure(body)
              reader.cancelNow()
              Left(timeoutFailure)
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

private[core] object RuntimeUrl:

  def httpsUri(url: String): Either[String, URI] = HttpsUrl.fromString(url).map(_.uri)
