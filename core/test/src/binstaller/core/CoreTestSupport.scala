package binstaller.core

import binstaller.config.ConfigModule
import binstaller.config.ArchiveExtract
import binstaller.config.ArchiveSpec
import binstaller.config.ArchiveType
import binstaller.config.ExtractMapping
import binstaller.config.Sha256Digest
import binstaller.config.ValidationError
import binstaller.config.SymlinkPrivilege
import utest.*

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

private[core] trait CoreTestSupport
    extends TestSuite
    with CoreTestPrimitives
    with ArchiveByteFixtures
    with ManifestYamlFixtures
    with ServiceFactories
    with InstallResultAssertions:

  private val tempDirectories = TempDirectoryScope()

  /** Create a temp directory named `binstaller-<name>-…`, deleted when the suite finishes. */
  protected def tempDirectory(name: String): Path = tempDirectories.create(name)

  override def utestAfterAll(): Unit = tempDirectories.deleteAll()

  protected def resolve(
      yaml: String,
      httpTextClient: HttpTextClient = FakeHttpTextClient("")
  ): ResolvedPlan =
    val profile = ConfigModule.loadString(yaml) match
      case Right(value) => value
      case Left(error)  => abort(s"expected valid config, got $error")

    PlanResolver.resolve(profile, testResolutionOptions, httpTextClient) match
      case Right(plan)                                     => plan
      case Left(ResolvePlanError.ValidationFailed(errors)) =>
        abort(s"expected resolved plan, got ${errors.mkString(", ")}")

  protected def resolveErrors(yaml: String): Vector[ValidationError] =
    val profile = ConfigModule.loadString(yaml) match
      case Right(value) => value
      case Left(error)  => abort(s"expected config decode success, got $error")

    PlanResolver.resolve(profile, testResolutionOptions, FakeHttpTextClient("")) match
      case Left(ResolvePlanError.ValidationFailed(errors)) => errors
      case Right(plan) => abort(s"expected resolution errors, got $plan")

  protected def resolveExampleConfig(httpTextClient: HttpTextClient): ResolvedPlan =
    val profile = ConfigModule.load(exampleConfigPath) match
      case Right(value) => value
      case Left(error)  => abort(s"expected valid example config, got $error")

    PlanResolver.resolve(profile, testResolutionOptions, httpTextClient) match
      case Right(plan)                                     => plan
      case Left(ResolvePlanError.ValidationFailed(errors)) =>
        abort(s"expected resolved example config, got ${errors.mkString(", ")}")

  protected def onlyTool(plan: ResolvedPlan): ResolvedTool = plan.tools match
    case Vector(tool) => tool
    case other        => abort(s"expected one tool, got ${other.size}")

  protected def errorAt(path: String)(error: ValidationError): Boolean = error.path == path

  protected def versionSummaryRowExists(
      lines: Vector[String],
      packageName: String,
      version: String,
      newerVersion: String
  ): Boolean = lines.exists(line =>
    line.startsWith(packageName) &&
      line.contains(version) &&
      line.endsWith(newerVersion)
  )

  protected def eventIndex(
      events: Vector[InstallerEvent],
      matches: PartialFunction[InstallerEvent, Boolean]
  ): Int =
    val index = events.indexWhere(event => matches.applyOrElse(event, (_: InstallerEvent) => false))
    if index >= 0 then index
    else abort(s"event not found in ${events.mkString(", ")}")

  protected def exampleConfigPath: Path =
    val directCandidate = sys.props
      .get("binstaller.exampleConfig")
      .filter(_.nonEmpty)
      .iterator
      .map(Path.of(_).toAbsolutePath)
    (directCandidate ++ repoRootCandidates.map(_.resolve("config.example.yaml")))
      .find(Files.exists(_))
      .getOrElse(abort("could not locate config.example.yaml"))

  protected def repoRootCandidates: Iterator[Path] =
    sys.props.get("binstaller.repoRoot").iterator.map(Path.of(_).toAbsolutePath) ++
      upwardPaths(Path.of("").toAbsolutePath)

  protected def upwardPaths(start: Path): Iterator[Path] =
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null)

  protected def directTool(
      installDir: Path,
      checksum: Option[ResolvedChecksum] = None,
      executables: Vector[ResolvedExecutable] = Vector(ResolvedExecutable("bin/alpha", None)),
      symlinks: Vector[ResolvedSymlink] = Vector.empty
  ): ResolvedTool = ResolvedTool(
    name = toolName("alpha"),
    description = None,
    version = ResolvedVersion.Concrete("1.0.0"),
    installDir = installDir.toString,
    createDirectories = Vector("bin"),
    download = ResolvedDownload(
      url = "https://example.invalid/alpha",
      filename = "alpha",
      checksum = checksum,
      archive = None
    ),
    executables = executables,
    symlinks = symlinks
  )

  /**
   * Write metadata into `dir` as apply would after installing `tool`, install-spec digest included,
   * so a probe of that same `tool` sees an install made from its spec.
   */
  protected def seedInstalledMetadata(
      dir: Path,
      tool: ResolvedTool,
      artifactSha256: Sha256Digest
  ): InstalledMetadata = NioInstalledMetadataStore.writeToStagingDir(
    dir,
    ResolvedVersion.render(tool.version),
    artifactSha256,
    InstallSpecFingerprint.of(tool)
  ) match
    case Right(metadata) => metadata
    case Left(error)     => abort(s"expected metadata write to succeed, got $error")

  // Rewrites `.binstaller-checksum` the way binstaller wrote it before it recorded the install-spec
  // digest, so a test can stand in for an install made by an older release.
  protected def rewriteAsLegacyMetadata(installDir: Path): Unit =
    val current = NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected metadata"))
    val _       = Files.writeString(
      installDir.resolve(InstalledMetadata.checksumFileName),
      InstalledMetadata.renderChecksumFile(current.artifactSha256, current.fileChecksums)
    )

  protected def sudoSymlinkTool(installDir: Path): ResolvedTool = directTool(
    installDir,
    symlinks = Vector(
      ResolvedSymlink("/usr/local/bin/alpha", "bin/alpha", SymlinkPrivilege.Sudo)
    )
  )

  /**
   * Install one archive-backed tool whose artifact is exactly `bytes`. Collapses the download
   * client, the file system and the resolved tool into one call; the defaults describe the archive
   * these tests keep reaching for — a tar.gz whose "pkg/alpha" member lands at "bin/alpha" — so a
   * test states only what it varies. The command executor stays a parameter so a test that asserts
   * extraction never shelled out still owns the executor it inspects.
   */
  protected def installArchive(
      installDir: Path,
      bytes: Array[Byte],
      archiveType: ArchiveType = ArchiveType.TarGz,
      files: Vector[(String, String)] = Vector("pkg/alpha" -> "bin/alpha"),
      directories: Vector[(String, String)] = Vector.empty,
      executable: String = "bin/alpha",
      checksum: Option[ResolvedChecksum] = None,
      commandExecutor: CommandExecutor = CommandExecutor.process
  ): Either[ToolInstallError, TerminalToolResult.Completed] = DirectBinaryInstaller(
    FakeBinaryDownloadClient.success(bytes),
    InstallFileSystem.nio,
    commandExecutor
  ).installTool(archiveTool(installDir, archiveType, files, directories, executable, checksum))

  protected def archiveTool(
      installDir: Path,
      archiveType: ArchiveType,
      files: Vector[(String, String)] = Vector.empty,
      directories: Vector[(String, String)] = Vector.empty,
      executable: String = "bin/alpha",
      checksum: Option[ResolvedChecksum] = None
  ): ResolvedTool = ResolvedTool(
    name = toolName("alpha"),
    description = None,
    version = ResolvedVersion.Concrete("1.0.0"),
    installDir = installDir.toString,
    createDirectories = Vector.empty,
    download = ResolvedDownload(
      url = "https://example.invalid/alpha-archive",
      filename = "alpha-archive",
      checksum = checksum,
      archive = Some(
        ResolvedArchive(
          ArchiveSpec(
            archiveType,
            ArchiveExtract(
              files.map((from, to) => ExtractMapping(from, to)),
              directories.map((from, to) => ExtractMapping(from, to))
            )
          ),
          files.map((from, to) => ResolvedExtractMapping(from, to)),
          directories.map((from, to) => ResolvedExtractMapping(from, to))
        )
      )
    ),
    executables = Vector(ResolvedExecutable(executable, None)),
    symlinks = Vector.empty
  )

  protected val exampleToolNames: Vector[String] = Vector(
    "yazi",
    "zig",
    "minikube",
    "xplr",
    "kind",
    "zellij",
    "helm",
    "kubectl",
    "kustomize",
    "neovide",
    "neovim",
    "lazygit",
    "jujutsu",
    "dotbot",
    "nerd-font-installer"
  )

  // Root ignores file permissions and umask 077 hides a mode difference, so some checks cannot run
  // there. Printing that keeps a green run from claiming a check it did not make.
  protected def notVerified(test: String, reason: String): Unit =
    println(s"not verified: $test: $reason")

  protected def backupsOf(installDir: Path): Vector[Path] =
    Using.resource(Files.list(installDir.getParent)): stream =>
      stream.iterator().asScala
        .filter(_.getFileName.toString.startsWith(s".${installDir.getFileName}.backup-"))
        .toVector

  protected def eventually(timeout: Duration)(condition: => Boolean): Boolean =
    val deadline = System.nanoTime() + timeout.toNanos
    while !condition && System.nanoTime() < deadline do Thread.sleep(10L)
    condition

  protected def processIsDead(pid: Long): Boolean = eventually(Duration.ofSeconds(2)):
    ProcessHandle.of(pid).map(handle => !handle.isAlive).orElse(true)

  protected def destroyRecordedPid(pidFile: Path): Unit =
    val _ = Try:
      if Files.exists(pidFile) then
        Files.readString(pidFile).trim.toLongOption.filter(_ > 0L).foreach: pid =>
          ProcessHandle.of(pid).ifPresent: handle =>
            Using.resource(handle.descendants()): stream =>
              stream.iterator().asScala.foreach: descendant =>
                val _ = descendant.destroyForcibly()
            val _ = handle.destroyForcibly()

  protected def runWorkers(
      tasks: Seq[() => Unit],
      timeout: Duration = Duration.ofSeconds(5)
  ): Unit =
    val failure   = java.util.concurrent.atomic.AtomicReference[Throwable](null)
    val timeoutMs = math.max(1L, timeout.toMillis)
    val threads   = tasks.zipWithIndex.map: (task, idx) =>
      val thread = new Thread(() => task(), s"binstaller-test-worker-$idx")
      thread.setDaemon(true)
      thread.setUncaughtExceptionHandler: (_, thrown) =>
        val _ = failure.compareAndSet(null, thrown)
      thread
    try
      threads.foreach(_.start())
      val deadlineNanos = System.nanoTime() + timeout.toNanos
      threads.foreach: thread =>
        val remainingNanos = deadlineNanos - System.nanoTime()
        if thread.isAlive && remainingNanos > 0L then
          thread.join(math.max(1L, (remainingNanos + 999_999L) / 1_000_000L))
      Option(failure.get()).foreach(throw _)
      assert(threads.forall(!_.isAlive))
    finally
      threads.foreach: thread =>
        if thread.isAlive then
          thread.interrupt()
          thread.join(timeoutMs)

  protected def assertInterruptedOnWorker(
      timeout: Duration = Duration.ofSeconds(5)
  )(action: => Unit): Unit =
    val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
    runWorkers(
      Seq(() =>
        Thread.currentThread().interrupt()
        try action
        catch case _: InterruptedException => interrupted.set(true)
      ),
      timeout
    )
    assert(interrupted.get())

/**
 * Per-suite temp directory tracker so concurrently running suites only delete their own paths.
 *
 * Drains the queue with `poll()` instead of `forEach` + `clear` so paths added concurrently are
 * never dropped without being deleted.
 */
private[core] final class TempDirectoryScope:

  private val created = java.util.concurrent.ConcurrentLinkedQueue[Path]()

  def create(name: String): Path =
    val directory = Files.createTempDirectory(s"binstaller-$name-")
    val _         = created.add(directory)
    directory

  def deleteAll(): Unit = Iterator.continually(created.poll()).takeWhile(_ != null).foreach: path =>
    val _ = SafePaths.deleteRecursively(path)

/**
 * Fallback temp directory tracker for fixtures created outside a suite's lifecycle.
 *
 * Cleans up on JVM shutdown rather than during an unrelated suite's `utestAfterAll`.
 */
private[core] object DetachedTempDirectories:

  private val scope = TempDirectoryScope()
  private val _     = Runtime.getRuntime.addShutdownHook(Thread(() => scope.deleteAll()))

  def create(name: String): Path = scope.create(name)
