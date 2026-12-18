package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.ExecutableMode
import binstaller.config.ArchiveType
import binstaller.config.SymlinkPrivilege
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import ox.forkCancellable
import ox.unsupervised
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Installing a resolved plan: staging, replacement, failure handling and parallelism. */
object DirectInstallTest extends TestSuite with CoreTestSupport:

  val tests: Tests = Tests:
    test("direct binary install writes download bytes to first executable path"):
      val tempRoot   = tempDirectory("core-direct")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes),
        InstallFileSystem.nio
      )

      val result = installer.installTool(directTool(installDir))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "alpha-binary")

    test("sha256 mismatch fails before replacing an existing install"):
      val tempRoot     = tempDirectory("core-checksum")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val tool = directTool(
        installDir,
        checksum = Some(ResolvedChecksum(
          ChecksumAlgorithm.Sha256,
          digest("0" * 64),
          ResolvedChecksumSource.Configured
        ))
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("replacement".getBytes),
        InstallFileSystem.nio
      )

      val result = installer.installTool(tool)

      assert(result.isLeft)
      assert(result.left.exists(_.isInstanceOf[ToolInstallError.ChecksumMismatch]))
      assert(Files.readString(existingFile) == "existing")

    test("executable modes use four-digit octal strings and default to 0755"):
      val tempRoot   = tempDirectory("core-modes")
      val installDir = tempRoot.resolve("alpha")
      val fileSystem = RecordingInstallFileSystem(
        stagedFiles = Vector("bin/alpha", "bin/helper"),
        createTempDir = tempDirectory
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha".getBytes),
        fileSystem
      )
      val tool = directTool(
        installDir,
        executables = Vector(
          ResolvedExecutable("bin/alpha", ExecutableMode.fromString("0700").toOption),
          ResolvedExecutable("bin/helper", None)
        )
      )

      val result = installer.installTool(tool)

      assertInstallSuccess(result, installDir.toString)
      assert(fileSystem.recordedModes.map(request => request.path -> request.mode.octal) ==
        Vector("bin/alpha" -> "0700", "bin/helper" -> "0755"))
      assert(fileSystem.recordedModes.map(_.mode.numeric) == Vector(448, 493))

    test("recursive delete reports an unlistable directory as residue instead of throwing"):
      val root   = tempDirectory("core-unlistable")
      val locked = Files.createDirectory(root.resolve("locked"))
      val _      = Files.createFile(locked.resolve("child"))
      assert(locked.toFile.setReadable(false))
      // Asked before the delete, which removes the directory when it can list it.
      val unlistable = !Files.isReadable(locked)

      try
        val residue = SafePaths.deleteRecursively(root)
        if unlistable then assert(residue.nonEmpty)
        else
          notVerified(
            "recursive delete reports an unlistable directory as residue",
            "a privileged user can list any directory"
          )
      finally
        val _ = locked.toFile.setReadable(true)

    test("download failure preserves existing install and returns a typed error"):
      val tempRoot     = tempDirectory("core-download")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.failure("network unavailable"),
        InstallFileSystem.nio
      )

      val result = installer.installTool(directTool(installDir))

      assert(result ==
        Left(
          ToolInstallError.DownloadFailed(
            toolName("alpha"),
            "https://example.invalid/alpha",
            "network unavailable"
          )
        ))
      assert(Files.readString(existingFile) == "existing")

    test("staging failure preserves existing install and does not replace"):
      val tempRoot     = tempDirectory("core-staging")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val fileSystem = RecordingInstallFileSystem(
        stageFailure = Some("disk full"),
        createTempDir = tempDirectory
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("replacement".getBytes),
        fileSystem
      )

      val result = installer.installTool(directTool(installDir))

      assert(result == Left(ToolInstallError.StagingFailed(toolName("alpha"), "disk full")))
      assert(fileSystem.replaceCalls == 0)
      assert(Files.readString(existingFile) == "existing")

    test("mode application failure preserves existing install and does not replace"):
      val tempRoot     = tempDirectory("core-mode")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val fileSystem = RecordingInstallFileSystem(
        modeFailure = Some("permission denied"),
        createTempDir = tempDirectory
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("replacement".getBytes),
        fileSystem
      )

      val result = installer.installTool(directTool(installDir))

      assert(result ==
        Left(
          ToolInstallError.ModeApplicationFailed(
            toolName("alpha"),
            "bin/alpha",
            "0755",
            "permission denied"
          )
        ))
      assert(fileSystem.replaceCalls == 0)
      assert(Files.readString(existingFile) == "existing")

    test("mode application failure survives a throwing staged cleanup"):
      val tempRoot   = tempDirectory("core-mode-cleanup")
      val installDir = tempRoot.resolve("alpha")
      val fileSystem = RecordingInstallFileSystem(
        modeFailure = Some("permission denied"),
        discardFailure = Some(IllegalStateException("discard failed")),
        createTempDir = tempDirectory
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("replacement".getBytes),
        fileSystem
      )

      val result = installer.installTool(directTool(installDir))

      assert(result ==
        Left(
          ToolInstallError.ModeApplicationFailed(
            toolName("alpha"),
            "bin/alpha",
            "0755",
            "permission denied"
          )
        ))
      assert(fileSystem.discardCalls >= 1)

    test("apply renders expected executor failures without throwing"):
      val tempRoot = tempDirectory("core-cli-error")
      val config   = tempRoot.resolve("profile.yaml")
      Files.writeString(config, directBinaryYaml(tempRoot.resolve("alpha")))
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("network unavailable"),
          InstallFileSystem.nio
        )
      )

      val result = service.apply(
        InstallerOptions(
          configPath = config.toString,
          statePath = None,
          resetState = ResetState.Disabled,
          verboseOutput = VerboseOutput.Disabled
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("failed alpha: download:")))
      assert(result.lines.exists(_.contains("network unavailable")))
      assert(!result.lines.exists(_.contains("Exception")))
      assert(!result.lines.exists(_.contains("at binstaller.")))

    test("apply installs a resolved plan"):
      val tempRoot   = tempDirectory("core-confirm")
      val installDir = tempRoot.resolve("alpha")
      val config     = writeConfig(tempRoot, directBinaryYaml(installDir))
      val service    = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.apply(applyOptions(config))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(Files.exists(installDir.resolve("bin/alpha")))

    test("continueOnError false stops apply after the first failed tool"):
      val tempRoot = tempDirectory("core-stop-on-error")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "stop.state.json"))
      val service  = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Left("network unavailable"),
          "https://example.invalid/beta"  -> Right("beta".getBytes(StandardCharsets.UTF_8))
        ))
      )

      val result = service.apply(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.startsWith("failed alpha: download:")))
      assert(!result.lines.exists(_.contains("installed beta")))
      assert(!Files.exists(tempRoot.resolve("apps/beta")))
      assert(!hasStagedInstall(tempRoot, "beta"))

    test("continueOnError true continues apply after failed tools"):
      val tempRoot = tempDirectory("core-continue-on-error")
      val config   = writeConfig(
        tempRoot,
        twoToolYaml(tempRoot, "continue.state.json", continueOnError = true)
      )
      val service = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Left("network unavailable"),
          "https://example.invalid/beta"  -> Right("beta".getBytes(StandardCharsets.UTF_8))
        ))
      )

      val result = service.apply(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.startsWith("failed alpha: download:")))
      assert(result.lines.exists(_.contains("installed beta")))
      assert(Files.isRegularFile(tempRoot.resolve("apps/beta/bin/beta")))

    test("apply downloads and stages tools concurrently up to configured parallelism"):
      val tempRoot = tempDirectory("core-parallel-downloads")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "parallel.state.json"))
      val client   = ConcurrentTrackingDownloadClient(
        Vector("https://example.invalid/alpha", "https://example.invalid/beta")
      )
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(client, InstallFileSystem.nio),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val result = service.apply(applyOptions(config).copy(applyParallelism = parallelism(2)))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(client.maxInFlight >= 2)
      assert(Files.isRegularFile(tempRoot.resolve("apps/alpha/bin/alpha")))
      assert(Files.isRegularFile(tempRoot.resolve("apps/beta/bin/beta")))

    test("service honors apply parallelism of one"):
      val tempRoot = tempDirectory("core-serial-downloads")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "serial.state.json"))
      val client   = ParallelismProbeDownloadClient()
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(client, InstallFileSystem.nio),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val result = service.apply(applyOptions(config).copy(applyParallelism = parallelism(1)))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(client.maxInFlight == 1)

    test("a member covered by both a file and a directory mapping extracts to both targets"):
      // Regression guard: the single-pass extractor must mark the directory prefix matched even
      // when a file mapping claims the member first, or finish() falsely reports "directory not
      // found"; and the member must land at both mapped targets, as the two-pass planner produced.
      val tempRoot   = tempDirectory("core-overlap")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarGzArchive(Vector("pkg/tool" -> "tool-bytes"))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/tool" -> "bin/alpha"),
        directories = Vector("pkg" -> "share")
      ))

      assert(result.isRight)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "tool-bytes")
      assert(Files.readString(installDir.resolve("share/tool")) == "tool-bytes")

    test("observer failure during staged verification does not fail the install"):
      val tempRoot                         = tempDirectory("core-stage-observer")
      val installDir                       = tempRoot.resolve("alpha")
      val failed                           = AtomicBoolean(false)
      val observer: InstallerEventObserver = event =>
        event match
          case InstallerEvent.ToolPhaseChanged(_, InstallerPhase.VerifyingExecutables, _)
              if failed.compareAndSet(false, true) => throw IllegalStateException("observer failed")
          case _ => ()
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        Vector(directTool(installDir)),
        SensitiveValueRedactions.empty
      )

      val result = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = plan.policy,
          redactions = plan.redactions,
          eventContext = InstallerEventContext.start(observer)
        )
      )

      // Reporting must never fail the operation it reports on.
      assert(failed.get())
      assert(result.status == InstallerRunStatus.Succeeded)
      assert(Files.isRegularFile(installDir.resolve("bin/alpha")))
      assert(!hasStagedInstall(tempRoot, "alpha"))

    test("observer failure before replacement does not fail prepared installs"):
      val tempRoot = tempDirectory("core-stage-batch")
      val alpha    = directTool(tempRoot.resolve("alpha"))
      val beta     = alpha.copy(
        name = toolName("beta"),
        installDir = tempRoot.resolve("beta").toString,
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val observer: InstallerEventObserver = event =>
        event match
          case InstallerEvent.ToolPhaseChanged(_, InstallerPhase.ReplacingInstall, _) =>
            throw IllegalStateException("observer failed before replacement")
          case _ => ()
      val installer = DirectBinaryInstaller(
        RoutingBinaryDownloadClient.success,
        InstallFileSystem.nio
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        Vector(alpha, beta),
        SensitiveValueRedactions.empty
      )

      val result = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = plan.policy,
          redactions = plan.redactions,
          eventContext = InstallerEventContext.start(observer),
          applyParallelism = parallelism(2)
        )
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(Files.isRegularFile(tempRoot.resolve("alpha/bin/alpha")))
      assert(Files.isRegularFile(tempRoot.resolve("beta/bin/beta")))
      assert(!hasStagedInstall(tempRoot, "alpha"))
      assert(!hasStagedInstall(tempRoot, "beta"))

    test("stage cleanup attempts every stage after a replacement observer failure"):
      val tempRoot = tempDirectory("core-stage-cleanup-errors")
      val alpha    = directTool(tempRoot.resolve("alpha"))
      val beta     = alpha.copy(
        name = toolName("beta"),
        installDir = tempRoot.resolve("beta").toString,
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta")
      )
      val fileSystem = RecordingInstallFileSystem(
        discardFailure = Some(IllegalStateException("discard failed")),
        createTempDir = tempDirectory
      )
      val observer: InstallerEventObserver = event =>
        event match
          case InstallerEvent.ToolPhaseChanged(_, InstallerPhase.ReplacingInstall, _) =>
            throw IllegalArgumentException("replacement observer failed")
          case _ => ()
      val installer = DirectBinaryInstaller(RoutingBinaryDownloadClient.success, fileSystem)
      val plan      = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        Vector(alpha, beta),
        SensitiveValueRedactions.empty
      )

      val result = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = plan.policy,
          redactions = plan.redactions,
          eventContext = InstallerEventContext.start(observer),
          applyParallelism = parallelism(2)
        )
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(fileSystem.discardCalls >= 2)

    test("cancelling parallel preparation discards ready stages and preserves existing installs"):
      val tempRoot = tempDirectory("core-stage-cancel")
      val artifact = tempRoot.resolve("download.artifact")
      val alpha    = directTool(tempRoot.resolve("alpha"))
      val beta     = alpha.copy(
        name = toolName("beta"),
        installDir = tempRoot.resolve("beta").toString,
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      Vector(alpha, beta).foreach: tool =>
        val executable = Path.of(tool.installDir).resolve(tool.executables.head.path)
        Files.createDirectories(executable.getParent)
        Files.writeString(executable, "existing")
        ()
      val alphaStarted = CountDownLatch(1)
      val client       = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          if url == beta.download.url then
            Files.writeString(artifact, "replacement")
            Right(BinaryDownloadArtifact(
              artifact,
              UrlProvenance.direct(url),
              digest(Sha256.digest("replacement".getBytes(StandardCharsets.UTF_8))),
              "replacement".length.toLong
            ))
          else
            alphaStarted.countDown()
            Thread.sleep(30_000L)
            Left(BinaryDownloadError(url, "expected cancellation"))
      val installer = DirectBinaryInstaller(client, InstallFileSystem.nio)
      val plan      = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        Vector(alpha, beta),
        SensitiveValueRedactions.empty
      )

      val cancelled = unsupervised:
        val running = forkCancellable(installer.installPlanWithContext(
          plan,
          ApplyRunContext(
            policy = plan.policy,
            redactions = plan.redactions,
            applyParallelism = parallelism(2)
          )
        ))
        assert(alphaStarted.await(2, TimeUnit.SECONDS))
        // Artifact disposal happens after beta has finished verification and mode application,
        // while beta's ready stage waits for alpha to reach the head of manifest order.
        assert(eventually(Duration.ofSeconds(2))(
          hasStagedInstall(tempRoot, "beta") && !Files.exists(artifact)
        ))
        running.cancel()

      assert(cancelled.left.exists(_.isInstanceOf[InterruptedException]))
      assert(!hasStagedInstall(tempRoot, "alpha"))
      assert(!hasStagedInstall(tempRoot, "beta"))
      assert(!Files.exists(artifact))
      assert(Files.readString(tempRoot.resolve("alpha/bin/alpha")) == "existing")
      assert(Files.readString(tempRoot.resolve("beta/bin/beta")) == "existing")

    test("process timeout promptly destroys descendants that retain process pipes"):
      val tempRoot  = tempDirectory("core-process-timeout")
      val childFile = tempRoot.resolve("child.pid")
      val executor  = CommandExecutor.processWithTimeout(Duration.ofSeconds(1))
      val startedAt = System.nanoTime()

      try
        val result = executor.run(CommandSpec(
          Vector(
            "sh",
            "-c",
            "sleep 30 & child=$!; printf '%s\\n' \"$child\" > child.pid.tmp && mv child.pid.tmp child.pid; wait"
          ),
          tempRoot,
          CommandEnvironment.baseline
        ))
        val elapsed = Duration.ofNanos(System.nanoTime() - startedAt)
        if !Files.exists(childFile) then
          abort(
            s"expected child.pid to be created before timeout (elapsed=${elapsed.toMillis}ms, result=$result)"
          )
        val childPid = Files.readString(childFile).trim.toLong

        assert(result.left.exists(_.message.contains("timed out")))
        assert(elapsed.compareTo(Duration.ofSeconds(10)) < 0)
        assert(processIsDead(childPid))
      finally destroyRecordedPid(childFile)

    test("cancelling process execution propagates interruption and destroys descendants"):
      val tempRoot  = tempDirectory("core-process-cancel")
      val childFile = tempRoot.resolve("child.pid")
      val executor  = CommandExecutor.processWithTimeout(Duration.ofSeconds(30))
      val spec      = CommandSpec(
        Vector(
          "sh",
          "-c",
          "sleep 30 & child=$!; printf '%s\\n' \"$child\" > child.pid.tmp && mv child.pid.tmp child.pid; wait"
        ),
        tempRoot,
        CommandEnvironment.baseline
      )
      try
        var cancelStartedAt = 0L
        val cancelled       = unsupervised:
          val running = forkCancellable(executor.run(spec))
          assert(eventually(Duration.ofSeconds(5))(Files.exists(childFile)))
          cancelStartedAt = System.nanoTime()
          running.cancel()
        val elapsed  = Duration.ofNanos(System.nanoTime() - cancelStartedAt)
        val childPid = Files.readString(childFile).trim.toLong

        assert(cancelled.left.exists(_.isInstanceOf[InterruptedException]))
        assert(elapsed.compareTo(Duration.ofSeconds(10)) < 0)
        assert(processIsDead(childPid))
      finally destroyRecordedPid(childFile)

    test("process command executor captures stdout and stderr on failure"):
      val tempRoot = tempDirectory("core-process-output")
      val executor = CommandExecutor.processWithTimeout(Duration.ofSeconds(5))

      val result = executor.run(CommandSpec(
        Vector("sh", "-c", "printf 'stdout-line\\n'; printf 'stderr-line\\n' >&2; exit 7"),
        tempRoot,
        CommandEnvironment.baseline
      ))

      result match
        case Left(error) =>
          assert(error.exitCode.contains(7))
          assert(error.output.stdout.contains("stdout-line"))
          assert(error.output.stderr.contains("stderr-line"))
        case Right(()) => abort("expected command failure")

    test(
      "process command executor bounds oversized output at 64 KiB without pipe deadlock and omits earlier lines in failure details"
    ):
      val tempRoot = tempDirectory("core-process-output-bounded")
      val executor = CommandExecutor.processWithTimeout(Duration.ofSeconds(10))
      val pad      = "x" * 680
      // 200 lines * ~700 bytes ≈ 140 KiB per stream (> 64 KiB capture cap and Linux pipe buffer).
      val script = s"""i=1
                      |while [ "$$i" -le 200 ]; do
                      |  printf 'out-%03d-$pad\\n' "$$i"
                      |  printf 'err-%03d-$pad\\n' "$$i" >&2
                      |  i=$$((i + 1))
                      |done
                      |exit 9
                      |""".stripMargin

      val start  = System.nanoTime()
      val result = executor.run(CommandSpec(
        Vector("/bin/sh", "-c", script),
        tempRoot,
        CommandEnvironment.baseline
      ))
      val elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0

      val truncationSuffix = "\n... output truncated after 65536 bytes ..."
      result match
        case Left(error) =>
          assert(elapsedSeconds < 5.0)
          assert(error.exitCode.contains(9))
          assert(error.output.stdout.endsWith(truncationSuffix))
          assert(error.output.stderr.endsWith(truncationSuffix))
          val stdoutBody = error.output.stdout.stripSuffix(truncationSuffix)
          val stderrBody = error.output.stderr.stripSuffix(truncationSuffix)
          assert(stdoutBody.getBytes(StandardCharsets.UTF_8).length == 65536)
          assert(stderrBody.getBytes(StandardCharsets.UTF_8).length == 65536)

          val rendered       = CommandFailureDetails.render(error)
          val renderedLines  = rendered.linesIterator.toVector
          val stdoutRendered = renderedLines.filter(_.startsWith("  stdout: "))
          val stderrRendered = renderedLines.filter(_.startsWith("  stderr: "))
          assert(stdoutRendered.head.startsWith("  stdout: ... omitted "))
          assert(stdoutRendered.head.endsWith(" earlier line(s)"))
          assert(stdoutRendered.size == 41)
          assert(stderrRendered.head.startsWith("  stderr: ... omitted "))
          assert(stderrRendered.head.endsWith(" earlier line(s)"))
          assert(stderrRendered.size == 41)
        case Right(()) => abort("expected command failure")

    test("apply output omits redirected download provenance while state records it"):
      val tempRoot   = tempDirectory("core-download-redirect-state")
      val config     = writeConfig(tempRoot, directBinaryYaml(tempRoot.resolve("alpha")))
      val stateStore = RecordingApplyStateStore(ApplyStateStore.nio(tempRoot))
      val download   = UrlProvenance(
        "https://example.invalid/alpha",
        "https://cdn.example.invalid/alpha",
        Vector(UrlRedirectHop(
          "https://example.invalid/alpha",
          "https://cdn.example.invalid/alpha",
          302
        ))
      )
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RedirectingBinaryDownloadClient(download), InstallFileSystem.nio),
        stateStore = stateStore
      )

      val result = service.apply(applyOptions(config).copy(statePath = Some("redirect.state.json")))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(!result.lines.exists(_.startsWith("download initial url:")))
      assert(!result.lines.exists(_.startsWith("download final url:")))
      assert(!result.lines.exists(_.startsWith("download redirects:")))
      assert(stateStore.savedStates.last.tools.head.download.contains(download))

    test("apply output omits sensitive redirected URLs"):
      val tempRoot = tempDirectory("core-redirect-redact")
      val appsDir  = tempRoot.resolve("apps")
      val secret   = "secret-token-value"
      val download = UrlProvenance(
        "https://example.invalid/alpha",
        s"https://cdn.example.invalid/$secret/alpha",
        Vector(UrlRedirectHop(
          "https://example.invalid/alpha",
          s"https://cdn.example.invalid/$secret/alpha",
          302
        ))
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(appsDir.toString),
        Vector(directTool(appsDir.resolve("alpha"))),
        SensitiveValueRedactions(Vector(secret))
      )
      val installer = DirectBinaryInstaller(
        RedirectingBinaryDownloadClient(download),
        RecordingInstallFileSystem(stagedFiles = Vector("bin/alpha"), createTempDir = tempDirectory)
      )

      val result = installer.installPlan(plan)
      val output = result.lines.mkString("\n")

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(!output.contains(secret))
      assert(!output.contains("download final url:"))
      assert(!output.contains("download redirects:"))

    test("failed replacement restores previous install directory"):
      val tempRoot     = tempDirectory("core-rollback")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val missingStaging = tempRoot.resolve("missing-stage")

      val result = InstallFileSystem.nio.replaceInstall(StagedInstall(missingStaging, installDir))

      assert(result.isLeft)
      assert(Files.readString(existingFile) == "existing")
      assert(!Using.resource(Files.list(tempRoot)): stream =>
        stream.iterator().asScala.exists(_.getFileName.toString.contains(".backup-")))

    test("staging reclaims stale sibling temp dirs but not fresh ones"):
      val tempRoot    = tempDirectory("core-sweep")
      val installDir  = tempRoot.resolve("alpha")
      val staleOrphan = Files.createDirectory(tempRoot.resolve(".alpha.stage-stale"))
      Files.writeString(staleOrphan.resolve("leftover"), "x")
      val freshOrphan = Files.createDirectory(tempRoot.resolve(".alpha.backup-fresh"))
      val twoHoursAgo = java.nio.file.attribute.FileTime.fromMillis(
        System.currentTimeMillis() - java.time.Duration.ofHours(2).toMillis
      )
      val _ = Files.setLastModifiedTime(staleOrphan, twoHoursAgo)

      // The artifact lives outside tempRoot so it cannot be mistaken for one of the orphaned
      // staging siblings this test is asserting about — hence its own directory rather than a
      // bare temp file, which would otherwise be the one thing a run still left behind.
      val artifact = tempDirectory("core-sweep-artifact").resolve("alpha.bin")
      Files.writeString(artifact, "alpha")
      val staged = InstallFileSystem.nio.stageDirectBinaryFromFile(
        installDir,
        Vector.empty,
        "bin/alpha",
        artifact
      )

      assert(staged.isRight)
      assert(!Files.exists(staleOrphan))
      assert(Files.exists(freshOrphan))

    test("a backup made moments ago is not swept as stale, however old the install it holds"):
      val tempRoot   = tempDirectory("core-sweep-live-backup")
      val installDir = tempRoot.resolve("alpha")
      val keep       = Files.createDirectories(installDir.resolve("keep"))
      Files.writeString(keep.resolve("marker"), "previous")
      val artifact = tempDirectory("core-sweep-live-backup-artifact").resolve("alpha.bin")
      Files.writeString(artifact, "alpha")
      def stage() = InstallFileSystem.nio.stageDirectBinaryFromFile(
        installDir,
        Vector.empty,
        "bin/alpha",
        artifact
      )
      // A backup is only observable while its cleanup fails, and a read-only directory arranges
      // that: nothing inside it can be unlinked. This is the state a crash between the two renames
      // leaves behind. A privileged user unlinks it anyway, which leaves nothing to observe.
      assert(keep.toFile.setWritable(false))
      try
        val cleanupBlocked = !Files.isWritable(keep)
        val twoHoursAgo    = FileTime.from(Instant.now().minus(Duration.ofHours(2)))
        val _              = Files.setLastModifiedTime(installDir, twoHoursAgo)

        val replaced = stage().flatMap(InstallFileSystem.nio.replaceInstall)
        // Writable again, so the age guard is all that stands between the sweep and the backup.
        backupsOf(installDir).foreach(_.resolve("keep").toFile.setWritable(true))
        val restaged = stage()
        restaged.foreach(InstallFileSystem.nio.discardStaged)

        assert(replaced.isRight)
        assert(restaged.isRight)
        if cleanupBlocked then assert(backupsOf(installDir).size == 1)
        else
          notVerified(
            "a backup made moments ago is not swept as stale",
            "a privileged user unlinks inside a read-only directory, so no backup is left to observe"
          )
      finally
        if Files.exists(keep, LinkOption.NOFOLLOW_LINKS) then
          val _ = keep.toFile.setWritable(true)
        backupsOf(installDir).foreach: backup =>
          val _ = backup.resolve("keep").toFile.setWritable(true)

    test("install directory gets the mode a plain mkdir would give it"):
      val tempRoot   = tempDirectory("core-install-dir-mode")
      val installDir = tempRoot.resolve("alpha")
      // Compared with a sibling mkdir instead of a fixed mode, so the umask of the machine running
      // the test cannot decide the outcome.
      val plainMkdir = Files.createDirectory(tempRoot.resolve("plain-mkdir"))
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )

      val result = installer.installTool(directTool(installDir))

      assertInstallSuccess(result, installDir.toString)
      val plainMode = Files.getPosixFilePermissions(plainMkdir)
      assert(Files.getPosixFilePermissions(installDir) == plainMode)
      if plainMode == PosixFilePermissions.fromString("rwx------") then
        notVerified(
          "install directory gets the mode a plain mkdir would give it",
          "under umask 077 a plain mkdir gets the private mode a temporary directory has anyway"
        )

    test("a failed replacement says why it failed, not only where"):
      val tempRoot       = tempDirectory("core-replace-reason")
      val missingStaging = tempRoot.resolve("missing-stage")

      val result = InstallFileSystem.nio.replaceInstall(
        StagedInstall(missingStaging, tempRoot.resolve("alpha"))
      )

      assert(result.left.exists(_.message.endsWith(s"$missingStaging: no such file")))

    test("direct install verifies expected executables"):
      val tempRoot   = tempDirectory("core-direct-missing")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )

      val result = installer.installTool(directTool(
        installDir,
        executables = Vector(
          ResolvedExecutable("bin/alpha", None),
          ResolvedExecutable("bin/missing", None)
        )
      ))

      assert(result == Left(ToolInstallError.MissingExecutable(toolName("alpha"), "bin/missing")))
      assert(!hasStagedInstall(tempRoot, "alpha"))

    test("apply refuses a symlink that is its own target and keeps the installed executable"):
      val installDir = tempDirectory("core-symlink-self").resolve("alpha")
      val executable = installDir.resolve("bin/alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )

      val result = installer.installTool(directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("bin/alpha", "bin/alpha", SymlinkPrivilege.User))
      ))

      assert(result == Left(ToolInstallError.SymlinkFailed(
        toolName("alpha"),
        "bin/alpha",
        "bin/alpha",
        "symlink path must not equal its target"
      )))
      assert(Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS))
      assert(Files.readString(executable) == "alpha")

    test("apply failures end with an actionable suggestion line"):
      // Plan-time strict-policy errors always carry a suggestion; apply-time errors carried one in
      // exactly one of eleven cases, so the failures a user is most likely to hit were the least
      // actionable.
      val rendered = ToolInstallError.render(
        ToolInstallError.MissingExecutable(toolName("alpha"), "bin/alpha"),
        SensitiveValueRedactions.empty
      )

      assert(rendered.contains("verify executable: missing bin/alpha"))
      assert(rendered.contains("suggestion: check spec.plan[].spec.executables[].path"))

    test("SafePaths.deleteRecursively deletes dangling symlinks and cleans readable siblings"):
      val root    = tempDirectory("core-delete-dangling")
      val missing = root.resolve("does-not-exist")
      val link    = root.resolve("dangling-link")
      Files.createSymbolicLink(link, missing)
      assert(SafePaths.deleteRecursively(link).isEmpty)
      assert(!Files.exists(link, LinkOption.NOFOLLOW_LINKS))

      val tree    = Files.createDirectory(root.resolve("tree"))
      val sibling = Files.writeString(tree.resolve("sibling.txt"), "ok")
      val locked  = Files.createDirectory(tree.resolve("locked"))
      val _       = Files.createFile(locked.resolve("hidden"))
      assert(locked.toFile.setReadable(false))
      val unlistable = !Files.isReadable(locked)
      try
        val residue = SafePaths.deleteRecursively(tree)
        if unlistable then
          assert(residue.nonEmpty)
          assert(!Files.exists(sibling))
        else notVerified("deleteRecursively partial cleanup", "privileged user can list any dir")
      finally
        val _ = locked.toFile.setReadable(true)

    test("NioInstallFileSystem.applyExecutableModes rejects root '.', NUL paths, and symlinks"):
      val tempRoot   = tempDirectory("core-mode-guards")
      val stagingDir = Files.createDirectory(tempRoot.resolve("stage"))
      val installDir = tempRoot.resolve("install")
      val binDir     = Files.createDirectory(stagingDir.resolve("bin"))
      val realFile   = Files.writeString(binDir.resolve("real"), "bin")
      val symExec    = binDir.resolve("sym")
      Files.createSymbolicLink(symExec, realFile)

      val staged = StagedInstall(stagingDir, installDir)
      assert(NioInstallFileSystem.applyExecutableModes(
        staged,
        Vector(ExecutableModeRequest(".", ExecutableInstallMode.default))
      ).isLeft)
      assert(!Files.exists(stagingDir))

      val stagingDir2 = Files.createDirectory(tempRoot.resolve("stage2"))
      assert(NioInstallFileSystem.applyExecutableModes(
        StagedInstall(stagingDir2, installDir),
        Vector(ExecutableModeRequest("bin/bad\u0000exec", ExecutableInstallMode.default))
      ).isLeft)
      assert(!Files.exists(stagingDir2))

      val stagingDir3 = Files.createDirectory(tempRoot.resolve("stage3"))
      val binDir3     = Files.createDirectory(stagingDir3.resolve("bin"))
      val real3       = Files.writeString(binDir3.resolve("real"), "bin")
      Files.createSymbolicLink(binDir3.resolve("sym"), real3)
      assert(NioInstallFileSystem.applyExecutableModes(
        StagedInstall(stagingDir3, installDir),
        Vector(ExecutableModeRequest("bin/sym", ExecutableInstallMode.default))
      ).isLeft)
      assert(!Files.exists(stagingDir3))

    test("ProcessCommandExecutor preserves exit code/stderr on early exit with SecretLine stdin"):
      val cwd      = tempDirectory("core-cmd-epipe")
      val executor = CommandExecutor.processWithTimeout(Duration.ofSeconds(5))
      // Child exits immediately with code 7 and writes to stderr without reading stdin.
      val failResult = executor.run(CommandSpec(
        argv = Vector("/bin/sh", "-c", "echo 'early failure' >&2; exit 7"),
        cwd = cwd,
        env = CommandEnvironment.baseline,
        input = CommandInput.SecretLine(SecretText.fromString("my-secret-pass"))
      ))
      failResult match
        case Left(err) =>
          assert(err.exitCode == Some(7))
          assert(err.output.stderr.contains("early failure"))
        case Right(()) => abort("expected non-zero command failure")

      // Child exits 0 without reading stdin (e.g. cached sudo credentials).
      val okResult = executor.run(CommandSpec(
        argv = Vector("/bin/sh", "-c", "exit 0"),
        cwd = cwd,
        env = CommandEnvironment.baseline,
        input = CommandInput.SecretLine(SecretText.fromString("my-secret-pass"))
      ))
      assert(okResult.isRight)

    test(
      "InstallerEventContext.serialized propagates cancellation without logging observer failure"
    ):
      val errBuffer       = java.io.ByteArrayOutputStream()
      val errStream       = java.io.PrintStream(errBuffer, true, StandardCharsets.UTF_8)
      val enteredObserver = CountDownLatch(1)
      val outcome         = unsupervised:
        val fiber = forkCancellable:
          ox.supervised:
            given ox.channels.BufferCapacity = ox.channels.BufferCapacity(1)
            val events                       = InstallerEventContext.start: _ =>
              enteredObserver.countDown()
              Thread.sleep(30_000L)
            .copy(onObserverFailure = InstallerEventContext.observerFailed(_, errStream))
              .serialized
            events.emit(InstallerEvent.LogLine(None, "blocked-in-actor-ask", _))
        assert(enteredObserver.await(2, TimeUnit.SECONDS))
        fiber.cancel()
      assert(outcome.left.exists(_.isInstanceOf[InterruptedException]))
      assert(!errBuffer.toString(StandardCharsets.UTF_8).contains("event observer failed"))

    test(
      "cancellation during metadata write cleans up staging directory on synchronous installTool"
    ):
      val tempRoot       = tempDirectory("core-meta-cancel")
      val installDir     = tempRoot.resolve("alpha")
      val interruptingFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def writeInstalledMetadata(
            stagedInstall: StagedInstall,
            version: String,
            artifactSha256: binstaller.config.Sha256Digest,
            installSpecSha256: binstaller.config.Sha256Digest
        ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] =
          throw new InterruptedException("cancelled during metadata write")

      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha".getBytes(StandardCharsets.UTF_8)),
        interruptingFs
      )
      val caught =
        try
          val _ = installer.installTool(directTool(installDir))
          false
        catch case _: InterruptedException => true
      assert(caught)
      assert(!hasStagedInstall(tempRoot, "alpha"))

    test("SymlinkInstaller routes non-sudo symlinks through InstallFileSystem.createLocalSymlink"):
      val tempRoot                             = tempDirectory("core-symlink-port")
      val installDir                           = tempRoot.resolve("apps/alpha")
      var recorded: Option[(Path, Path, Path)] = None
      val stubFs                               = new StubInstallFileSystem:
        override def createLocalSymlink(
            installRoot: Path,
            path: Path,
            target: Path
        ): Either[String, Unit] =
          recorded = Some((installRoot, path, target))
          Right(())

      val tool = directTool(installDir).copy(
        symlinks = Vector(ResolvedSymlink(
          "current/alpha",
          "bin/alpha",
          binstaller.config.SymlinkPrivilege.User
        ))
      )
      val result = SymlinkInstaller.create(
        ResolvedPolicy.restricted(installDir.toString),
        tool,
        CommandExecutor.process,
        SudoCredentialProvider.unavailable,
        stubFs
      )
      assert(result.isRight)
      assert(recorded == Some((
        installDir.toAbsolutePath.normalize(),
        installDir.resolve("current/alpha").toAbsolutePath.normalize(),
        installDir.resolve("bin/alpha").toAbsolutePath.normalize()
      )))
      assert(!Files.exists(installDir))

    test("NioInstallFileSystemImpl emits scrubbed warnings to its injectable warning sink"):
      val tempRoot   = tempDirectory("core-residue-warning")
      val installDir = tempRoot.resolve("apps/alpha\u001b[31m")
      val oldLocked  = Files.createDirectories(installDir.resolve("locked"))
      val _          = Files.writeString(oldLocked.resolve("keep"), "data")
      val warnings   = scala.collection.mutable.ArrayBuffer.empty[String]
      val fs         = NioInstallFileSystemImpl: msg =>
        val _ = warnings += msg
      val stage = Files.createDirectories(tempRoot.resolve("apps/.stage"))
      val _     = Files.writeString(stage.resolve("newfile"), "ok")
      assert(oldLocked.toFile.setWritable(false))
      try
        val cleanupBlocked = !Files.isWritable(oldLocked)
        val replaced       = fs.replaceInstall(StagedInstall(stage, installDir))
        assert(replaced.isRight)
        if cleanupBlocked then
          assert(warnings.nonEmpty)
          assert(warnings.forall(msg => !msg.contains('\u001b')))
          assert(warnings.exists(_.contains("warning: could not fully remove backup directory")))
        else
          notVerified(
            "NioInstallFileSystemImpl emits scrubbed warnings to its injectable warning sink",
            "privileged user unlinks inside a read-only directory, so no residue warning is emitted"
          )
      finally
        val _ = oldLocked.toFile.setWritable(true)
        backupsOf(installDir).foreach: dir =>
          val _ = dir.resolve("locked").toFile.setWritable(true)
          val _ = SafePaths.deleteRecursively(dir)

    test("fail-fast streaming does not download later tools after tool 1 fails at parallelism 1"):
      val tempRoot   = tempDirectory("core-stream-failfast-p1")
      val downloaded = java.util.concurrent.ConcurrentLinkedQueue[String]()
      val tools      = Vector("alpha", "beta", "gamma").map: name =>
        directTool(tempRoot.resolve(name)).copy(
          name = toolName(name),
          download = ResolvedDownload(
            url = s"https://example.invalid/$name",
            filename = name,
            checksum = None,
            archive = None
          ),
          executables = Vector(ResolvedExecutable(s"bin/$name", None))
        )
      val client = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          val _ = downloaded.add(url)
          if url.endsWith("/alpha") then Left(BinaryDownloadError(url, "404 not found"))
          else
            Right(BinaryDownloadResult(
              "ok".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
      val installer = DirectBinaryInstaller(client, InstallFileSystem.nio)
      val plan      = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        tools,
        SensitiveValueRedactions.empty
      )

      val result = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = plan.policy,
          redactions = plan.redactions,
          applyParallelism = parallelism(1)
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(downloaded.iterator().asScala.toVector == Vector("https://example.invalid/alpha"))
      assert(!Files.exists(tempRoot.resolve("beta")))
      assert(!Files.exists(tempRoot.resolve("gamma")))

    test("fail-fast streaming cancels in-flight preparation and bounds live staged directories"):
      val tempRoot        = tempDirectory("core-stream-cancel-and-bound")
      val betaStuck       = CountDownLatch(1)
      val betaInterrupted = java.util.concurrent.atomic.AtomicBoolean(false)
      val cancelStartedAt = java.util.concurrent.atomic.AtomicLong(0L)
      val downloaded      = java.util.concurrent.ConcurrentLinkedQueue[String]()
      val tools           = Vector("alpha", "beta", "gamma").map: name =>
        directTool(tempRoot.resolve(name)).copy(
          name = toolName(name),
          download = ResolvedDownload(
            url = s"https://example.invalid/$name",
            filename = name,
            checksum = None,
            archive = None
          ),
          executables = Vector(ResolvedExecutable(s"bin/$name", None))
        )
      val failFastClient = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          val _ = downloaded.add(url)
          if url.endsWith("/alpha") then
            requireRendezvous(betaStuck, Duration.ofSeconds(5), "beta download to start")
            val _ = cancelStartedAt.compareAndSet(0L, System.nanoTime())
            Left(BinaryDownloadError(url, "boom"))
          else if url.endsWith("/beta") then
            betaStuck.countDown()
            try Thread.sleep(30_000L)
            catch
              case interrupted: InterruptedException =>
                betaInterrupted.set(true)
                throw interrupted
            Right(BinaryDownloadResult(
              "beta".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
          else
            Right(BinaryDownloadResult(
              "gamma".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
      val failPlan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        tools,
        SensitiveValueRedactions.empty
      )
      val failRes = DirectBinaryInstaller(failFastClient, InstallFileSystem.nio)
        .installPlanWithContext(
          failPlan,
          ApplyRunContext(
            policy = failPlan.policy,
            redactions = failPlan.redactions,
            applyParallelism = parallelism(2)
          )
        )
      val cancelStart = cancelStartedAt.get()
      assert(cancelStart > 0L)
      val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)

      assert(failRes.status == InstallerRunStatus.Failed)
      assert(betaInterrupted.get())
      assert(elapsedMs < 10_000L)
      assert(!downloaded.iterator().asScala.exists(_.endsWith("/gamma")))

      // Verify peak live staged directories stay bounded by O(parallelism) across 6 tools.
      val boundRoot  = tempDirectory("core-stream-stage-bound")
      val liveStages = java.util.concurrent.atomic.AtomicInteger(0)
      val peakStages = java.util.concurrent.atomic.AtomicInteger(0)
      val trackingFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        private def trackStage(res: Either[InstallFileSystemError.StagingFailed, StagedInstall]) =
          res.foreach: _ =>
            val current = liveStages.incrementAndGet()
            val _       = peakStages.updateAndGet(prev => math.max(prev, current))
          res
        override def stageDirectBinaryFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            executablePath: String,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          trackStage(delegate.stageDirectBinaryFromFile(
            installDir,
            createDirectories,
            executablePath,
            artifact
          ))
        override def stageArchiveFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            archive: ResolvedArchive,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          trackStage(delegate.stageArchiveFromFile(
            installDir,
            createDirectories,
            archive,
            artifact
          ))
        override def replaceInstall(
            stagedInstall: StagedInstall
        ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
          val res = delegate.replaceInstall(stagedInstall)
          if res.isRight then
            val _ = liveStages.decrementAndGet()
          res
      val sixTools = (1 to 6).toVector.map: idx =>
        val name = s"tool-$idx"
        directTool(boundRoot.resolve(name)).copy(
          name = toolName(name),
          download = ResolvedDownload(
            url = s"https://example.invalid/$name",
            filename = name,
            checksum = None,
            archive = None
          ),
          executables = Vector(ResolvedExecutable(s"bin/$name", None))
        )
      val boundPlan = ResolvedPlan(
        ResolvedPolicy.restricted(boundRoot.toString),
        sixTools,
        SensitiveValueRedactions.empty
      )
      val boundRes = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("payload".getBytes(StandardCharsets.UTF_8)),
        trackingFs
      ).installPlanWithContext(
        boundPlan,
        ApplyRunContext(
          policy = boundPlan.policy,
          redactions = boundPlan.redactions,
          applyParallelism = parallelism(2)
        )
      )
      assert(boundRes.status == InstallerRunStatus.Succeeded)
      assert(liveStages.get() == 0)
      assert(peakStages.get() <= 3)

    test(
      "createLocalSymlink refuses symlinked parent dirs and atomically replaces existing links without tmp residue"
    ):
      val tempRoot    = tempDirectory("core-local-symlink-guards")
      val installDir  = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val binDir      = Files.createDirectories(installDir.resolve("bin"))
      val targetV1    = Files.writeString(binDir.resolve("alpha-v1"), "v1")
      val targetV2    = Files.writeString(binDir.resolve("alpha-v2"), "v2")
      val externalDir = Files.createDirectories(tempRoot.resolve("external-target"))
      val symParent   = Files.createSymbolicLink(installDir.resolve("escape"), externalDir)
      assert(Files.isSymbolicLink(symParent))

      // 1) Refuses symlinked parent directory inside installDir without touching externalDir.
      val blocked = InstallFileSystem.nio.createLocalSymlink(
        installDir,
        installDir.resolve("escape/alias"),
        targetV1
      )
      assert(blocked.left.exists(_.contains("traverses a symbolic link")))
      assert(Using.resource(Files.list(externalDir))(_.iterator().asScala.isEmpty))

      // 2) Atomically replaces an existing local symlink, a dangling symlink, and a regular file
      //    without leaving .symlink-tmp-* residue.
      val linkPath = binDir.resolve("current")
      assert(InstallFileSystem.nio.createLocalSymlink(installDir, linkPath, targetV1).isRight)
      assert(Files.readSymbolicLink(linkPath) == targetV1)
      assert(InstallFileSystem.nio.createLocalSymlink(installDir, linkPath, targetV2).isRight)
      assert(Files.readSymbolicLink(linkPath) == targetV2)

      val danglingPath = binDir.resolve("dangling")
      val _            = Files.createSymbolicLink(danglingPath, binDir.resolve("does-not-exist"))
      assert(InstallFileSystem.nio.createLocalSymlink(installDir, danglingPath, targetV1).isRight)
      assert(Files.readSymbolicLink(danglingPath) == targetV1)

      val regularPath = Files.writeString(binDir.resolve("regular-slot"), "old-file")
      assert(InstallFileSystem.nio.createLocalSymlink(installDir, regularPath, targetV2).isRight)
      assert(Files.isSymbolicLink(regularPath))
      assert(Files.readSymbolicLink(regularPath) == targetV2)

      val tmpResidue = Using.resource(Files.list(binDir)): stream =>
        stream.iterator().asScala.exists(_.getFileName.toString.contains(".symlink-tmp-"))
      assert(!tmpResidue)

      // 3) Rejects path == installRoot and symlinked installRoot.
      val selfLink = InstallFileSystem.nio.createLocalSymlink(installDir, installDir, targetV1)
      assert(selfLink.left.exists(_.contains("must resolve inside installDir")))

      val symlinkedRoot = Files.createSymbolicLink(tempRoot.resolve("apps/sym-root"), installDir)
      val underSymRoot  = InstallFileSystem.nio.createLocalSymlink(
        symlinkedRoot,
        symlinkedRoot.resolve("bin/new-link"),
        targetV1
      )
      assert(underSymRoot.left.exists(_.contains("traverses a symbolic link")))
      assert(!Files.exists(binDir.resolve("new-link"), LinkOption.NOFOLLOW_LINKS))

    test(
      "applyExecutableModes and verifyExecutablesUnder reject executables under a symlinked parent dir"
    ):
      val tempRoot    = tempDirectory("core-exec-symlink-parent")
      val externalBin = Files.createDirectories(tempRoot.resolve("external-bin"))
      val externalExe = Files.writeString(externalBin.resolve("alpha"), "real-binary")
      assert(Files.isRegularFile(externalExe, LinkOption.NOFOLLOW_LINKS))

      val stagingDir = Files.createDirectories(tempRoot.resolve("stage"))
      val installDir = tempRoot.resolve("install")
      Files.createSymbolicLink(stagingDir.resolve("bin"), externalBin)

      val modeResult = NioInstallFileSystem.applyExecutableModes(
        StagedInstall(stagingDir, installDir),
        Vector(ExecutableModeRequest("bin/alpha", ExecutableInstallMode.default))
      )
      assert(modeResult.isLeft)
      assert(!Files.exists(stagingDir, LinkOption.NOFOLLOW_LINKS))

      // Also reject when stagingDir itself is a symbolic link to an external directory.
      val externalRoot = Files.createDirectories(tempRoot.resolve("external-root"))
      val extRootBin   = Files.createDirectories(externalRoot.resolve("bin"))
      val extTarget    = Files.writeString(extRootBin.resolve("alpha"), "untouched")
      val initialPerms = Files.getPosixFilePermissions(extTarget)
      val symStage     = Files.createSymbolicLink(tempRoot.resolve("sym-stage"), externalRoot)
      val symModeRes   = NioInstallFileSystem.applyExecutableModes(
        StagedInstall(symStage, installDir),
        Vector(ExecutableModeRequest(
          "bin/alpha",
          ExecutableInstallMode.fromString("0700").toOption.get
        ))
      )
      assert(symModeRes.isLeft)
      assert(Files.getPosixFilePermissions(extTarget) == initialPerms)

      val liveDir = Files.createDirectories(tempRoot.resolve("live-alpha"))
      Files.createSymbolicLink(liveDir.resolve("bin"), externalBin)
      val verifyResult = InstalledToolProbe.verifyExecutablesUnder(
        directTool(liveDir),
        liveDir,
        InstallFileSystem.nio
      )
      assert(verifyResult == Left(ToolInstallError.MissingExecutable(
        toolName("alpha"),
        "bin/alpha"
      )))

    test(
      "sudo-barrier mode cancels in-flight preparations on fail-fast failure and streams non-sudo prefix tools"
    ):
      val tempRoot        = tempDirectory("core-sudo-barrier-failfast")
      val betaStuck       = CountDownLatch(1)
      val betaInterrupted = java.util.concurrent.atomic.AtomicBoolean(false)
      val cancelStartedAt = java.util.concurrent.atomic.AtomicLong(0L)
      val downloaded      = java.util.concurrent.ConcurrentLinkedQueue[String]()
      val alpha           = directTool(tempRoot.resolve("alpha")).copy(
        name = toolName("alpha"),
        download = ResolvedDownload("https://example.invalid/alpha", "alpha", None, None),
        symlinks = Vector(ResolvedSymlink(
          tempRoot.resolve("sudo-bin/alpha").toString,
          "bin/alpha",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      val beta = directTool(tempRoot.resolve("beta")).copy(
        name = toolName("beta"),
        download = ResolvedDownload("https://example.invalid/beta", "beta", None, None),
        executables = Vector(ResolvedExecutable("bin/beta", None)),
        symlinks = Vector(ResolvedSymlink(
          tempRoot.resolve("sudo-bin/beta").toString,
          "bin/beta",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      val gamma = directTool(tempRoot.resolve("gamma")).copy(
        name = toolName("gamma"),
        download = ResolvedDownload("https://example.invalid/gamma", "gamma", None, None),
        executables = Vector(ResolvedExecutable("bin/gamma", None)),
        symlinks = Vector(ResolvedSymlink(
          tempRoot.resolve("sudo-bin/gamma").toString,
          "bin/gamma",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      val client = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          val _ = downloaded.add(url)
          if url.endsWith("/alpha") then
            requireRendezvous(betaStuck, Duration.ofSeconds(5), "beta sudo download to start")
            val _ = cancelStartedAt.compareAndSet(0L, System.nanoTime())
            Left(BinaryDownloadError(url, "alpha download failed"))
          else if url.endsWith("/beta") then
            betaStuck.countDown()
            try Thread.sleep(30_000L)
            catch
              case interrupted: InterruptedException =>
                betaInterrupted.set(true)
                throw interrupted
            Right(BinaryDownloadResult(
              "beta".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
          else
            Right(BinaryDownloadResult(
              "gamma".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
      val policy = ResolvedPolicy.restricted(tempRoot.toString).copy(
        allowSudoSymlinks = binstaller.config.PolicyOverride.Enabled
      )
      val plan   = ResolvedPlan(policy, Vector(alpha, beta, gamma))
      val result = DirectBinaryInstaller(client, InstallFileSystem.nio).installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = plan.policy,
          redactions = plan.redactions,
          applyParallelism = parallelism(2)
        )
      )
      val cancelStart = cancelStartedAt.get()
      assert(cancelStart > 0L)
      val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)

      assert(result.status == InstallerRunStatus.Failed)
      assert(betaInterrupted.get())
      assert(elapsedMs < 10_000L)
      assert(!downloaded.iterator().asScala.exists(_.endsWith("/gamma")))
      assert(!hasStagedInstall(tempRoot, "alpha"))
      assert(!hasStagedInstall(tempRoot, "beta"))

      // Non-sudo prefix failure stops before touching the sudo tail at all.
      val prefixRoot       = tempDirectory("core-sudo-prefix-failfast")
      val prefixDownloaded = java.util.concurrent.ConcurrentLinkedQueue[String]()
      val nonSudoFirst     = directTool(prefixRoot.resolve("first")).copy(
        name = toolName("first"),
        download = ResolvedDownload("https://example.invalid/first", "first", None, None)
      )
      val sudoSecond = directTool(prefixRoot.resolve("second")).copy(
        name = toolName("second"),
        download = ResolvedDownload("https://example.invalid/second", "second", None, None),
        executables = Vector(ResolvedExecutable("bin/second", None)),
        symlinks = Vector(ResolvedSymlink(
          prefixRoot.resolve("sudo-bin/second").toString,
          "bin/second",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      val prefixClient = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          val _ = prefixDownloaded.add(url)
          Left(BinaryDownloadError(url, "prefix boom"))
      val prefixPolicy = ResolvedPolicy.restricted(prefixRoot.toString).copy(
        allowSudoSymlinks = binstaller.config.PolicyOverride.Enabled
      )
      val prefixPlan = ResolvedPlan(prefixPolicy, Vector(nonSudoFirst, sudoSecond))
      val prefixRes  = DirectBinaryInstaller(prefixClient, InstallFileSystem.nio)
        .installPlanWithContext(
          prefixPlan,
          ApplyRunContext(
            policy = prefixPlan.policy,
            redactions = prefixPlan.redactions,
            applyParallelism = parallelism(2)
          )
        )
      assert(prefixRes.status == InstallerRunStatus.Failed)
      assert(prefixDownloaded.iterator().asScala.toVector ==
        Vector("https://example.invalid/first"))

    test(
      "mixed non-sudo prefix followed by sudo tail streams prefix before sudo barrier and merges outcomes"
    ):
      // 1) Success path: non-sudo prefix finalizes on disk before sudo tail downloads, and
      //    lines, terminalResults, skippedTools, and versionTransitions merge in manifest order.
      val tempRoot             = tempDirectory("core-mixed-prefix-sudo-merge")
      val prefixDir            = tempRoot.resolve("prefix")
      val sudoDir              = tempRoot.resolve("sudo-tool")
      val postSudoDir          = tempRoot.resolve("post-sudo")
      val prefixDoneBeforeSudo = java.util.concurrent.atomic.AtomicBoolean(false)
      val sudoCommands         = scala.collection.mutable.ArrayBuffer.empty[Vector[String]]

      val prefixTool = directTool(prefixDir).copy(
        name = toolName("prefix"),
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload("https://example.invalid/prefix", "prefix", None, None),
        executables = Vector(ResolvedExecutable("bin/prefix", None))
      )
      val sudoTool = directTool(sudoDir).copy(
        name = toolName("sudo-tool"),
        version = ResolvedVersion.Concrete("2.0.0"),
        download = ResolvedDownload("https://example.invalid/sudo-tool", "sudo-tool", None, None),
        executables = Vector(ResolvedExecutable("bin/sudo-tool", None)),
        symlinks = Vector(ResolvedSymlink(
          tempRoot.resolve("sudo-bin/sudo-tool").toString,
          "bin/sudo-tool",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      // Pre-install post-sudo as an unchecksummed dynamic tool with matching artifact digest so it
      // enters the sudo tail and triggers a post-download skip, exercising skippedTools merging.
      val postSudoBytes = "post-sudo-bytes".getBytes(StandardCharsets.UTF_8)
      val postSudoSha   = digest(sha256(postSudoBytes))
      val postSudoBin   = postSudoDir.resolve("bin/post-sudo")
      Files.createDirectories(postSudoBin.getParent)
      Files.write(postSudoBin, postSudoBytes)
      val _ =
        Files.setPosixFilePermissions(postSudoBin, PosixFilePermissions.fromString("rwxr-xr-x"))
      val postSudoTool = directTool(postSudoDir).copy(
        name = toolName("post-sudo"),
        version = ResolvedVersion.DynamicLatestUrl(None),
        download = ResolvedDownload("https://example.invalid/post-sudo", "post-sudo", None, None),
        executables = Vector(ResolvedExecutable("bin/post-sudo", None))
      )
      val _ = seedInstalledMetadata(postSudoDir, postSudoTool, postSudoSha)

      val client = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          if url.endsWith("/sudo-tool") then
            prefixDoneBeforeSudo.set(Files.isRegularFile(prefixDir.resolve("bin/prefix")))
            Right(BinaryDownloadResult(
              "sudo-bytes".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
          else if url.endsWith("/post-sudo") then
            Right(BinaryDownloadResult(postSudoBytes, UrlProvenance.direct(url)))
          else
            Right(BinaryDownloadResult(
              "prefix-bytes".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))

      val recordingExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          val _ = sudoCommands += spec.argv
          Right(())

      val policy = ResolvedPolicy.restricted(tempRoot.toString).copy(
        allowSudoSymlinks = binstaller.config.PolicyOverride.Enabled,
        allowDynamicLatestUrls = PolicyAllowance.Allowed,
        allowMissingChecksums = PolicyAllowance.Allowed
      )
      val plan   = ResolvedPlan(policy, Vector(prefixTool, sudoTool, postSudoTool))
      val result = DirectBinaryInstaller(client, InstallFileSystem.nio, recordingExecutor)
        .installPlanWithContext(
          plan,
          ApplyRunContext(
            policy = plan.policy,
            redactions = plan.redactions,
            applyParallelism = parallelism(2)
          )
        )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(prefixDoneBeforeSudo.get())
      assert(sudoCommands.nonEmpty)
      assert(result.skippedTools == 1)
      assert(result.terminalResults.map(_.toolName.value) == Vector("prefix", "sudo-tool"))
      assert(result.terminalResults.forall(!_.isFailed))
      assert(result.versionTransitions.map(_.toolName.value) ==
        Vector("prefix", "sudo-tool", "post-sudo"))
      assert(result.versionTransitions.map(_.outcome) == Vector(
        VersionTransitionOutcome.Installed,
        VersionTransitionOutcome.Installed,
        VersionTransitionOutcome.Skipped
      ))
      val prefixLineIdx = result.lines.indexWhere(_.contains("prefix"))
      val sudoLineIdx   = result.lines.indexWhere(_.contains("sudo-tool"))
      val postLineIdx   = result.lines.indexWhere(_.contains("post-sudo"))
      assert(prefixLineIdx >= 0 && sudoLineIdx > prefixLineIdx && postLineIdx > sudoLineIdx)

      // 2) continueOnError = Enabled: a failing non-sudo prefix still proceeds to the sudo tail
      //    and merges both failed prefix and succeeded tail outcomes in manifest order.
      val continueRoot = tempDirectory("core-mixed-prefix-sudo-continue")
      val cPrefix      = prefixTool.copy(installDir = continueRoot.resolve("prefix").toString)
      val cSudo        = sudoTool.copy(
        installDir = continueRoot.resolve("sudo-tool").toString,
        symlinks = Vector(ResolvedSymlink(
          continueRoot.resolve("sudo-bin/sudo-tool").toString,
          "bin/sudo-tool",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      val cPost = directTool(continueRoot.resolve("post-sudo")).copy(
        name = toolName("post-sudo"),
        version = ResolvedVersion.Concrete("3.0.0"),
        download = ResolvedDownload("https://example.invalid/post-sudo", "post-sudo", None, None),
        executables = Vector(ResolvedExecutable("bin/post-sudo", None))
      )
      val continueClient = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          if url.endsWith("/prefix") then Left(BinaryDownloadError(url, "prefix failed"))
          else
            Right(BinaryDownloadResult(
              s"bytes-$url".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))
      val continuePolicy = policy.copy(
        appsDir = continueRoot.toString,
        continueOnError = binstaller.config.PolicyOverride.Enabled
      )
      val continuePlan = ResolvedPlan(continuePolicy, Vector(cPrefix, cSudo, cPost))
      val continueRes  = DirectBinaryInstaller(
        continueClient,
        InstallFileSystem.nio,
        recordingExecutor
      ).installPlanWithContext(
        continuePlan,
        ApplyRunContext(
          policy = continuePlan.policy,
          redactions = continuePlan.redactions,
          applyParallelism = parallelism(2)
        )
      )

      assert(continueRes.status == InstallerRunStatus.Failed)
      assert(continueRes.skippedTools == 0)
      assert(continueRes.terminalResults.map(_.toolName.value) ==
        Vector("prefix", "sudo-tool", "post-sudo"))
      assert(continueRes.terminalResults.map(_.isFailed) == Vector(true, false, false))
      assert(continueRes.versionTransitions.map(_.toolName.value) ==
        Vector("prefix", "sudo-tool", "post-sudo"))
      assert(continueRes.versionTransitions.map(_.outcome) == Vector(
        VersionTransitionOutcome.Failed,
        VersionTransitionOutcome.Installed,
        VersionTransitionOutcome.Installed
      ))
      assert(Files.isRegularFile(continueRoot.resolve("sudo-tool/bin/sudo-tool")))
      assert(Files.isRegularFile(continueRoot.resolve("post-sudo/bin/post-sudo")))

    test("DelegatingInstallFileSystem forwards every InstallFileSystem port method to delegate"):
      val called      = scala.collection.mutable.ArrayBuffer.empty[String]
      val target      = Path.of("/virtual/install")
      val stage       = StagedInstall(Path.of("/virtual/stage"), target)
      val digestValue = digest("a" * 64)
      val meta        = InstalledMetadata("1.0.0", digestValue, Vector.empty)
      val archive     = ResolvedArchive(
        binstaller.config.ArchiveSpec(
          binstaller.config.ArchiveType.TarGz,
          binstaller.config.ArchiveExtract(Vector.empty, Vector.empty)
        ),
        Vector.empty,
        Vector.empty
      )
      val inner = new InstallFileSystem:
        override def stageDirectBinaryFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            executablePath: String,
            artifact: Path
        ) = { val _ = called += "stageDirectBinaryFromFile"; Right(stage) }
        override def stageArchiveFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            archive: ResolvedArchive,
            artifact: Path
        ) = { val _ = called += "stageArchiveFromFile"; Right(stage) }
        override def isRegularFile(path: Path)    = { val _ = called += "isRegularFile"; true }
        override def isDirectory(path: Path)      = { val _ = called += "isDirectory"; true }
        override def isSymbolicLink(path: Path)   = { val _ = called += "isSymbolicLink"; true }
        override def existsNonSymlink(path: Path) = { val _ = called += "existsNonSymlink"; true }
        override def symlinkTarget(path: Path) = { val _ = called += "symlinkTarget"; Some(target) }
        override def posixPermissions(path: Path): Option[Set[PosixFilePermission]] = {
          val _ = called += "posixPermissions"
          Some(Set.empty)
        }
        override def createLocalSymlink(installRoot: Path, path: Path, target: Path) = {
          val _ = called += "createLocalSymlink"
          Right(())
        }
        override def applyExecutableModes(
            stagedInstall: StagedInstall,
            executables: Vector[ExecutableModeRequest]
        ) = { val _ = called += "applyExecutableModes"; Right(()) }
        override def replaceInstall(stagedInstall: StagedInstall) = {
          val _ = called += "replaceInstall"
          Right(())
        }
        override def discardStaged(stagedInstall: StagedInstall): Unit = {
          val _ = called += "discardStaged"
        }
        override def writeInstalledMetadata(
            stagedInstall: StagedInstall,
            version: String,
            artifactSha256: binstaller.config.Sha256Digest,
            installSpecSha256: binstaller.config.Sha256Digest
        ) = {
          val _ = called += "writeInstalledMetadata"
          Right(meta.copy(installSpecSha256 = Some(installSpecSha256)))
        }
        override def readInstalledMetadata(installDir: Path) = {
          val _ = called += "readInstalledMetadata"
          Some(meta)
        }
        override def readInstalledVersion(installDir: Path) = {
          val _ = called += "readInstalledVersion"
          Some("1.0.0")
        }
        override def verifyInstalledChecksums(installDir: Path, metadata: InstalledMetadata) = {
          val _ = called += "verifyInstalledChecksums"
          true
        }
        override def hasInstalledMetadata(installDir: Path) = {
          val _ = called += "hasInstalledMetadata"
          true
        }

      val decorator = new DelegatingInstallFileSystem(inner) {}
      assert(decorator.stageDirectBinaryFromFile(target, Vector.empty, "bin/a", target) ==
        Right(stage))
      assert(decorator.stageArchiveFromFile(target, Vector.empty, archive, target) == Right(stage))
      assert(decorator.isRegularFile(target))
      assert(decorator.isDirectory(target))
      assert(decorator.isSymbolicLink(target))
      assert(decorator.existsNonSymlink(target))
      assert(decorator.symlinkTarget(target).contains(target))
      assert(decorator.posixPermissions(target).contains(Set.empty))
      assert(decorator.createLocalSymlink(target, target, target).isRight)
      assert(decorator.applyExecutableModes(stage, Vector.empty).isRight)
      assert(decorator.replaceInstall(stage).isRight)
      decorator.discardStaged(stage)
      // Echoing the spec digest back proves the decorator forwards all four arguments.
      val specValue = digest("b" * 64)
      assert(decorator.writeInstalledMetadata(stage, "1.0.0", digestValue, specValue) ==
        Right(meta.copy(installSpecSha256 = Some(specValue))))
      assert(decorator.readInstalledMetadata(target).contains(meta))
      assert(decorator.readInstalledVersion(target).contains("1.0.0"))
      assert(decorator.verifyInstalledChecksums(target, meta))
      assert(decorator.hasInstalledMetadata(target))
      assert(called.size == 17)

    test(
      "throwing BinaryDownloadClient maps to DownloadFailed in both synchronous and parallel paths"
    ):
      val tempRoot   = tempDirectory("core-throwing-download-client")
      val installDir = tempRoot.resolve("apps/alpha")
      val tool       = directTool(installDir)
      val policy     = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
      val throwing   = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          throw new RuntimeException("socket explosion")

      val installer = DirectBinaryInstaller(throwing, InstallFileSystem.nio)

      // 1) Synchronous path returns Left(DownloadFailed) rather than letting the exception escape.
      val syncResult = installer.installTool(tool)
      assert(syncResult match
        case Left(ToolInstallError.DownloadFailed(toolId, url, msg, None)) => toolId == tool.name &&
          url == tool.download.url &&
          msg.contains("socket explosion")
        case other => abort(s"expected DownloadFailed, got $other"))

      // 2) Parallel path classifies as DownloadFailed (not StagingFailed) and emits onDownloadFailed once.
      val failedCalls = java.util.concurrent.atomic.AtomicInteger(0)
      val observer    = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit = ()
        override def onDownloadFailed(
            toolName: binstaller.config.ToolName,
            url: String,
            reason: String
        ): Unit =
          val _ = failedCalls.incrementAndGet()
      val plan   = ResolvedPlan(policy, Vector(tool))
      val parRes = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = policy,
          redactions = plan.redactions,
          eventContext = InstallerEventContext.start(observer),
          applyParallelism = parallelism(2)
        )
      )
      assert(parRes.status == InstallerRunStatus.Failed)
      assert(failedCalls.get() == 1)
      assert(parRes.lines.exists(_.contains("download:")))
      assert(!parRes.lines.exists(_.contains("staging:")))

    test("stageDirectBinaryFromFile refuses to overwrite an existing staged directory"):
      val tempRoot   = tempDirectory("core-copy-binary-dir-guard")
      val installDir = tempRoot.resolve("alpha")
      val artifact   = tempDirectory("core-copy-binary-artifact").resolve("alpha.bin")
      Files.writeString(artifact, "binary-payload")

      val staged = InstallFileSystem.nio.stageDirectBinaryFromFile(
        installDir,
        createDirectories = Vector("bin/alpha"),
        executablePath = "bin/alpha",
        artifact = artifact
      )
      assert(staged match
        case Left(InstallFileSystemError.StagingFailed(message)) =>
          message.contains("executable target path is an existing directory")
        case other => abort(s"expected StagingFailed for directory target, got $other"))
      assert(!hasStagedInstall(tempRoot, "alpha"))

      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing-binary")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("replacement-payload".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )
      val installResult = installer.installTool(
        directTool(installDir).copy(createDirectories = Vector("bin/alpha"))
      )
      assert(installResult match
        case Left(ToolInstallError.StagingFailed(_, message)) =>
          message.contains("executable target path is an existing directory")
        case other => abort(s"expected StagingFailed on installTool, got $other"))
      assert(Files.readString(existingFile) == "existing-binary")
      assert(!hasStagedInstall(tempRoot, "alpha"))

    test(
      "intermediate symlink between appsDir and installDir fails closed at staging and replacement"
    ):
      val tempRoot   = tempDirectory("core-appsdir-intermediate-symlink")
      val appsDir    = Files.createDirectories(tempRoot.resolve("apps"))
      val outsideDir = Files.createDirectories(tempRoot.resolve("outside"))
      val markerFile = Files.writeString(outsideDir.resolve("keep.txt"), "untouched")
      val nestedLink = Files.createSymbolicLink(appsDir.resolve("nested"), outsideDir)
      val installDir = nestedLink.resolve("alpha")
      val tool       = directTool(installDir)
      val policy     = ResolvedPolicy.restricted(appsDir.toString)
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )

      // 1) Staging-time rejection: fails closed without creating anything in outsideDir.
      val stagedResult = installer.installPlan(ResolvedPlan(policy, Vector(tool)))
      assert(stagedResult.status == InstallerRunStatus.Failed)
      assert(stagedResult.lines.exists(line =>
        line.contains("staging:") && line.contains("symbolic link")
      ))
      assert(!Files.exists(outsideDir.resolve("alpha")))
      assert(!hasStagedInstall(outsideDir, "alpha"))
      assert(Files.readString(markerFile) == "untouched")

      // 2) Replacement-time rejection (TOCTOU): parent becomes a symlink after staging succeeds.
      val toctouApps    = Files.createDirectories(tempRoot.resolve("apps-toctou"))
      val toctouNested  = Files.createDirectories(toctouApps.resolve("nested"))
      val toctouOutside = Files.createDirectories(tempRoot.resolve("outside-toctou"))
      val toctouMarker  = Files.writeString(toctouOutside.resolve("keep.txt"), "untouched")
      val toctouInstall = toctouNested.resolve("alpha")
      val stageParent   = Files.createDirectories(tempRoot.resolve("external-stages"))
      val replaceCalls  = java.util.concurrent.atomic.AtomicInteger(0)
      val discardCalls  = java.util.concurrent.atomic.AtomicInteger(0)
      var createdStage  = Option.empty[StagedInstall]
      val swappingFs    = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def stageDirectBinaryFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            executablePath: String,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          val stagingDir = Files.createTempDirectory(stageParent, ".alpha.stage-")
          val targetFile = stagingDir.resolve(executablePath)
          Files.createDirectories(targetFile.getParent)
          val _ = Files.copy(artifact, targetFile)
          // Swap the intermediate directory under appsDir to a symlink pointing outside appsDir.
          Files.delete(toctouNested)
          val _      = Files.createSymbolicLink(toctouNested, toctouOutside)
          val staged = StagedInstall(stagingDir, installDir)
          createdStage = Some(staged)
          Right(staged)

        override def replaceInstall(
            stagedInstall: StagedInstall
        ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
          val _ = replaceCalls.incrementAndGet()
          super.replaceInstall(stagedInstall)

        override def discardStaged(stagedInstall: StagedInstall): Unit =
          val _ = discardCalls.incrementAndGet()
          super.discardStaged(stagedInstall)

      val toctouInstaller = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        swappingFs
      )
      val toctouPolicy = ResolvedPolicy.restricted(toctouApps.toString)
      val toctouResult =
        toctouInstaller.installPlan(ResolvedPlan(toctouPolicy, Vector(directTool(toctouInstall))))

      assert(toctouResult.status == InstallerRunStatus.Failed)
      assert(toctouResult.lines.exists(line =>
        line.contains("replacement:") && line.contains("symbolic link")
      ))
      assert(replaceCalls.get() == 0)
      assert(discardCalls.get() >= 1)
      assert(createdStage.exists(stage => !Files.exists(stage.stagingDir)))
      assert(!Files.exists(toctouOutside.resolve("alpha")))
      assert(Files.readString(toctouMarker) == "untouched")

      // 3) Preserved invariants: symlinked appsDir root itself and symlinked leaf installDir succeed.
      val realApps       = Files.createDirectories(tempRoot.resolve("real-apps"))
      val symlinkedApps  = Files.createSymbolicLink(tempRoot.resolve("apps-link"), realApps)
      val nestedInstall  = symlinkedApps.resolve("team/alpha")
      val appsLinkResult = installer.installPlan(
        ResolvedPlan(
          ResolvedPolicy.restricted(symlinkedApps.toString),
          Vector(directTool(nestedInstall))
        )
      )
      assert(appsLinkResult.status == InstallerRunStatus.Succeeded)
      assert(Files.readString(realApps.resolve("team/alpha/bin/alpha")) == "alpha-binary")

      val leafApps    = Files.createDirectories(tempRoot.resolve("leaf-apps"))
      val leafOutside = Files.createDirectories(tempRoot.resolve("leaf-outside"))
      val leafMarker  = Files.writeString(leafOutside.resolve("keep.txt"), "untouched")
      val leafInstall = Files.createSymbolicLink(leafApps.resolve("alpha"), leafOutside)
      val leafResult  = installer.installPlan(
        ResolvedPlan(
          ResolvedPolicy.restricted(leafApps.toString),
          Vector(directTool(leafInstall))
        )
      )
      assert(leafResult.status == InstallerRunStatus.Succeeded)
      assert(!Files.isSymbolicLink(leafInstall))
      assert(Files.readString(leafInstall.resolve("bin/alpha")) == "alpha-binary")
      assert(Files.readString(leafMarker) == "untouched")

    test(
      "throwing custom InstallFileSystem stays contained as ToolInstallError under continueOnError"
    ):
      val tempRoot = tempDirectory("core-throwing-fs")
      val appsDir  = Files.createDirectories(tempRoot.resolve("apps"))
      val alphaDir = appsDir.resolve("alpha")
      val betaDir  = appsDir.resolve("beta")
      val alpha    = directTool(alphaDir)
      val beta     = directTool(betaDir).copy(
        name = toolName("beta"),
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val continuePolicy = ResolvedPolicy.restricted(appsDir.toString).copy(
        continueOnError = binstaller.config.PolicyOverride.Enabled
      )
      val client = RoutingBinaryDownloadClient(Map(
        alpha.download.url -> Right("alpha-bin".getBytes(StandardCharsets.UTF_8)),
        beta.download.url  -> Right("beta-bin".getBytes(StandardCharsets.UTF_8))
      ))

      // 1) Throwing stageDirectBinaryFromFile -> StagingFailed on alpha, beta still installs.
      val stageThrowFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def stageDirectBinaryFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            executablePath: String,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          if installDir == alphaDir then throw new RuntimeException("stage boom")
          else
            super.stageDirectBinaryFromFile(installDir, createDirectories, executablePath, artifact)

      val stageInstaller = DirectBinaryInstaller(client, stageThrowFs)
      assert(stageInstaller.installTool(alpha) match
        case Left(ToolInstallError.StagingFailed(_, msg)) => msg.contains("stage boom")
        case other => abort(s"expected StagingFailed, got $other"))
      val stagePlanRes =
        stageInstaller.installPlan(ResolvedPlan(continuePolicy, Vector(alpha, beta)))
      assert(stagePlanRes.status == InstallerRunStatus.Failed)
      assert(stagePlanRes.lines.exists(l =>
        l.contains("failed alpha: staging:") && l.contains("stage boom")
      ))
      assert(Files.readString(betaDir.resolve("bin/beta")) == "beta-bin")

      // 2) Throwing stageArchiveFromFile -> ArchiveExtractionFailed on sync path.
      val archiveAlpha = archiveTool(
        appsDir.resolve("archive-alpha"),
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      )
      val archiveThrowFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def stageArchiveFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            archive: ResolvedArchive,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          throw new RuntimeException("archive boom")
      val archiveInstaller = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarGzArchive(Vector("pkg/alpha" -> "bin"))),
        archiveThrowFs
      )
      assert(archiveInstaller.installTool(archiveAlpha) match
        case Left(ToolInstallError.ArchiveExtractionFailed(_, msg)) => msg.contains("archive boom")
        case other => abort(s"expected ArchiveExtractionFailed, got $other"))

      // 3) Throwing applyExecutableModes, writeInstalledMetadata, isRegularFile -> StagingFailed.
      val modeThrowFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def applyExecutableModes(
            stagedInstall: StagedInstall,
            executables: Vector[ExecutableModeRequest]
        ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] =
          throw new RuntimeException("mode boom")
      assert(DirectBinaryInstaller(client, modeThrowFs).installTool(alpha) match
        case Left(ToolInstallError.StagingFailed(_, msg)) => msg.contains("mode boom")
        case other => abort(s"expected StagingFailed for mode throw, got $other"))
      assert(!hasStagedInstall(appsDir, "alpha"))

      val metaThrowFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def writeInstalledMetadata(
            stagedInstall: StagedInstall,
            version: String,
            artifactSha256: binstaller.config.Sha256Digest,
            installSpecSha256: binstaller.config.Sha256Digest
        ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] =
          throw new RuntimeException("metadata boom")
      assert(DirectBinaryInstaller(client, metaThrowFs).installTool(alpha) match
        case Left(ToolInstallError.StagingFailed(_, msg)) => msg.contains("metadata boom")
        case other => abort(s"expected StagingFailed for metadata throw, got $other"))
      assert(!hasStagedInstall(appsDir, "alpha"))

      val probeThrowFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def isRegularFile(path: Path): Boolean = throw new RuntimeException("probe boom")
      assert(DirectBinaryInstaller(client, probeThrowFs).installTool(alpha) match
        case Left(ToolInstallError.StagingFailed(_, msg)) => msg.contains("probe boom")
        case other => abort(s"expected StagingFailed for probe throw, got $other"))
      assert(!hasStagedInstall(appsDir, "alpha"))

      // 4) Throwing replaceInstall -> ReplacementFailed, discards stage, beta still installs.
      val appsDir2       = Files.createDirectories(tempRoot.resolve("apps-replace"))
      val alpha2         = directTool(appsDir2.resolve("alpha"))
      val beta2          = beta.copy(installDir = appsDir2.resolve("beta").toString)
      val replaceThrowFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def replaceInstall(
            stagedInstall: StagedInstall
        ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
          if stagedInstall.installDir == appsDir2.resolve("alpha").toAbsolutePath.normalize() then
            throw new RuntimeException("replace boom")
          else super.replaceInstall(stagedInstall)
      val replaceInstaller = DirectBinaryInstaller(client, replaceThrowFs)
      assert(replaceInstaller.installTool(alpha2) match
        case Left(ToolInstallError.ReplacementFailed(_, msg)) => msg.contains("replace boom")
        case other => abort(s"expected ReplacementFailed, got $other"))
      assert(!hasStagedInstall(appsDir2, "alpha"))

      val replacePlanRes = replaceInstaller.installPlan(
        ResolvedPlan(continuePolicy.copy(appsDir = appsDir2.toString), Vector(alpha2, beta2))
      )
      assert(replacePlanRes.status == InstallerRunStatus.Failed)
      assert(replacePlanRes.lines.exists(l =>
        l.contains("failed alpha: replacement:") && l.contains("replace boom")
      ))
      assert(!hasStagedInstall(appsDir2, "alpha"))
      assert(Files.readString(appsDir2.resolve("beta/bin/beta")) == "beta-bin")

    test(
      "StagedReplacement.restoreBackup moves partial installDir to corrupt aside, restores backup, and cleans aside"
    ):
      val tempRoot    = tempDirectory("core-restore-corrupt-aside")
      val installDir  = tempRoot.resolve("alpha")
      val partialFile = installDir.resolve("bin/alpha")
      Files.createDirectories(partialFile.getParent)
      Files.writeString(partialFile, "partial-corrupt")

      val backupDir  = tempRoot.resolve(".alpha.backup-existing")
      val backupFile = backupDir.resolve("bin/alpha")
      Files.createDirectories(backupFile.getParent)
      Files.writeString(backupFile, "previous-good")

      val warnings    = Vector.newBuilder[String]
      val replacement = StagedReplacement(warning => warnings += warning)

      val restoreError = replacement.restoreBackup(installDir, Some(backupDir))

      assert(restoreError.isEmpty)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "previous-good")
      assert(!Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS))
      val remainingCorrupt = Using.resource(Files.list(tempRoot)): stream =>
        stream.iterator().asScala
          .filter(_.getFileName.toString.startsWith(".alpha.corrupt-"))
          .toVector
      assert(remainingCorrupt.isEmpty)
      assert(warnings.result().isEmpty)

      // Missing or absent backup is a no-op that leaves installDir intact.
      assert(replacement.restoreBackup(installDir, None).isEmpty)
      assert(replacement.restoreBackup(installDir, Some(tempRoot.resolve("no-backup"))).isEmpty)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "previous-good")

    test(
      "StagedReplacement.restoreBackup returns diagnostic without losing backup or corrupt aside on rollback failure"
    ):
      val tempRoot  = tempDirectory("core-restore-rollback-failure")
      val backupDir = tempRoot.resolve("backup-root")
      val goodFile  = backupDir.resolve("bin/alpha")
      Files.createDirectories(goodFile.getParent)
      Files.writeString(goodFile, "previous-good")

      // Placing installDir inside backupDir lets moveToFreshSibling move installDir to a
      // .corrupt-* sibling while making the subsequent move of backupDir into its own descendant
      // fail deterministically on POSIX regardless of user privileges.
      val nestedParent = Files.createDirectories(backupDir.resolve("nested"))
      val installDir   = nestedParent.resolve("alpha")
      val partialFile  = installDir.resolve("bin/alpha")
      Files.createDirectories(partialFile.getParent)
      Files.writeString(partialFile, "partial-corrupt")

      val warnings    = Vector.newBuilder[String]
      val replacement = StagedReplacement(warning => warnings += warning)

      val restoreError = replacement.restoreBackup(installDir, Some(backupDir))

      assert(restoreError.exists(_.nonEmpty))
      assert(Files.readString(backupDir.resolve("bin/alpha")) == "previous-good")
      assert(!Files.exists(installDir, LinkOption.NOFOLLOW_LINKS))
      val corruptAsides = Using.resource(Files.list(nestedParent)): stream =>
        stream.iterator().asScala
          .filter(_.getFileName.toString.startsWith(".alpha.corrupt-"))
          .toVector
      assert(corruptAsides.size == 1)
      assert(Files.readString(corruptAsides.head.resolve("bin/alpha")) == "partial-corrupt")
      assert(warnings.result().isEmpty)

    test(
      "null-returning BinaryDownloadClient maps to DownloadFailed and emits onDownloadFailed without NPE"
    ):
      val tempRoot   = tempDirectory("core-null-download-client")
      val installDir = tempRoot.resolve("apps/alpha")
      val tool       = directTool(installDir)
      val policy     = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
      val cases: Vector[(String, () => Either[BinaryDownloadError, BinaryDownloadArtifact])] =
        Vector(
          ("null", () => null.asInstanceOf[Either[BinaryDownloadError, BinaryDownloadArtifact]]),
          ("left-null", () => Left(null.asInstanceOf[BinaryDownloadError])),
          ("right-null", () => Right(null.asInstanceOf[BinaryDownloadArtifact]))
        )

      cases.foreach: (label, reply) =>
        val client = new BinaryDownloadClient:
          def downloadArtifactWithProvenance(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadArtifact] = reply()
        val installer = DirectBinaryInstaller(client, InstallFileSystem.nio)

        val syncResult = installer.installTool(tool)
        assert(syncResult match
          case Left(ToolInstallError.DownloadFailed(toolId, url, msg, None)) =>
            toolId == tool.name && url == tool.download.url && msg.contains("null")
          case other => abort(s"expected DownloadFailed for $label, got $other"))

        val failedCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val observer    = new InstallerEventObserver:
          def onEvent(event: InstallerEvent): Unit = ()
          override def onDownloadFailed(
              toolName: binstaller.config.ToolName,
              url: String,
              reason: String
          ): Unit =
            val _ = failedCalls.incrementAndGet()
        val plan   = ResolvedPlan(policy, Vector(tool))
        val parRes = installer.installPlanWithContext(
          plan,
          ApplyRunContext(
            policy = policy,
            redactions = plan.redactions,
            eventContext = InstallerEventContext.start(observer),
            applyParallelism = parallelism(2)
          )
        )
        assert(parRes.status == InstallerRunStatus.Failed)
        assert(failedCalls.get() == 1)
        assert(parRes.lines.exists(line => line.contains("download:") && line.contains("null")))
        assert(!parRes.lines.exists(_.contains("staging:")))

    test("CommandFailureDetails streams output tail with 40-line cap and omitted notice"):
      val spec = CommandSpec(Vector("cmd"), Path.of("/tmp"), CommandEnvironment.baseline)

      // 1) Empty and blank-only streams produce no output lines.
      val blankRendered = CommandFailureDetails.render(
        CommandExecutionError(spec, "failed", Some(1), CommandOutput(" \n\t\n", ""))
      )
      assert(!blankRendered.linesIterator.exists(_.startsWith("  stdout: ")))
      assert(!blankRendered.linesIterator.exists(_.startsWith("  stderr: ")))

      // 2) Exactly 40 non-blank lines (with blank lines interspersed): no omission notice.
      val exactForty = (1 to 40).map(i => s"line-$i").mkString("\n   \n")
      val exactLines = CommandFailureDetails
        .render(CommandExecutionError(spec, "failed", Some(1), CommandOutput(exactForty, "")))
        .linesIterator
        .filter(_.startsWith("  stdout: "))
        .toVector
      assert(exactLines.size == 40)
      assert(exactLines.head == "  stdout: line-1")
      assert(exactLines.last == "  stdout: line-40")

      // 3) 41 non-blank lines: omits 1 earlier line and keeps lines 2..41.
      val fortyOne      = (1 to 41).map(i => s"line-$i").mkString("\n")
      val fortyOneLines = CommandFailureDetails
        .render(CommandExecutionError(spec, "failed", Some(1), CommandOutput(fortyOne, "")))
        .linesIterator
        .filter(_.startsWith("  stdout: "))
        .toVector
      assert(fortyOneLines.size == 41)
      assert(fortyOneLines.head == "  stdout: ... omitted 1 earlier line(s)")
      assert(fortyOneLines(1) == "  stdout: line-2")
      assert(fortyOneLines.last == "  stdout: line-41")

      // 4) 65 non-blank lines with blank lines interspersed on stderr: omits 25 and keeps 26..65.
      val sixtyFive      = (1 to 65).map(i => s"err-$i").mkString("\n\n")
      val sixtyFiveLines = CommandFailureDetails
        .render(CommandExecutionError(spec, "failed", Some(1), CommandOutput("", sixtyFive)))
        .linesIterator
        .filter(_.startsWith("  stderr: "))
        .toVector
      assert(sixtyFiveLines.size == 41)
      assert(sixtyFiveLines.head == "  stderr: ... omitted 25 earlier line(s)")
      assert(sixtyFiveLines(1) == "  stderr: err-26")
      assert(sixtyFiveLines.last == "  stderr: err-65")

    test(
      "custom BinaryDownloadClient inner null fields fail cleanly, discard temp files, and never throw NPE"
    ):
      val tempRoot = tempDirectory("core-download-inner-nulls")
      val appsDir  = Files.createDirectories(tempRoot.resolve("apps"))
      val alphaDir = appsDir.resolve("alpha")
      val betaDir  = appsDir.resolve("beta")
      val alpha    = directTool(alphaDir)
      val beta     = directTool(betaDir).copy(
        name = toolName("beta"),
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val validDigest = digest(Sha256.digest("alpha-payload".getBytes(StandardCharsets.UTF_8)))
      val policy      = ResolvedPolicy.restricted(appsDir.toString).copy(
        continueOnError = binstaller.config.PolicyOverride.Enabled
      )

      val cases: Vector[
        (String, (String, Path) => Either[BinaryDownloadError, BinaryDownloadArtifact], String)
      ] = Vector(
        (
          "left-null-fields",
          (_, _) => Left(BinaryDownloadError(null, null, null)),
          "download client returned null error message"
        ),
        (
          "left-null-provenance",
          (url, _) => Left(BinaryDownloadError(url, "upstream error", null)),
          "upstream error"
        ),
        (
          "left-some-null-provenance",
          (url, _) => Left(BinaryDownloadError(url, "upstream error", Some(null))),
          "upstream error"
        ),
        (
          "left-invalid-provenance",
          (url, _) =>
            Left(BinaryDownloadError(url, "upstream error", Some(UrlProvenance(null, url, null)))),
          "upstream error"
        ),
        (
          "right-null-path",
          (url, _) =>
            Right(BinaryDownloadArtifact(null, UrlProvenance.direct(url), validDigest, 5L)),
          "download client returned null artifact path"
        ),
        (
          "right-null-sha256",
          (url, file) => Right(BinaryDownloadArtifact(file, UrlProvenance.direct(url), null, 5L)),
          "download client returned null sha256"
        ),
        (
          "right-null-provenance",
          (_, file) => Right(BinaryDownloadArtifact(file, null, validDigest, 5L)),
          "download client returned null provenance"
        ),
        (
          "right-invalid-provenance",
          (url, file) =>
            Right(BinaryDownloadArtifact(
              file,
              UrlProvenance(url, null, Vector.empty),
              validDigest,
              5L
            )),
          "download client returned invalid provenance"
        )
      )

      cases.foreach: (label, reply, expectedSubstring) =>
        val existingAlpha = alphaDir.resolve("bin/alpha")
        Files.createDirectories(existingAlpha.getParent)
        Files.writeString(existingAlpha, "existing-alpha")
        val tempFile = Files.createTempFile(tempRoot, s"$label-", ".bin")
        Files.writeString(tempFile, "alpha-payload")

        val client = new BinaryDownloadClient:
          def downloadArtifactWithProvenance(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
            if url == alpha.download.url then reply(url, tempFile)
            else
              val betaFile = Files.createTempFile(tempRoot, s"$label-beta-", ".bin")
              Files.writeString(betaFile, "beta-payload")
              Right(BinaryDownloadArtifact(
                betaFile,
                UrlProvenance.direct(url),
                digest(Sha256.digest("beta-payload".getBytes(StandardCharsets.UTF_8))),
                "beta-payload".length.toLong
              ))

        val installer  = DirectBinaryInstaller(client, InstallFileSystem.nio)
        val syncResult = installer.installTool(alpha)
        syncResult match
          case Left(err @ ToolInstallError.DownloadFailed(toolId, url, msg, None)) =>
            assert(toolId == alpha.name)
            assert(url == alpha.download.url)
            assert(msg.contains(expectedSubstring))
            assert(ToolInstallError.render(err).contains(expectedSubstring))
          case other => abort(s"expected normalized DownloadFailed for $label, got $other")
        assert(Files.readString(existingAlpha) == "existing-alpha")
        if label.startsWith("right-") && label != "right-null-path" then
          assert(!Files.exists(tempFile))

        // Recreate tempFile for the plan run under continueOnError.
        val planTempFile = Files.createTempFile(tempRoot, s"$label-plan-", ".bin")
        Files.writeString(planTempFile, "alpha-payload")
        val planClient = new BinaryDownloadClient:
          def downloadArtifactWithProvenance(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
            if url == alpha.download.url then reply(url, planTempFile)
            else
              val betaFile = Files.createTempFile(tempRoot, s"$label-plan-beta-", ".bin")
              Files.writeString(betaFile, "beta-payload")
              Right(BinaryDownloadArtifact(
                betaFile,
                UrlProvenance.direct(url),
                digest(Sha256.digest("beta-payload".getBytes(StandardCharsets.UTF_8))),
                "beta-payload".length.toLong
              ))
        val planInstaller = DirectBinaryInstaller(planClient, InstallFileSystem.nio)
        val planResult    = planInstaller.installPlanWithContext(
          ResolvedPlan(policy, Vector(alpha, beta)),
          ApplyRunContext(
            policy = policy,
            redactions = SensitiveValueRedactions.empty,
            applyParallelism = parallelism(2)
          )
        )
        assert(planResult.status == InstallerRunStatus.Failed)
        assert(planResult.lines.exists(line =>
          line.contains("failed alpha: download:") && line.contains(expectedSubstring)
        ))
        assert(Files.readString(existingAlpha) == "existing-alpha")
        assert(Files.readString(betaDir.resolve("bin/beta")) == "beta-payload")
        if label.startsWith("right-") && label != "right-null-path" then
          assert(!Files.exists(planTempFile))

    test(
      "custom InstallFileSystem returning null, Left(null), Right(null), or partial StagedInstall maps to typed ToolInstallError"
    ):
      val tempRoot        = tempDirectory("core-null-fs-ports")
      val appsDir         = Files.createDirectories(tempRoot.resolve("apps"))
      val alphaDir        = appsDir.resolve("alpha")
      val archiveDir      = appsDir.resolve("archive-alpha")
      val alpha           = directTool(alphaDir)
      val archiveToolSpec = archiveTool(
        archiveDir,
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      )
      val policy     = ResolvedPolicy.restricted(appsDir.toString)
      val directCli  = FakeBinaryDownloadClient.success("alpha".getBytes(StandardCharsets.UTF_8))
      val archiveCli =
        FakeBinaryDownloadClient.success(tarGzArchive(Vector("pkg/alpha" -> "alpha")))
      val dummyStage = Files.createDirectories(tempRoot.resolve("dummy-stage"))

      val stageBadReturns: Vector[
        (String, () => Either[InstallFileSystemError.StagingFailed, StagedInstall], String)
      ] = Vector(
        (
          "null",
          () => null.asInstanceOf[Either[InstallFileSystemError.StagingFailed, StagedInstall]],
          "filesystem returned null"
        ),
        (
          "left-null",
          () => Left(null.asInstanceOf[InstallFileSystemError.StagingFailed]),
          "filesystem returned null error"
        ),
        (
          "left-null-message",
          () => Left(InstallFileSystemError.StagingFailed(null)),
          "filesystem returned null error message"
        ),
        (
          "right-null",
          () => Right(null.asInstanceOf[StagedInstall]),
          "filesystem returned null staged install"
        ),
        (
          "right-null-stagingDir",
          () => Right(StagedInstall(null, alphaDir)),
          "filesystem returned staged install with null stagingDir"
        ),
        (
          "right-null-installDir",
          () => Right(StagedInstall(dummyStage, null)),
          "filesystem returned staged install with null installDir"
        )
      )

      // 1) stageDirectBinaryFromFile -> StagingFailed
      stageBadReturns.foreach: (label, reply, expectedMsg) =>
        val fs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def stageDirectBinaryFromFile(
              installDir: Path,
              createDirectories: Vector[String],
              executablePath: String,
              artifact: Path
          ): Either[InstallFileSystemError.StagingFailed, StagedInstall] = reply()
        val res = DirectBinaryInstaller(directCli, fs).installTool(alpha)
        assert(res match
          case Left(ToolInstallError.StagingFailed(_, msg)) => msg == expectedMsg &&
            !msg.contains("NullPointerException")
          case other =>
            abort(s"expected StagingFailed($expectedMsg) for direct $label, got $other"))

      // 2) stageArchiveFromFile -> ArchiveExtractionFailed (sync and plan paths)
      stageBadReturns.foreach: (label, reply, expectedMsg) =>
        val fs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def stageArchiveFromFile(
              installDir: Path,
              createDirectories: Vector[String],
              archive: ResolvedArchive,
              artifact: Path
          ): Either[InstallFileSystemError.StagingFailed, StagedInstall] = reply()
        val installer = DirectBinaryInstaller(archiveCli, fs)
        val syncRes   = installer.installTool(archiveToolSpec)
        assert(syncRes match
          case Left(ToolInstallError.ArchiveExtractionFailed(_, msg)) => msg == expectedMsg &&
            !msg.contains("NullPointerException")
          case other =>
            abort(s"expected ArchiveExtractionFailed($expectedMsg) for archive $label, got $other"))
        val planRes = installer.installPlan(ResolvedPlan(policy, Vector(archiveToolSpec)))
        assert(planRes.status == InstallerRunStatus.Failed)
        assert(planRes.lines.exists(line =>
          line.contains("archive extraction:") && line.contains(expectedMsg)
        ))

      // 3) writeInstalledMetadata -> StagingFailed (including Right(null) which previously succeeded)
      val metaBadReturns: Vector[
        (String, () => Either[InstallFileSystemError.StagingFailed, InstalledMetadata], String)
      ] = Vector(
        (
          "null",
          () => null.asInstanceOf[Either[InstallFileSystemError.StagingFailed, InstalledMetadata]],
          "filesystem returned null"
        ),
        (
          "left-null",
          () => Left(null.asInstanceOf[InstallFileSystemError.StagingFailed]),
          "filesystem returned null error"
        ),
        (
          "left-null-message",
          () => Left(InstallFileSystemError.StagingFailed(null)),
          "filesystem returned null error message"
        ),
        (
          "right-null",
          () => Right(null.asInstanceOf[InstalledMetadata]),
          "filesystem returned null installed metadata"
        )
      )
      metaBadReturns.foreach: (label, reply, expectedMsg) =>
        val fs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def writeInstalledMetadata(
              stagedInstall: StagedInstall,
              version: String,
              artifactSha256: binstaller.config.Sha256Digest,
              installSpecSha256: binstaller.config.Sha256Digest
          ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] = reply()
        val res = DirectBinaryInstaller(directCli, fs).installTool(alpha)
        assert(res match
          case Left(ToolInstallError.StagingFailed(_, msg)) => msg == expectedMsg
          case other                                        =>
            abort(s"expected StagingFailed($expectedMsg) for metadata $label, got $other"))
        assert(!hasStagedInstall(appsDir, "alpha"))

      // 4) applyExecutableModes -> StagingFailed on null/Left(null)/Right(null) and normalized ModeApplicationFailed
      val modeBadReturns: Vector[
        (String, () => Either[InstallFileSystemError.ModeApplicationFailed, Unit], String)
      ] = Vector(
        (
          "null",
          () => null.asInstanceOf[Either[InstallFileSystemError.ModeApplicationFailed, Unit]],
          "filesystem returned null"
        ),
        (
          "left-null",
          () => Left(null.asInstanceOf[InstallFileSystemError.ModeApplicationFailed]),
          "filesystem returned null error"
        ),
        (
          "right-null",
          () =>
            Right(null).asInstanceOf[Either[InstallFileSystemError.ModeApplicationFailed, Unit]],
          "filesystem returned null result"
        )
      )
      modeBadReturns.foreach: (label, reply, expectedMsg) =>
        val fs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def applyExecutableModes(
              stagedInstall: StagedInstall,
              executables: Vector[ExecutableModeRequest]
          ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] = reply()
        val res = DirectBinaryInstaller(directCli, fs).installTool(alpha)
        assert(res match
          case Left(ToolInstallError.StagingFailed(_, msg)) => msg == expectedMsg
          case other => abort(s"expected StagingFailed($expectedMsg) for mode $label, got $other"))
        assert(!hasStagedInstall(appsDir, "alpha"))

      val modeNullFieldsFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def applyExecutableModes(
            stagedInstall: StagedInstall,
            executables: Vector[ExecutableModeRequest]
        ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] =
          Left(InstallFileSystemError.ModeApplicationFailed(null, null, null))
      val modeNullRes = DirectBinaryInstaller(directCli, modeNullFieldsFs).installTool(alpha)
      assert(modeNullRes match
        case Left(
              err @ ToolInstallError.ModeApplicationFailed(_, "<unknown>", "<unknown>", msg)
            ) => msg == "filesystem returned null error message" &&
          ToolInstallError.render(err).contains(msg)
        case other => abort(s"expected normalized ModeApplicationFailed, got $other"))
      assert(!hasStagedInstall(appsDir, "alpha"))

      // 5) replaceInstall -> ReplacementFailed
      val replaceBadReturns: Vector[
        (String, () => Either[InstallFileSystemError.ReplacementFailed, Unit], String)
      ] = Vector(
        (
          "null",
          () => null.asInstanceOf[Either[InstallFileSystemError.ReplacementFailed, Unit]],
          "filesystem returned null"
        ),
        (
          "left-null",
          () => Left(null.asInstanceOf[InstallFileSystemError.ReplacementFailed]),
          "filesystem returned null error"
        ),
        (
          "left-null-message",
          () => Left(InstallFileSystemError.ReplacementFailed(null)),
          "filesystem returned null error message"
        ),
        (
          "right-null",
          () => Right(null).asInstanceOf[Either[InstallFileSystemError.ReplacementFailed, Unit]],
          "filesystem returned null result"
        )
      )
      replaceBadReturns.foreach: (label, reply, expectedMsg) =>
        val fs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def replaceInstall(
              stagedInstall: StagedInstall
          ): Either[InstallFileSystemError.ReplacementFailed, Unit] = reply()
        val res = DirectBinaryInstaller(directCli, fs).installTool(alpha)
        assert(res match
          case Left(ToolInstallError.ReplacementFailed(_, msg)) => msg == expectedMsg
          case other                                            =>
            abort(s"expected ReplacementFailed($expectedMsg) for replace $label, got $other"))
        assert(!hasStagedInstall(appsDir, "alpha"))

      // 6) createLocalSymlink returning Right(null) -> SymlinkFailed
      val localSymlinkTool = directTool(
        alphaDir,
        symlinks = Vector(ResolvedSymlink("bin/a", "bin/alpha", SymlinkPrivilege.User))
      )
      val localLinkFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def createLocalSymlink(
            installRoot: Path,
            path: Path,
            target: Path
        ): Either[String, Unit] = Right(null).asInstanceOf[Either[String, Unit]]
      val localLinkRes = SymlinkInstaller.create(
        policy,
        localSymlinkTool,
        RecordingCommandExecutor(),
        SudoCredentialProvider.unavailable,
        localLinkFs
      )
      assert(localLinkRes match
        case Left(ToolInstallError.SymlinkFailed(_, _, _, msg)) => msg ==
            "filesystem returned null result"
        case other => abort(s"expected SymlinkFailed for local symlink Right(null), got $other"))

      // 7) CommandExecutor returning Right(null) -> SymlinkFailed on both probe and sudo ln
      val sudoLinkTool = directTool(
        Files.createDirectories(appsDir.resolve("sudo-alpha")),
        symlinks = Vector(
          ResolvedSymlink(
            tempRoot.resolve("sudo-bin/alpha").toString,
            "bin/alpha",
            SymlinkPrivilege.Sudo
          )
        )
      )
      val sudoPolicy = policy.copy(allowSudoSymlinks = binstaller.config.PolicyOverride.Enabled)
      val probeRightNullExec = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          Right(null).asInstanceOf[Either[CommandExecutionError, Unit]]
      val probeRes = SymlinkInstaller.create(
        sudoPolicy,
        sudoLinkTool,
        probeRightNullExec,
        SudoCredentialProvider.unavailable,
        InstallFileSystem.nio
      )
      assert(probeRes match
        case Left(ToolInstallError.SymlinkFailed(_, _, _, msg)) =>
          msg.contains("command executor returned null result")
        case other => abort(s"expected SymlinkFailed for probe Right(null), got $other"))

      val issuedPassword  = SudoPassword.fromString("sudo-right-null-secret")
      val lnCreds         = RecordingSudoCredentialProvider(Right(issuedPassword))
      val lnRightNullExec = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          if spec.argv.contains("true") then
            Left(CommandExecutionError(spec, "sudo password required", Some(1)))
          else Right(null).asInstanceOf[Either[CommandExecutionError, Unit]]
      val lnRes = SymlinkInstaller.create(
        sudoPolicy,
        sudoLinkTool,
        lnRightNullExec,
        lnCreds,
        InstallFileSystem.nio
      )
      assert(lnRes match
        case Left(ToolInstallError.SymlinkFailed(_, _, _, msg)) =>
          msg.contains("command executor returned null result")
        case other => abort(s"expected SymlinkFailed for sudo ln Right(null), got $other"))
      assert(lnCreds.requests.size == 1)
      val destroyedErr = assertThrows[IllegalStateException]:
        issuedPassword.secret.writeLineTo(new java.io.ByteArrayOutputStream())
      assert(Option(destroyedErr.getMessage).exists(_.contains("destroyed")))
