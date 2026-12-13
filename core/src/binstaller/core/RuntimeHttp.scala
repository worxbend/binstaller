package binstaller.core

import binstaller.config.Diagnostics

import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import ox.CancellableFork
import ox.OxUnsupervised
import ox.forkCancellable
import ox.unsupervised
import scala.annotation.tailrec
import scala.jdk.OptionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Thread-safe lazily-instantiated `HttpClient` resource scope.
 *
 * Allocates at most one `HttpClient` on first actual HTTP request, closes it deterministically in
 * [[close]] only if it was ever created, and fails closed if accessed after scope exit so a
 * retained installer cannot silently leak a post-scope client.
 */
private[core] final class LazyManagedHttpClient(
    create: () => HttpClient = () => RuntimeHttpClient.create(),
    closeGraceTimeout: Duration = LazyManagedHttpClient.defaultCloseGraceTimeout
) extends AutoCloseable:

  private enum State:
    case Uninitialized
    case Open(client: HttpClient)
    case Closed

  private val lock         = new Object
  private var state: State = State.Uninitialized

  def acquire(): HttpClient = lock.synchronized:
    state match
      case State.Closed => throw new IllegalStateException("HTTP client scope has been closed")
      case State.Open(client)  => client
      case State.Uninitialized =>
        val created = create()
        state = State.Open(created)
        created

  private[core] def isInitialized: Boolean = lock.synchronized:
    state match
      case State.Open(_)                      => true
      case State.Uninitialized | State.Closed => false

  override def close(): Unit =
    val toClose = lock.synchronized:
      val existing = state match
        case State.Open(client)                 => Some(client)
        case State.Uninitialized | State.Closed => None
      state = State.Closed
      existing
    toClose.foreach(closeBounded)

  // JDK 21 HttpClient.close() loops awaitTermination(Duration.ofDays(1)) indefinitely; bound
  // graceful teardown and force shutdownNow() if a remote peer stalls or the thread is interrupted.
  private def closeBounded(client: HttpClient): Unit =
    client.shutdown()
    val terminated =
      try client.awaitTermination(closeGraceTimeout)
      catch
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          false
    if !terminated then client.shutdownNow()

