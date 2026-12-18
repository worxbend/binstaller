package binstaller.core

import binstaller.config.Sha256Digest

import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import scala.jdk.CollectionConverters.*

private[core] final class FakeHttpTextClient(text: String) extends HttpTextClient:

  def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
    if url == "https://dl.k8s.io/release/stable.txt" then
      Right(HttpTextResponse(text, UrlProvenance.direct(url)))
    else Left(HttpTextError(url, s"unexpected URL $url"))

private[core] final class RoutingHttpTextClient(
    responses: Map[String, Either[HttpTextError, HttpTextResponse]]
) extends HttpTextClient:

  def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
    responses.getOrElse(url, Left(HttpTextError(url, s"unexpected URL $url")))

private[core] final class LockHttpTextClient(text: String, provenance: UrlProvenance)
    extends HttpTextClient:

  def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
    if url == provenance.initialUrl then Right(HttpTextResponse(text, provenance))
    else Left(HttpTextError(url, s"unexpected URL $url"))

/**
 * Base for byte-based download fakes.
 *
 * `BinaryDownloadClient` deals in artifact files because the install pipeline streams, but a test
 * fake almost always has its payload as a literal byte array. This writes that array to a temp file
 * once, here, so each fake states only what it is actually about — which URLs it answers, what
 * progress it emits, what concurrency it observes.
 */
private[core] object BytesBinaryDownloadClient:
  private[core] lazy val artifactDirectory: Path = DetachedTempDirectories.create("test-downloads")

private[core] abstract class BytesBinaryDownloadClient extends BinaryDownloadClient:

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult]

  final def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    bytesFor(url, progressObserver).map: result =>
      val path = Files.createTempFile(
        BytesBinaryDownloadClient.artifactDirectory,
        "binstaller-test-download-",
        ".artifact"
      )
      var wrote = false
      try
        val _    = Files.write(path, result.bytes)
        val arti = BinaryDownloadArtifact(
          path,
          result.provenance,
          Sha256Digest.trusted(Sha256.digest(result.bytes)),
          result.bytes.length.toLong
        )
        wrote = true
        arti
      finally
        if !wrote then
          val _ = scala.util.Try(Files.deleteIfExists(path))

private[core] final class FakeBinaryDownloadClient(result: Either[BinaryDownloadError, Array[Byte]])
    extends BytesBinaryDownloadClient:

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult] = result
    .left.map(error => error.copy(url = url))
    .map(bytes => BinaryDownloadResult(bytes, UrlProvenance.direct(url)))

private object FakeBinaryDownloadClient:

  def success(bytes: Array[Byte]): FakeBinaryDownloadClient = FakeBinaryDownloadClient(Right(bytes))

  def failure(message: String): FakeBinaryDownloadClient =
    FakeBinaryDownloadClient(Left(BinaryDownloadError("", message)))

private[core] final class ProgressingBinaryDownloadClient(bytes: Array[Byte])
    extends BytesBinaryDownloadClient:

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult] =
    val halfway = bytes.length.toLong / 2L
    val total   = Some(bytes.length.toLong)
    progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
    progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, halfway, total))
    progressObserver.onProgress(BinaryDownloadProgress.Finished(url, bytes.length.toLong, total))
    Right(BinaryDownloadResult(bytes, UrlProvenance.direct(url)))

private[core] final class RedirectingBinaryDownloadClient(provenance: UrlProvenance)
    extends BytesBinaryDownloadClient:

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult] =
    val bytes = "alpha".getBytes(StandardCharsets.UTF_8)
    progressObserver.onProgress(BinaryDownloadProgress.Started(provenance.finalUrl, Some(5L)))
    progressObserver.onProgress(BinaryDownloadProgress.Advanced(provenance.finalUrl, 5L, Some(5L)))
    progressObserver.onProgress(BinaryDownloadProgress.Finished(provenance.finalUrl, 5L, Some(5L)))
    Right(BinaryDownloadResult(bytes, provenance))

private[core] final class RecordingBinaryDownloadProgressObserver
    extends BinaryDownloadProgressObserver:
  private var recordedUrls: Vector[String] = Vector.empty

  def urls: Vector[String] = recordedUrls

  def onProgress(progress: BinaryDownloadProgress): Unit =
    val url = progress match
      case BinaryDownloadProgress.Started(value, _)     => value
      case BinaryDownloadProgress.Advanced(value, _, _) => value
      case BinaryDownloadProgress.Finished(value, _, _) => value
    recordedUrls = recordedUrls :+ url

