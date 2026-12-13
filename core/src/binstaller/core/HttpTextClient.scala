package binstaller.core

import binstaller.config.Diagnostics

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.net.http.HttpClient
import java.time.Duration
import java.util.Objects
import scala.util.Using
import scala.util.control.NonFatal

/** Expected failure from a text version resolver. */
final case class HttpTextError(
    url: String,
    message: String,
    provenance: Option[UrlProvenance] = None
)

/** Text response paired with the effective URL metadata observed by the HTTP client. */
final case class HttpTextResponse(text: String, provenance: UrlProvenance)

/** Boundary for fetching small text values such as version resolver endpoints. */
trait HttpTextClient:
  /** Fetch text from a URL, returning domain errors rather than throwing expected failures. */
  def getText(url: String): Either[HttpTextError, String] = getTextWithProvenance(url).map(_.text)

  /** Fetch text and report the initial URL, final URL, and redirect chain. */
  def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse]

/** HTTP text client constructors. */
object HttpTextClient:

  /**
   * JDK HTTP implementation with HTTPS and a timeout. The JDK client never follows a redirect on
   * its own: every hop goes through the guarded loop in `RuntimeHttpClient`.
   *
   * Defers allocating the underlying `HttpClient` until the first request passes URL and host
   * validation. Prefer [[useJdk]] or [[BinaryInstaller.useDefault]] when deterministic `HttpClient`
   * cleanup matters.
   */
  def jdk: HttpTextClient =
    lazy val client: HttpClient = RuntimeHttpClient.create()
    JdkHttpTextClient.lazyClient(() => client)

  /** Use a JDK text client backed by an owned `HttpClient` closed after `use`. */
  def useJdk[A](use: HttpTextClient => A): A =
    val validUse = Objects.requireNonNull(use, "use must not be null")
    Using.resource(LazyManagedHttpClient()): managedClient =>
      validUse(JdkHttpTextClient.lazyClient(() => managedClient.acquire()))

private[core] final class JdkHttpTextClient private (
    clientProvider: () => HttpClient,
    hostGuard: String => Either[String, Unit],
    bodyTimeout: Duration
) extends HttpTextClient:

  private val maxResponseBytes       = 4L * 1024L * 1024L
  private val maxInitialBufferBytes  = 64 * 1024
  private val defaultInitialBufBytes = 4 * 1024

  def getTextWithProvenance(
      url: String
  ): Either[HttpTextError, HttpTextResponse] =
    if bodyTimeout == null then
      Left(HttpTextError(url, "text response body timeout must not be null", None))
    else if TimeoutDuration.isNonPositive(bodyTimeout) then
      Left(HttpTextError(url, timeoutMessage, None))
    else
      RuntimeHttpClient.withSuccessfulStream(
        clientProvider,
        url,
        hostGuard,
        (message, provenance) => HttpTextError(url, message, provenance)
      ): result =>
        RuntimeHttpBody.readBoundedWithDeadline(
          result.response,
          maxResponseBytes,
          bodyTimeout,
          onOversized = _ =>
            HttpTextError(
              url,
              oversizedMessage(maxResponseBytes),
              Some(result.provenance)
            ),
          onTimeout = HttpTextError(url, timeoutMessage, Some(result.provenance)),
          onFailure = error =>
            HttpTextError(url, Diagnostics.describe(error), Some(result.provenance))
        ): (input, declaredLength) =>
          val initialCapacity = declaredLength
            .map(length => math.min(length, maxInitialBufferBytes.toLong).toInt.max(256))
            .getOrElse(defaultInitialBufBytes)
          readBounded(input, maxResponseBytes, initialCapacity)
            .map(text => HttpTextResponse(text, result.provenance))
            .left.map(message => HttpTextError(url, message, Some(result.provenance)))

  private def timeoutMessage: String =
    s"text response body timed out after ${TimeoutDuration.format(bodyTimeout)}"

  private def oversizedMessage(maxBytes: Long): String =
    s"text response exceeds max allowed $maxBytes bytes"

  private def readBounded(
      input: InputStream,
      maxBytes: Long,
      initialCapacity: Int
  ): Either[String, String] =
    try
      val output   = ByteArrayOutputStream(initialCapacity)
      val buffer   = Array.ofDim[Byte](8192)
      var total    = 0L
      var exceeded = false
      if Thread.currentThread().isInterrupted then
        throw new InterruptedException("text response read interrupted")
      var count = input.read(buffer)
      while count != -1 && !exceeded do
        if Thread.currentThread().isInterrupted then
          throw new InterruptedException("text response read interrupted")
        total += count
        if total > maxBytes then exceeded = true
        else
          output.write(buffer, 0, count)
          count = input.read(buffer)
      if exceeded then Left(oversizedMessage(maxBytes))
      else Right(output.toString(StandardCharsets.UTF_8))
    catch case NonFatal(error) => Left(Diagnostics.describe(error))

private[core] object JdkHttpTextClient:

  def apply(
      client: HttpClient,
      hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
      bodyTimeout: Duration = RuntimeHttpClient.requestTimeout
  ): JdkHttpTextClient = new JdkHttpTextClient(() => client, hostGuard, bodyTimeout)

  def lazyClient(
      clientProvider: () => HttpClient,
      hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
      bodyTimeout: Duration = RuntimeHttpClient.requestTimeout
  ): JdkHttpTextClient = new JdkHttpTextClient(clientProvider, hostGuard, bodyTimeout)