private[core] object LazyManagedHttpClient:
  val defaultCloseGraceTimeout: Duration = Duration.ofSeconds(5)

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

  /** Convenience overload for callers holding an already-instantiated `HttpClient`. */
  def withSuccessfulStream[E, A](
      client: HttpClient,
      url: String,
      hostGuard: String => Either[String, Unit],
      error: (String, Option[UrlProvenance]) => E
  )(read: RuntimeHttpResponse => Either[E, A]): Either[E, A] =
    withSuccessfulStream(() => client, url, hostGuard, error)(read)

  /**
   * The one GET pipeline every client shares: https check, redirects under a cumulative request
   * deadline, 2xx guard, then hand the still-open response to `read`, which owns reading and
   * closing the body and reporting its own failures. Non-2xx bodies are closed here; `error` builds
   * the caller's domain error from a message and the provenance observed so far, if any.
   *
   * `clientProvider` is invoked lazily after URL syntax validation so offline or rejected calls
   * never instantiate a JDK `HttpClient`, and post-scope `IllegalStateException`s map cleanly to
   * typed `Left` failures. `hostGuard`, `timeout`, and `nanoTime` are injectable for deterministic
   * tests without live DNS or wall-clock sleeps.
   */
  def withSuccessfulStream[E, A](
      clientProvider: () => HttpClient,
      url: String,
      hostGuard: String => Either[String, Unit],
      error: (String, Option[UrlProvenance]) => E,
      timeout: Duration = requestTimeout,
      nanoTime: () => Long = () => System.nanoTime()
  )(read: RuntimeHttpResponse => Either[E, A]): Either[E, A] = RuntimeUrl.httpsUri(url) match
    case Left(message)     => Left(error(message, None))
    case Right(initialUri) =>
      val session = RedirectSession(
        clientProvider = clientProvider,
        initialUrl = url,
        hostGuard = hostGuard,
        startNanos = nanoTime(),
        budgetNanos = RuntimeHttpBody.clampPositiveNanos(timeout),
        totalTimeout = timeout,
        nanoTime = nanoTime
      )
      val followed =
        try Right(session.follow(initialUri, Vector.empty, maxRedirects))
        catch
          case interrupted: InterruptedException => throw interrupted
          case NonFatal(cause)                   => Left(Diagnostics.describe(cause))
      followed match
        case Right(Right(result))
            if result.response.statusCode() >= 200 && result.response.statusCode() < 300 =>
          try read(result)
          catch
            case interrupted: InterruptedException =>
              RuntimeHttpBody.closeAfterFailure(result.response.body())
              throw interrupted
            case NonFatal(failure) =>
              RuntimeHttpBody.closeAfterFailure(result.response.body())
              throw failure
        case Right(Right(result)) =>
          RuntimeHttpBody.closeAfterFailure(result.response.body())
          Left(error(s"HTTP ${result.response.statusCode()}", Some(result.provenance)))
        case Right(Left((message, provenance))) =>
          Left(error(message, Option.when(provenance.redirected)(provenance)))
        case Left(message) => Left(error(message, None))

  // Encapsulates the call-invariant request/deadline state so redirect-chain recursion stays
  // flat and `@tailrec` while lazily acquiring the `HttpClient` at most once after hop 0 passes
  // `hostGuard`. Tracks a cumulative deadline across all hops rather than resetting the full
  // request timeout on every redirect.
  private final class RedirectSession(
      clientProvider: () => HttpClient,
      initialUrl: String,
      hostGuard: String => Either[String, Unit],
      startNanos: Long,
      budgetNanos: Long,
      totalTimeout: Duration,
      nanoTime: () => Long
  ):
    private var acquiredClient: Option[HttpClient] = None

    private def remainingNanos(): Long = budgetNanos - (nanoTime() - startNanos)

    private def timeoutMessage: String =
      s"HTTP request timed out after ${RuntimeHttpBody.formatTimeout(totalTimeout)}"

    private def client(): HttpClient = acquiredClient match
      case Some(existing) => existing
      case None           =>
        val created = clientProvider()
        acquiredClient = Some(created)
        created

    @tailrec
    def follow(
        current: URI,
        redirects: Vector[UrlRedirectHop],
        remaining: Int
    ): Either[(String, UrlProvenance), RuntimeHttpResponse] =
      val provenance = UrlProvenance(initialUrl, current.toString, redirects)
      val leftNanos  = remainingNanos()
      if leftNanos <= 0L then Left(timeoutMessage -> provenance)
      else
        val responseOrError = hostGuard(current.getHost).flatMap: _ =>
          val postGuardNanos = remainingNanos()
          if postGuardNanos <= 0L then Left(timeoutMessage)
          else sendRequest(client(), current, Duration.ofNanos(postGuardNanos))
        responseOrError match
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
              // Kept as a `match` rather than a for-comprehension so the recursive call stays in
              // tail position for `@tailrec`.
              redirectTarget(current, response) match
                case Left(message) => failClosing(response, message, provenance)
                case Right(uri)    =>
                  val hop = UrlRedirectHop(current.toString, uri.toString, response.statusCode())
                  RuntimeHttpBody.closeAfterFailure(response.body())
                  follow(uri, redirects :+ hop, remaining - 1)

  private def sendRequest(
      client: HttpClient,
      uri: URI,
      timeout: Duration
  ): Either[String, HttpResponse[InputStream]] =
    val request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build()
    try Right(client.send(request, HttpResponse.BodyHandlers.ofInputStream()))
    catch
      case interrupted: InterruptedException => throw interrupted
      case NonFatal(cause)                   => Left(Diagnostics.describe(cause))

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
   * Format a timeout duration for diagnostics, rendering whole seconds as `Ns` and positive
   * sub-second durations as `Nms` (or `Nns` when below 1 ms) rather than truncating to `0s`.
   */
  def formatTimeout(timeout: Duration): String =
    if timeout == null then "0s"
    else if timeout.isZero || timeout.isNegative then s"${timeout.toSeconds}s"
    else if timeout.toSeconds > 0L && timeout.toNanosPart == 0 then s"${timeout.toSeconds}s"
    else
      Try(timeout.toMillis).toOption match
        case Some(millis) if millis > 0L => s"${millis}ms"
        case Some(_)                     => s"${timeout.toNanos}ns"
        case None                        => s"${timeout.toSeconds}s"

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
            case outcome =>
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
      val _ = completed.complete(DeadlineOutcome.Completed(value))
    catch
      case NonFatal(error) =>
        delivered = true
        val _ = completed.complete(DeadlineOutcome.Failed(error))
    finally
      if !delivered then
        val _ = completed.complete(DeadlineOutcome.Aborted)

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
      outcome: DeadlineOutcome[E, A],
      reader: CancellableFork[Unit],
      timeoutFailure: => E
  ): Either[E, A] = outcome match
    case DeadlineOutcome.Completed(value) => value
    case DeadlineOutcome.Failed(error)    => throw error
    case DeadlineOutcome.Aborted          =>
      reader.join()
      Left(timeoutFailure)
    case DeadlineOutcome.TimedOut => Left(timeoutFailure)

private[core] object RuntimeUrl:

  def httpsUri(url: String): Either[String, URI] = HttpsUrl.fromString(url).map(_.uri)