private[core] final class RoutingBinaryDownloadClient(
    results: Map[String, Either[String, Array[Byte]]]
) extends BytesBinaryDownloadClient:

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult] = results
    .getOrElse(url, Left(s"unexpected URL $url"))
    .left.map(message => BinaryDownloadError(url, message))
    .map(bytes => BinaryDownloadResult(bytes, UrlProvenance.direct(url)))

private object RoutingBinaryDownloadClient:

  def success: RoutingBinaryDownloadClient = RoutingBinaryDownloadClient(Map(
    "https://example.invalid/alpha" -> Right("alpha".getBytes(StandardCharsets.UTF_8)),
    "https://example.invalid/beta"  -> Right("beta".getBytes(StandardCharsets.UTF_8))
  ))

private[core] def requireRendezvous(
    latch: CountDownLatch,
    timeout: Duration,
    description: String
): Unit = if !latch.await(timeout.toMillis, TimeUnit.MILLISECONDS) then
  throw java.lang.AssertionError(s"rendezvous timed out: $description")

private[core] final class ConcurrentTrackingDownloadClient(urls: Vector[String])
    extends BytesBinaryDownloadClient:

  private val expectedStarts = CountDownLatch(urls.size)
  private val active         = AtomicInteger(0)
  private val peak           = AtomicInteger(0)

  private val payloads =
    urls.map(url => url -> fileName(url).getBytes(StandardCharsets.UTF_8)).toMap

  def maxInFlight: Int = peak.get()

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult] = payloads.get(url) match
    case None        => Left(BinaryDownloadError(url, s"unexpected URL $url"))
    case Some(bytes) =>
      val current = active.incrementAndGet()
      updatePeak(current)
      expectedStarts.countDown()
      requireRendezvous(
        expectedStarts,
        Duration.ofSeconds(5),
        s"${urls.size} downloads to start together"
      )
      try
        progressObserver.onProgress(BinaryDownloadProgress.Started(url, Some(bytes.length.toLong)))
        progressObserver.onProgress(
          BinaryDownloadProgress.Advanced(url, bytes.length.toLong, Some(bytes.length.toLong))
        )
        progressObserver.onProgress(
          BinaryDownloadProgress.Finished(url, bytes.length.toLong, Some(bytes.length.toLong))
        )
        Right(BinaryDownloadResult(bytes, UrlProvenance.direct(url)))
      finally
        val _ = active.decrementAndGet()

  private def updatePeak(current: Int): Unit =
    val _ = peak.updateAndGet(previous => math.max(previous, current))

  private def fileName(url: String): String = url.split('/').toVector.lastOption.getOrElse(url)

private[core] final class ParallelismProbeDownloadClient extends BytesBinaryDownloadClient:

  private val active      = AtomicInteger(0)
  private val peak        = AtomicInteger(0)
  private val bothStarted = CountDownLatch(2)

  def maxInFlight: Int = peak.get()

  protected def bytesFor(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadResult] =
    val current = active.incrementAndGet()
    val _       = peak.updateAndGet(previous => math.max(previous, current))
    bothStarted.countDown()
    // Not a required rendezvous: under applyParallelism(1) the second download only starts after
    // this one finishes, so the timeout expiring is the very serialization signal the probe
    // measures. A hard requireRendezvous here would fail the serialized case it exists to prove.
    val _ = bothStarted.await(150, TimeUnit.MILLISECONDS)
    try
      val bytes = url.split('/').last.getBytes(StandardCharsets.UTF_8)
      Right(BinaryDownloadResult(bytes, UrlProvenance.direct(url)))
    finally
      val _ = active.decrementAndGet()

private[core] final class RoutingBinaryMetadataClient(results: Map[String, BinaryMetadata])
    extends BinaryMetadataClient:

  def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] = results
    .get(url)
    .toRight(BinaryMetadataError(url, s"unexpected URL $url"))

private[core] final class RecordingBinaryMetadataClient(
    response: String => Either[BinaryMetadataError, BinaryMetadata]
) extends BinaryMetadataClient:

  private var requestedUrls: Vector[String] = Vector.empty

  def urls: Vector[String] = requestedUrls

  def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] =
    requestedUrls = requestedUrls :+ url
    response(url)

