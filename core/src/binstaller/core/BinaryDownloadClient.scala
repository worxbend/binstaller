package binstaller.core

import binstaller.config.Sha256Digest

import java.net.http.HttpClient
import java.nio.file.Path
import java.time.Duration
import java.util.Objects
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
  def discard(): Unit = DownloadArtifactFiles.discard(path)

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
   * Defers allocating the underlying `HttpClient` until the first request passes URL and host
   * validation.
   */
  def jdk(limits: BinaryDownloadLimits): BinaryDownloadClient =
    lazy val client: HttpClient = RuntimeHttpClient.create()
    JdkBinaryDownloadClient.lazyClient(() => client, limits = limits)

  /** Use a JDK binary download client backed by an owned `HttpClient` closed after `use`. */
  def useJdk[A](use: BinaryDownloadClient => A): A = useJdk(BinaryDownloadLimits.default)(use)

  /** Use a JDK binary download client with explicit limits and deterministic `HttpClient` close. */
  def useJdk[A](limits: BinaryDownloadLimits)(use: BinaryDownloadClient => A): A =
    val validUse = Objects.requireNonNull(use, "use must not be null")
    Using.resource(LazyManagedHttpClient()): managedClient =>
      validUse(JdkBinaryDownloadClient.lazyClient(() => managedClient.acquire(), limits = limits))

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
    s"download body timed out after ${TimeoutDuration.format(timeout)}"

  private[core] def invalidLimitsMessage(
      limits: BinaryDownloadLimits,
      formatTimeout: Duration => String = timeoutMessage
  ): Option[String] =
    if limits == null then Some("download limits must not be null")
    else if limits.maxBytes < 1L then
      Some(s"download maxBytes must be at least 1, got ${limits.maxBytes}")
    else if limits.bodyTimeout == null then Some("download bodyTimeout must not be null")
    else if TimeoutDuration.isNonPositive(limits.bodyTimeout) then
      Some(formatTimeout(limits.bodyTimeout))
    else None
