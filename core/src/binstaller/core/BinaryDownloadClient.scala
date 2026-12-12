package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.Sha256Digest

import java.io.InputStream
import java.io.OutputStream
import java.net.http.HttpClient
import java.net.http.HttpResponse
import java.time.Duration
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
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

/** File-backed downloaded artifact used by the installation pipeline. */
final case class BinaryDownloadArtifact(
    path: Path,
    provenance: UrlProvenance,
    sha256: Sha256Digest,
    sizeBytes: Long
):

  def discard(): Unit =
    DownloadArtifactFiles.deregisterExitDeletion(path)
    val _ = Try(Files.deleteIfExists(path))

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

  /** JDK HTTP implementation configured with explicit body size and timeout limits. */
  def jdk(limits: BinaryDownloadLimits): BinaryDownloadClient =
    JdkBinaryDownloadClient(RuntimeHttpClient.create(), limits)

  /** Use a JDK binary download client backed by an owned `HttpClient` closed after `use`. */
  def useJdk[A](use: BinaryDownloadClient => A): A = useJdk(BinaryDownloadLimits.default)(use)

  /** Use a JDK binary download client with explicit limits and deterministic `HttpClient` close. */
  def useJdk[A](limits: BinaryDownloadLimits)(use: BinaryDownloadClient => A): A =
    Using.resource(RuntimeHttpClient.create()): httpClient =>
      use(JdkBinaryDownloadClient(httpClient, limits))

/** Runtime limits applied while reading downloaded artifact bodies. */
final case class BinaryDownloadLimits(maxBytes: Long, bodyTimeout: Duration)

/** Default binary-download limit values. */
object BinaryDownloadLimits:

  /** Conservative default sized for developer tools while bounding memory and stalled bodies. */
  val default: BinaryDownloadLimits = BinaryDownloadLimits(
    maxBytes = 512L * 1024L * 1024L,
    bodyTimeout = Duration.ofMinutes(30)
  )

  // One wording for an oversized body, so lock inspection and the installer cannot drift apart.
  private[core] def maxSizeMessage(actualBytes: Long, maxBytes: Long): String =
    s"download size $actualBytes exceeds max allowed $maxBytes bytes"

private[core] final class JdkBinaryDownloadClient(
    client: HttpClient,
    limits: BinaryDownloadLimits = BinaryDownloadLimits.default,
    hostGuard: String => Either[String, Unit] = NetworkTargetGuard.validateResolved(_),
    val artifactFiles: DownloadArtifactFiles = DownloadArtifactFiles.systemTemp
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
    client,
    url,
    hostGuard,
    (message, provenance) => BinaryDownloadError(url, message, provenance)
  )(result => readBodyToFile(result.provenance, result.response, progressObserver))

  private def readBodyToFile(
      provenance: UrlProvenance,
      response: HttpResponse[InputStream],
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    val totalBytes = RuntimeHttpBody.contentLength(response)

    totalBytes match
      case Some(length) if length > limits.maxBytes =>
        RuntimeHttpBody.closeAfterFailure(response.body())
        Left(BinaryDownloadError(
          provenance.initialUrl,
          BinaryDownloadLimits.maxSizeMessage(length, limits.maxBytes),
          Some(provenance)
        ))
      case _ =>
        val timeoutError = BinaryDownloadError(
          provenance.initialUrl,
          s"download body timed out after ${limits.bodyTimeout.toSeconds}s",
          Some(provenance)
        )
        var temporaryPath: Option[Path] = None
        var ownershipTransferred        = false
        try
          val result = Try:
            RuntimeHttpBody.readWithDeadline(response.body(), limits.bodyTimeout, timeoutError):
              input =>
                val tempPath = artifactFiles.create()
                temporaryPath = Some(tempPath)
                writeBodyToTemporaryFile(
                  tempPath,
                  provenance,
                  input,
                  totalBytes,
                  progressObserver
                )
          match
            case Success(result) => result
            case Failure(error)  => Left(BinaryDownloadError(
                provenance.initialUrl,
                Diagnostics.describe(error),
                Some(provenance)
              ))
          ownershipTransferred = result.isRight
          result
        finally
          // The deadline joins its reader before returning, so this also owns files from a reader
          // cancelled after its last write, or from a response/output close that failed.
          if !ownershipTransferred then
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
    val outputStream = Files.newOutputStream(
      tempPath,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE
    )
    var outcome: Option[Either[BinaryDownloadError, BinaryDownloadArtifact]] = None
    try
      val result = BoundedBinaryBodyReader.write(
        provenance.finalUrl,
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

private[core] object BoundedBinaryBodyReader:

  def write(
      url: String,
      input: InputStream,
      output: OutputStream,
      totalBytes: Option[Long],
      limits: BinaryDownloadLimits,
      progressObserver: BinaryDownloadProgressObserver,
      nowNanos: () => Long = () => System.nanoTime()
  ): Either[BinaryDownloadError, (Sha256Digest, Long)] = totalBytes match
    case Some(length) if length > limits.maxBytes =>
      Left(BinaryDownloadError(url, BinaryDownloadLimits.maxSizeMessage(length, limits.maxBytes)))
    case _ => (Try:
        val deadline       = nowNanos() + limits.bodyTimeout.toNanos
        val digest         = MessageDigest.getInstance("SHA-256")
        val buffer         = Array.ofDim[Byte](64 * 1024)
        val reportProgress = progressObserver ne BinaryDownloadProgressObserver.none
        var total          = 0L
        if reportProgress then
          progressObserver.onProgress(BinaryDownloadProgress.Started(url, totalBytes))
        var count = input.read(buffer)
        while count != -1 do
          rejectAfterDeadline(nowNanos(), deadline, limits.bodyTimeout)
          total += count
          if total > limits.maxBytes then
            throw IllegalArgumentException(
              BinaryDownloadLimits.maxSizeMessage(total, limits.maxBytes)
            )
          output.write(buffer, 0, count)
          digest.update(buffer, 0, count)
          if reportProgress then
            progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, total, totalBytes))
          count = input.read(buffer)
        rejectAfterDeadline(nowNanos(), deadline, limits.bodyTimeout)
        if reportProgress then
          progressObserver.onProgress(BinaryDownloadProgress.Finished(url, total, totalBytes))
        Sha256Digest.trusted(Sha256.hex(digest.digest())) -> total
      ) match
        case Success(result) => Right(result)
        case Failure(error)  => Left(BinaryDownloadError(url, Diagnostics.describe(error)))

  private def rejectAfterDeadline(now: Long, deadline: Long, timeout: Duration): Unit =
    // Subtraction is wrap-safe across System.nanoTime() rollover from Long.MaxValue to Long.MinValue.
    if now - deadline > 0L then
      throw IllegalArgumentException(s"download body timed out after ${timeout.toSeconds}s")