private[core] final class RecordingInstallerEventObserver extends InstallerEventObserver:

  private var recordedEvents: Vector[InstallerEvent] = Vector.empty

  def events: Vector[InstallerEvent] = recordedEvents

  def onEvent(event: InstallerEvent): Unit = recordedEvents = recordedEvents :+ event

private[core] final class RecordingApplyStateStore(delegate: ApplyStateStore)
    extends ApplyStateStore:

  private var states: Vector[ApplyState] = Vector.empty

  def savedStates: Vector[ApplyState] = states

  def cwd: Path = delegate.cwd

  def load(path: Path): Either[ApplyStateError, Option[ApplyState]] = delegate.load(path)

  def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
    states = states :+ state
    delegate.save(path, state)

private[core] final class StaticHttpClient[T](response: HttpResponse[T]) extends HttpClient:

  private val sentRequests = AtomicInteger(0)

  def requestCount: Int = sentRequests.get()

  override def cookieHandler(): Optional[CookieHandler] = Optional.empty()

  override def connectTimeout(): Optional[Duration] = Optional.empty()

  override def followRedirects(): HttpClient.Redirect = HttpClient.Redirect.NEVER

  override def proxy(): Optional[ProxySelector] = Optional.empty()

  override def sslContext(): SSLContext = SSLContext.getDefault

  override def sslParameters(): SSLParameters = SSLParameters()

  override def authenticator(): Optional[Authenticator] = Optional.empty()

  override def version(): HttpClient.Version = HttpClient.Version.HTTP_1_1

  override def executor(): Optional[Executor] = Optional.empty()

  override def send[A](
      request: HttpRequest,
      responseBodyHandler: HttpResponse.BodyHandler[A]
  ): HttpResponse[A] =
    val _ = sentRequests.incrementAndGet()
    unsafeCast(response)

  // The canned response's body type is fixed at construction, but `send` is generic in the
  // caller's BodyHandler type — the two only agree because tests always pair a client with the
  // handler shape its response was built for. Unchecked, so it lives in one named place.
  private def unsafeCast[A](canned: HttpResponse[T]): HttpResponse[A] =
    canned.asInstanceOf[HttpResponse[A]]

  override def sendAsync[A](
      request: HttpRequest,
      responseBodyHandler: HttpResponse.BodyHandler[A]
  ): CompletableFuture[HttpResponse[A]] =
    CompletableFuture.completedFuture(send(request, responseBodyHandler))

  override def sendAsync[A](
      request: HttpRequest,
      responseBodyHandler: HttpResponse.BodyHandler[A],
      pushPromiseHandler: HttpResponse.PushPromiseHandler[A]
  ): CompletableFuture[HttpResponse[A]] =
    CompletableFuture.completedFuture(send(request, responseBodyHandler))

  override def newWebSocketBuilder(): WebSocket.Builder =
    throw UnsupportedOperationException("websocket not used in tests")

private final case class FakeHttpResponse[T](
    responseUri: String,
    responseStatusCode: Int,
    responseBody: T,
    responseHeaders: Map[String, Vector[String]] = Map.empty
) extends HttpResponse[T]:

  def statusCode(): Int = responseStatusCode

  def request(): HttpRequest = HttpRequest.newBuilder(URI.create(responseUri)).build()

  // Production clients never let the JDK follow a redirect, so no response has a predecessor.
  def previousResponse(): Optional[HttpResponse[T]] = Optional.empty()

  def headers(): HttpHeaders = HttpHeaders.of(
    responseHeaders.view.mapValues(_.asJava).toMap.asJava,
    (_, _) => true
  )

  def body(): T = responseBody

  def sslSession(): Optional[SSLSession] = Optional.empty()

  def uri(): URI = URI.create(responseUri)

  def version(): HttpClient.Version = HttpClient.Version.HTTP_1_1

private[core] final class RecordingCommandExecutor(result: Either[String, Unit] = Right(()))
    extends CommandExecutor:

  private var recordedCommands: Vector[CommandSpec] = Vector.empty

  def commands: Vector[CommandSpec] = recordedCommands

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    recordedCommands = recordedCommands :+ spec
    result.left.map(message => CommandExecutionError(spec, message, None))

