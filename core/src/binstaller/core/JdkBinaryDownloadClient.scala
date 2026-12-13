package binstaller.core

import binstaller.config.Diagnostics

import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.http.HttpClient
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicReference
import scala.util.Try
import scala.util.control.NonFatal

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
      case NonFatal(error) =>
        Left(BinaryDownloadError(url, Diagnostics.describe(error), Some(artifact.provenance)))
    finally artifact.discard()

  override def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    if progressObserver == null then
      Left(BinaryDownloadError(url, BoundedBinaryBodyReader.nullProgressObserverMessage, None))
    else
      BinaryDownloadLimits.invalidLimitsMessage(limits) match
        case Some(message) => Left(BinaryDownloadError(url, message, None))
        case None          => RuntimeHttpClient.withSuccessfulStream(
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
          onFailure = error => downloadError(provenance)(Diagnostics.describe(error))
        ).map(_ => artifact)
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
      val spec = BoundedBinaryBodyReader.StreamSpec(
        provenance.withoutRedirectQueries.finalUrl,
        totalBytes,
        limits,
        progressObserver
      )
      val result = BoundedBinaryBodyReader.writeUnfinished(input, outputStream, spec)
        .map((digest, size) => BinaryDownloadArtifact(tempPath, provenance, digest, size))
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
