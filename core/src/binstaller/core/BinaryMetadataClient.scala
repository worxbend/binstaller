package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.InputStream
import java.net.http.HttpClient
import java.time.Duration
import java.util.Objects
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

/** Expected failure from a binary metadata lookup. */
final case class BinaryMetadataError(
    url: String,
    message: String,
    provenance: Option[UrlProvenance] = None
)

/** What one inspection of a download URL observed. The body is read to hash it, then dropped. */
final case class BinaryMetadata(
    sizeBytes: Option[Long],
    provenance: UrlProvenance,
    sha256: Option[Sha256Digest] = None
)

/**
 * Boundary for inspecting a download URL for lock files: redirect provenance, size, and SHA-256.
 *
 * The name undersells the cost. A digest needs the bytes, so the production client downloads the
 * whole artifact on every call. `metadata` stays because implementations outside core rely on it.
 */
trait BinaryMetadataClient:
  /** Inspect a download URL. The production client streams the full artifact to hash it. */
  def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata]

/** Binary metadata client constructors. */
object BinaryMetadataClient:
  /**
   * JDK HTTP implementation. Note: sha256 requires the artifact bytes, so this performs a full
   * streamed GET (hashing in a single pass), not a HEAD. Under `--locked` the artifact is fetched
   * here for lock validation and again by the installer; this keeps lock validation all-or-nothing
   * (every tool verified before any install) without holding every artifact on disk at once.
   *
   * Prefer [[useJdk]] or [[BinaryInstaller.useDefault]] when deterministic `HttpClient` cleanup
   * matters.
   */
  def jdk: BinaryMetadataClient = jdk(BinaryDownloadLimits.default)

  /**
   * JDK HTTP metadata client configured with explicit body size and timeout limits.
   *
   * Defers allocating the underlying `HttpClient` until the first request passes URL and host
   * validation.
   */
  def jdk(limits: BinaryDownloadLimits): BinaryMetadataClient =
    lazy val client: HttpClient = RuntimeHttpClient.create()
    JdkBinaryMetadataClient.lazyClient(() => client, limits = limits)

  /** Use a JDK metadata client backed by an owned `HttpClient` closed after `use`. */
  def useJdk[A](use: BinaryMetadataClient => A): A = useJdk(BinaryDownloadLimits.default)(use)

  /** Use a JDK metadata client with explicit limits and deterministic `HttpClient` close. */
  def useJdk[A](limits: BinaryDownloadLimits)(use: BinaryMetadataClient => A): A =
    val validUse = Objects.requireNonNull(use, "use must not be null")
    Using.resource(LazyManagedHttpClient()): managedClient =>
      validUse(JdkBinaryMetadataClient.lazyClient(() => managedClient.acquire(), limits = limits))

  // Lazy per-call managed client used as the default for BinaryInstallerService.resolving so
  // callers who do not run `lock` or `--locked` never allocate or leak an HttpClient.
  private[core] val lazyScopedJdk: BinaryMetadataClient = url =>
    useJdk(_.metadata(url))

private[core] final class JdkBinaryMetadataClient private (
    clientProvider: () => HttpClient,
    hostGuard: String => Either[String, Unit],
    limits: BinaryDownloadLimits
) extends BinaryMetadataClient:

  def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] =
    BinaryDownloadLimits.invalidLimitsMessage(limits, timeoutMessage) match
      case Some(message) => Left(BinaryMetadataError(url, message, None))
      case None          => RuntimeHttpClient.withSuccessfulStream(
          clientProvider,
          url,
          hostGuard,
          (message, provenance) => BinaryMetadataError(url, message, provenance)
        ): result =>
          RuntimeHttpBody.readBoundedWithDeadline(
            result.response,
            limits.maxBytes,
            limits.bodyTimeout,
            onOversized = length =>
              BinaryMetadataError(
                url,
                BinaryDownloadLimits.maxSizeMessage(length, limits.maxBytes),
                Some(result.provenance)
              ),
            onTimeout = BinaryMetadataError(
              url,
              timeoutMessage(limits.bodyTimeout),
              Some(result.provenance)
            ),
            onFailure = error =>
              BinaryMetadataError(url, Diagnostics.describe(error), Some(result.provenance))
          )((input, _) => inspectBody(url, input, result.provenance))

  private def timeoutMessage(timeout: Duration): String =
    s"metadata response body timed out after ${TimeoutDuration.format(timeout)}"

  private def inspectBody(
      url: String,
      input: InputStream,
      provenance: UrlProvenance
  ): Either[BinaryMetadataError, BinaryMetadata] = Try:
    Sha256.digestStream(input, limits.maxBytes)
  match
    case Failure(error) =>
      Left(BinaryMetadataError(url, Diagnostics.describe(error), Some(provenance)))
    case Success(Left(message))         => Left(BinaryMetadataError(url, message, Some(provenance)))
    case Success(Right((digest, size))) =>
      Right(BinaryMetadata(Some(size), provenance, Some(digest)))

private[core] object JdkBinaryMetadataClient:

  def apply(
      client: HttpClient,
      hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
      limits: BinaryDownloadLimits = BinaryDownloadLimits.default
  ): JdkBinaryMetadataClient = new JdkBinaryMetadataClient(() => client, hostGuard, limits)

  def lazyClient(
      clientProvider: () => HttpClient,
      hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
      limits: BinaryDownloadLimits = BinaryDownloadLimits.default
  ): JdkBinaryMetadataClient = new JdkBinaryMetadataClient(clientProvider, hostGuard, limits)