private[core] final class SequencedCommandExecutor(results: Vector[Either[String, Unit]])
    extends CommandExecutor:

  private var recordedCommands: Vector[CommandSpec] = Vector.empty

  def commands: Vector[CommandSpec] = recordedCommands

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    recordedCommands = recordedCommands :+ spec
    val index  = recordedCommands.size - 1
    val result = results.lift(index).getOrElse(Right(()))
    result.left.map(message => CommandExecutionError(spec, message, Some(1)))

private[core] final class PasswordLeakingCommandExecutor(password: String) extends CommandExecutor:

  private var recordedCommands: Vector[CommandSpec] = Vector.empty

  def commands: Vector[CommandSpec] = recordedCommands

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    recordedCommands = recordedCommands :+ spec
    if spec.argv == Vector("sudo", "-n", "true") then
      Left(CommandExecutionError(spec, "sudo password required", Some(1)))
    else
      Left(CommandExecutionError(
        spec,
        s"authentication failed with $password",
        Some(1),
        CommandOutput(s"stdout $password", s"stderr $password")
      ))

private[core] final class RecordingSudoCredentialProvider(
    result: Either[SudoCredentialError, SudoPassword]
) extends SudoCredentialProvider:

  private var recordedRequests: Vector[SudoCredentialRequest] = Vector.empty

  def requests: Vector[SudoCredentialRequest] = recordedRequests

  def requestSudoPassword(
      request: SudoCredentialRequest
  ): Either[SudoCredentialError, SudoPassword] =
    recordedRequests = recordedRequests :+ request
    result

private[core] final class ConcurrentTrackingSudoCredentialProvider extends SudoCredentialProvider:

  private val active   = AtomicInteger(0)
  private val peak     = AtomicInteger(0)
  private val requests = ConcurrentLinkedQueue[String]()

  def maxInFlight: Int = peak.get()

  def toolNames: Vector[String] = requests.iterator().asScala.toVector

  def requestSudoPassword(
      request: SudoCredentialRequest
  ): Either[SudoCredentialError, SudoPassword] =
    val _       = requests.add(request.toolName.value)
    val current = active.incrementAndGet()
    val _       = peak.updateAndGet(previous => math.max(previous, current))
    try
      Thread.sleep(50)
      Right(SudoPassword.fromString("secret"))
    finally
      val _ = active.decrementAndGet()

private[core] final class PasswordPromptCommandExecutor extends CommandExecutor:

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    if spec.argv == Vector("sudo", "-n", "true") then
      Left(CommandExecutionError(spec, "sudo password required", Some(1)))
    else Right(())

private[core] class StubInstallFileSystem extends InstallFileSystem:

  override def stageDirectBinaryFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      executablePath: String,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    Left(InstallFileSystemError.StagingFailed("stub: stageDirectBinaryFromFile not implemented"))

  override def stageArchiveFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      archive: ResolvedArchive,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    Left(InstallFileSystemError.StagingFailed("stub: stageArchiveFromFile not implemented"))

  override def isRegularFile(path: Path): Boolean = false

  override def isDirectory(path: Path): Boolean = false

  override def isSymbolicLink(path: Path): Boolean = false

  override def existsNonSymlink(path: Path): Boolean = false

  override def symlinkTarget(path: Path): Option[Path] = None

  override def posixPermissions(path: Path): Option[Set[PosixFilePermission]] = None

  override def createLocalSymlink(
      installRoot: Path,
      path: Path,
      target: Path
  ): Either[String, Unit] = Right(())

  override def applyExecutableModes(
      stagedInstall: StagedInstall,
      executables: Vector[ExecutableModeRequest]
  ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] = Right(())

  override def replaceInstall(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    Left(InstallFileSystemError.ReplacementFailed("stub: replaceInstall not implemented"))

  override def discardStaged(stagedInstall: StagedInstall): Unit = ()

  override def writeInstalledMetadata(
      stagedInstall: StagedInstall,
      version: String,
      artifactSha256: Sha256Digest,
      installSpecSha256: Sha256Digest
  ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] =
    Right(InstalledMetadata(version, artifactSha256, Vector.empty, Some(installSpecSha256)))

  override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] = None

  override def readInstalledVersion(installDir: Path): Option[String] = None

  override def verifyInstalledChecksums(
      installDir: Path,
      metadata: InstalledMetadata
  ): Boolean = false

  override def hasInstalledMetadata(installDir: Path): Boolean = false

