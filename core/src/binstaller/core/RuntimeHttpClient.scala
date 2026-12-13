package binstaller.core

import binstaller.config.Diagnostics

import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import scala.annotation.tailrec
import scala.jdk.OptionConverters.*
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

  private enum FollowOutcome:
    case Connected(result: RuntimeHttpResponse)
    case Failed(message: String, provenance: Option[UrlProvenance])

  private def failedOutcome(message: String, provenance: UrlProvenance): FollowOutcome.Failed =
    FollowOutcome.Failed(message, Option.when(provenance.redirected)(provenance))

  // Every redirect failure has to release the connection before returning the error. Repeating
  // `response.body().close()` at each exit is how one of them eventually gets forgotten and leaks
  // a connection from the pool, so failing and closing is a single operation here.
  private def failClosing(
      response: HttpResponse[InputStream],
      message: String,
      provenance: UrlProvenance
  ): FollowOutcome.Failed =
    RuntimeHttpBody.closeAfterFailure(response.body())
    failedOutcome(message, provenance)

  private def isSuccessStatus(statusCode: Int): Boolean = statusCode >= 200 && statusCode < 300

  private def checkInterrupted(): Unit = if Thread.currentThread().isInterrupted then
    throw new InterruptedException("HTTP request interrupted")

  private def invokeReader[E, A](
      result: RuntimeHttpResponse,
      read: RuntimeHttpResponse => Either[E, A]
  ): Either[E, A] =
    var returned = false
    try
      val outcome = read(result)
      returned = true
      outcome
    finally
      if !returned then RuntimeHttpBody.closeAfterFailure(result.response.body())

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
        budgetNanos = TimeoutDuration.clampPositiveNanos(timeout),
        totalTimeout = timeout,
        nanoTime = nanoTime
      )
      val followed =
        try session.follow(initialUri, Vector.empty, maxRedirects)
        catch
          case interrupted: InterruptedException => throw interrupted
          case NonFatal(cause) => FollowOutcome.Failed(Diagnostics.describe(cause), None)
      followed match
        case FollowOutcome.Connected(result) if isSuccessStatus(result.response.statusCode()) =>
          invokeReader(result, read)
        case FollowOutcome.Connected(result) =>
          RuntimeHttpBody.closeAfterFailure(result.response.body())
          Left(error(s"HTTP ${result.response.statusCode()}", Some(result.provenance)))
        case FollowOutcome.Failed(message, provenance) => Left(error(message, provenance))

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
      s"HTTP request timed out after ${TimeoutDuration.format(totalTimeout)}"

    private def client(): Either[String, HttpClient] = acquiredClient match
      case Some(existing) => Right(existing)
      case None           =>
        try
          val created = clientProvider()
          acquiredClient = Some(created)
          Right(created)
        catch
          case interrupted: InterruptedException => throw interrupted
          case NonFatal(cause)                   => Left(Diagnostics.describe(cause))

    private def sendGuardedHop(current: URI): Either[String, HttpResponse[InputStream]] =
      val guarded =
        try hostGuard(current.getHost)
        catch
          case interrupted: InterruptedException => throw interrupted
          case NonFatal(cause)                   => Left(Diagnostics.describe(cause))
      guarded.flatMap: _ =>
        checkInterrupted()
        val postGuardNanos = remainingNanos()
        if postGuardNanos <= 0L then Left(timeoutMessage)
        else client().flatMap(sendRequest(_, current, Duration.ofNanos(postGuardNanos)))

    @tailrec
    def follow(
        current: URI,
        redirects: Vector[UrlRedirectHop],
        remaining: Int
    ): FollowOutcome =
      checkInterrupted()
      val provenance = UrlProvenance(initialUrl, current.toString, redirects)
      if remainingNanos() <= 0L then failedOutcome(timeoutMessage, provenance)
      else
        sendGuardedHop(current) match
          case Left(message)   => failedOutcome(message, provenance)
          case Right(response) =>
            if !redirectStatuses(response.statusCode()) then
              // The caller streams this body, so it must stay open. Provenance lists only hops
              // this loop followed: a redirect the transport followed itself would skip the
              // per-hop https and host checks, so the client is built with Redirect.NEVER and no
              // such history is read.
              FollowOutcome.Connected(RuntimeHttpResponse(response, provenance))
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
    try
      val request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build()
      Right(client.send(request, HttpResponse.BodyHandlers.ofInputStream()))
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

private[core] object RuntimeUrl:

  def httpsUri(url: String): Either[String, URI] = HttpsUrl.fromString(url).map(_.uri)