private[core] final class RecordingInstallFileSystem(
    stageFailure: Option[String] = None,
    modeFailure: Option[String] = None,
    stagedFiles: Vector[String] = Vector("bin/alpha"),
    discardFailure: Option[RuntimeException] = None,
    createTempDir: String => Path = DetachedTempDirectories.create
) extends InstallFileSystem:

  // Modes are keyed by stage rather than held in one shared var: installs prepared in parallel
  // interleave applyExecutableModes and replaceInstall across tools, so a single slot both races
  // and silently hands one tool's modes to another's replacement.
  private val modes          = ConcurrentHashMap[StagedInstall, Vector[ExecutableModeRequest]]()
  private val stagedDirs     = ConcurrentHashMap.newKeySet[Path]()
  private val installedFiles = ConcurrentHashMap.newKeySet[Path]()
  private val replacements   = AtomicInteger(0)
  private val discards       = AtomicInteger(0)

  def recordedModes: Vector[ExecutableModeRequest] = modes.values().asScala.toVector.flatten

  def replaceCalls: Int = replacements.get()

  def discardCalls: Int = discards.get()

  def stageDirectBinaryFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      executablePath: String,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] = stageFailure match
    case Some(message) => Left(InstallFileSystemError.StagingFailed(message))
    case None          => stageSuccess(installDir)

  def stageArchiveFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      archive: ResolvedArchive,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] = stageFailure match
    case Some(message) => Left(InstallFileSystemError.StagingFailed(message))
    case None          => stageSuccess(installDir)

  override def isRegularFile(path: Path): Boolean =
    val normalized = path.toAbsolutePath.normalize()
    installedFiles.contains(normalized) ||
    (stagedDirs.asScala.exists(normalized.startsWith) &&
      Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS))

  override def isDirectory(path: Path): Boolean = false

  override def isSymbolicLink(path: Path): Boolean = false

  override def existsNonSymlink(path: Path): Boolean = false

  override def symlinkTarget(path: Path): Option[Path] = None

  override def posixPermissions(path: Path): Option[Set[PosixFilePermission]] = None

  override def createLocalSymlink(
      installRoot: Path,
      path: Path,
      target: Path
  ): Either[String, Unit] = Right(())

  def applyExecutableModes(
      stagedInstall: StagedInstall,
      executables: Vector[ExecutableModeRequest]
  ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] =
    val _ = modes.put(stagedInstall, executables)
    modeFailure match
      case Some(message) =>
        val first = executables.head
        Left(
          InstallFileSystemError.ModeApplicationFailed(
            first.path,
            first.mode.octal,
            message
          )
        )
      case None => Right(())

  def replaceInstall(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    val _           = replacements.incrementAndGet()
    val installRoot = stagedInstall.installDir.toAbsolutePath.normalize()
    modes.getOrDefault(stagedInstall, Vector.empty).foreach: mode =>
      val _ = installedFiles.add(installRoot.resolve(mode.path).normalize())
    Right(())

  def discardStaged(stagedInstall: StagedInstall): Unit =
    val _ = discards.incrementAndGet()
    val _ = stagedDirs.remove(stagedInstall.stagingDir.toAbsolutePath.normalize())
    discardFailure.foreach(throw _)

  override def writeInstalledMetadata(
      stagedInstall: StagedInstall,
      version: String,
      artifactSha256: Sha256Digest,
      installSpecSha256: Sha256Digest
  ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] =
    Right(InstalledMetadata(version, artifactSha256, Vector.empty, Some(installSpecSha256)))

  override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] = None

  override def readInstalledVersion(installDir: Path): Option[String] = None

  override def verifyInstalledChecksums(
      installDir: Path,
      metadata: InstalledMetadata
  ): Boolean = false

  override def hasInstalledMetadata(installDir: Path): Boolean = false

  private def stageSuccess(
      installDir: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    try
      val stagingDir = createTempDir("recording-stage").toAbsolutePath.normalize()
      val _          = stagedDirs.add(stagingDir)
      stagedFiles.foreach: file =>
        val target = stagingDir.resolve(file)
        Files.createDirectories(target.getParent)
        Files.writeString(target, "staged")
      Right(StagedInstall(stagingDir, installDir))
    catch
      case error: Exception => Left(InstallFileSystemError.StagingFailed(error.getMessage))
