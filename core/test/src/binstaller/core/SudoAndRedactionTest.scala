package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege
import utest.*

import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Symlink creation, sudo credential handling, and redaction of sensitive values. */
object SudoAndRedactionTest extends TestSuite with CoreTestSupport:

  /** Run only the symlink step, under a policy that allows sudo symlinks. */
  private def createSymlinks(
      tool: ResolvedTool,
      commandExecutor: CommandExecutor
  ): Either[ToolInstallError, Unit] = SymlinkInstaller.create(
    ResolvedPolicy.restricted(tool.installDir).copy(allowSudoSymlinks = PolicyOverride.Enabled),
    tool,
    commandExecutor,
    SudoCredentialProvider.unavailable
  )

  private final class RecordingPipeStream(
      chunks: Vector[Array[Byte]],
      onAvailableAfterChunks: () => Int = () => 1,
      onReadAfterChunks: () => Int = () => -1
  ) extends InputStream:
    private var chunkIndex = 0
    private var offset     = 0
    val closed             = AtomicBoolean(false)

    override def available(): Int =
      if chunkIndex < chunks.size then chunks(chunkIndex).length - offset
      else onAvailableAfterChunks()

    override def read(): Int =
      val single = Array.ofDim[Byte](1)
      if read(single, 0, 1) <= 0 then -1 else single(0) & 0xff

    override def read(buffer: Array[Byte], off: Int, len: Int): Int =
      if chunkIndex >= chunks.size then onReadAfterChunks()
      else
        val current = chunks(chunkIndex)
        val count   = len.min(current.length - offset)
        System.arraycopy(current, offset, buffer, off, count)
        offset += count
        if offset >= current.length then
          chunkIndex += 1
          offset = 0
        count

    override def close(): Unit = closed.set(true)

  val tests: Tests = Tests:
    test("sudo password requests stay serialized after parallel downloads"):
      val tempRoot = tempDirectory("core-parallel-sudo")
      val config   = writeConfig(tempRoot, twoSudoToolYaml(tempRoot))
      val client   = ConcurrentTrackingDownloadClient(
        Vector("https://example.invalid/alpha", "https://example.invalid/beta")
      )
      val credentials = ConcurrentTrackingSudoCredentialProvider()
      val service     = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(
          client,
          InstallFileSystem.nio,
          PasswordPromptCommandExecutor(),
          credentials
        ),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val result = service.apply(applyOptions(config).copy(applyParallelism = parallelism(2)))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(client.maxInFlight >= 2)
      assert(credentials.maxInFlight == 1)
      assert(credentials.toolNames == Vector("alpha", "beta"))

    test("production runtime-variable allowlist produces no redactions"):
      // Guards the documented invariant that redaction is empty in production: every allowlisted
      // env name is non-secret, so none is redacted (control scrubbing in display() is the
      // always-on protection).
      val allowlisted =
        RuntimeTemplateEnvironment.allowed.map(name => name -> "some-non-secret-value").toMap
      assert(
        SensitiveValueRedactions.fromRuntimeVariables(allowlisted) == SensitiveValueRedactions.empty
      )

    test("sensitive-name substrings and the length threshold drive runtime-variable redaction"):
      // One row per marker isSensitiveName matches on: the uppercased name contains the marker
      // and the value meets the >= 4 length floor. The last row pins case-insensitivity.
      val sensitiveNames = Vector(
        "GH_TOKEN",
        "SERVICE_SECRET",
        "DB_PASSWORD",
        "SUDO_PASS",
        "APP_API_KEY",
        "AWS_ACCESS_KEY_ID",
        "TLS_PRIVATE_KEY",
        "CLIENT_CREDENTIAL",
        "PROXY_AUTHORIZATION",
        "AUTH_BEARER",
        "APP_SESSION",
        "HTTP_COOKIE",
        "lowercase_token"
      )
      sensitiveNames.foreach: name =>
        val value      = s"value-for-$name"
        val redactions = SensitiveValueRedactions.fromRuntimeVariables(Map(name -> value))
        assert(redactions.values == Vector(value))

      // A marker-free name, and a marked name whose value is under the length floor, stay out.
      assert(SensitiveValueRedactions.fromRuntimeVariables(Map(
        "HOME"        -> "/home/test",
        "SHORT_TOKEN" -> "abc"
      )).values.isEmpty)

    test("overlapping sensitive values redact longest-first without leaving a suffix"):
      // "shared-secret" is a prefix of "shared-secret-suffix": redacting the shorter first would
      // turn the longer into "<redacted>-suffix", leaking its tail. The constructor sorts
      // longest-first so the whole longer value is consumed in one replacement.
      val redactions = SensitiveValueRedactions.fromRuntimeVariables(Map(
        "FIRST_TOKEN"  -> "shared-secret",
        "SECOND_TOKEN" -> "shared-secret-suffix"
      ))

      assert(redactions.redact("auth shared-secret-suffix!") == "auth <redacted>!")

    test("apply errors redact sensitive runtime values and scrub terminal controls"):
      val tempRoot = tempDirectory("core-error-redact")
      val appsDir  = tempRoot.resolve("apps")
      val secret   = "secret-token-value"
      val plan     = ResolvedPlan(
        ResolvedPolicy.restricted(appsDir.toString),
        Vector(directTool(appsDir.resolve("alpha")).copy(download =
          ResolvedDownload(
            url = s"https://example.invalid/$secret/alpha",
            filename = "alpha",
            checksum = None,
            archive = None
          )
        )),
        SensitiveValueRedactions(Vector(secret))
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.failure(s"network \u001b[31m failure for $secret"),
        InstallFileSystem.nio
      )

      val result = installer.installPlan(plan)
      val output = result.lines.mkString("\n")

      assert(result.status == InstallerRunStatus.Failed)
      assert(!output.contains(secret))
      assert(!output.contains("\u001b"))
      assert(output.contains("<redacted>"))

    test("local symlinks are created under installDir with targets resolved from installDir"):
      val tempRoot   = tempDirectory("core-local-symlink")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )
      val tool = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("bin/a", "bin/alpha", SymlinkPrivilege.User))
      )

      val result = installer.installTool(tool)

      assertInstallSuccess(result, installDir.toString)
      assert(Files.isSymbolicLink(installDir.resolve("bin/a")))
      assert(Files.readSymbolicLink(installDir.resolve("bin/a")) ==
        installDir.toAbsolutePath.normalize().resolve("bin/alpha"))

    test("apply refuses a local symlink path that is not relative to installDir"):
      val installDir = Path.of("/nonexistent/apps/alpha")
      val tool       = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("/nonexistent/bin/a", "bin/alpha", SymlinkPrivilege.User))
      )

      val result = createSymlinks(tool, RecordingCommandExecutor())

      assert(result == Left(ToolInstallError.StagingFailed(toolName("alpha"), "must be relative")))

    test("apply refuses a symlink target outside installDir"):
      val installDir = Path.of("/nonexistent/apps/alpha")
      val tool       = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("bin/a", "/nonexistent/other", SymlinkPrivilege.User))
      )

      val result = createSymlinks(tool, RecordingCommandExecutor())

      assert(result == Left(ToolInstallError.SymlinkFailed(
        toolName("alpha"),
        "bin/a",
        "/nonexistent/other",
        "symlink target must resolve inside installDir"
      )))

    test("apply refuses a relative sudo symlink path before running sudo"):
      val commandExecutor = RecordingCommandExecutor()
      val tool            = directTool(
        Path.of("/nonexistent/apps/alpha"),
        symlinks = Vector(ResolvedSymlink("bin/alpha-link", "bin/alpha", SymlinkPrivilege.Sudo))
      )

      val result = createSymlinks(tool, commandExecutor)

      assert(result == Left(ToolInstallError.SymlinkFailed(
        toolName("alpha"),
        "bin/alpha-link",
        "bin/alpha",
        "sudo symlink path must be absolute"
      )))
      assert(commandExecutor.commands.isEmpty)

    test("sudo symlink apply requires policy before writes"):
      val tempRoot        = tempDirectory("core-sudo-gate")
      val installDir      = tempRoot.resolve("alpha")
      val commandExecutor = RecordingCommandExecutor()
      val installer       = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio,
        commandExecutor
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString),
        Vector(sudoSymlinkTool(installDir))
      )

      val result = installer.installPlan(plan)

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("policy.allowSudoSymlinks")))
      assert(commandExecutor.commands.isEmpty)
      assert(!Files.exists(installDir))

    test("sudo symlink apply uses structured argv after policy allowance"):
      val tempRoot        = tempDirectory("core-sudo-apply")
      val installDir      = tempRoot.resolve("alpha")
      val commandExecutor = RecordingCommandExecutor()
      val credentials     =
        RecordingSudoCredentialProvider(Right(SudoPassword.fromString("unused-secret")))
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio,
        commandExecutor,
        credentials
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        Vector(sudoSymlinkTool(installDir))
      )

      val result = installer.installPlan(plan)

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(credentials.requests.isEmpty)
      assert(commandExecutor.commands.map(_.argv) == Vector(
        Vector("sudo", "-n", "true"),
        Vector(
          "sudo",
          "-n",
          "ln",
          "-sfn",
          installDir.toAbsolutePath.normalize().resolve("bin/alpha").toString,
          "/usr/local/bin/alpha"
        )
      ))
      assert(commandExecutor.commands.forall(_.env == CommandEnvironment.sudoBaseline))
      assert(commandExecutor.commands.forall(_.cwd != installDir.toAbsolutePath.normalize()))

    test("sudo symlink apply requests credentials when sudo cache is unavailable"):
      val tempRoot        = tempDirectory("core-sudo-credentials")
      val installDir      = tempRoot.resolve("alpha")
      val password        = "core-test-password"
      val commandExecutor =
        SequencedCommandExecutor(Vector(Left("sudo password required"), Right(())))
      val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString(password)))
      val installer   = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio,
        commandExecutor,
        credentials
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        Vector(sudoSymlinkTool(installDir))
      )

      val result = installer.installPlan(plan)

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(credentials.requests == Vector(SudoCredentialRequest(
        toolName("alpha"),
        "/usr/local/bin/alpha",
        installDir.toAbsolutePath.normalize().resolve("bin/alpha").toString,
        s"create sudo symlink /usr/local/bin/alpha -> " +
          installDir.toAbsolutePath.normalize().resolve("bin/alpha").toString
      )))
      assert(commandExecutor.commands.map(_.argv) == Vector(
        Vector("sudo", "-n", "true"),
        Vector(
          "sudo",
          "-S",
          "-p",
          "",
          "ln",
          "-sfn",
          installDir.toAbsolutePath.normalize().resolve("bin/alpha").toString,
          "/usr/local/bin/alpha"
        )
      ))
      assert(!commandExecutor.commands.exists(_.argv.contains(password)))
      assert(!commandExecutor.commands.map(_.toString).exists(_.contains(password)))

    test("sudo credential cancellation fails current operation and continues when policy allows"):
      val tempRoot        = tempDirectory("core-sudo-cancel")
      val alphaInstall    = tempRoot.resolve("alpha")
      val betaInstall     = tempRoot.resolve("beta")
      val commandExecutor = SequencedCommandExecutor(Vector(Left("sudo password required")))
      val credentials     = RecordingSudoCredentialProvider(Left(SudoCredentialError.Canceled))
      val installer       = DirectBinaryInstaller(
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Right("alpha-binary".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta"  -> Right("beta-binary".getBytes(StandardCharsets.UTF_8))
        )),
        InstallFileSystem.nio,
        commandExecutor,
        credentials
      )
      val beta = directTool(betaInstall).copy(name = toolName("beta"))
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString)
          .copy(
            allowSudoSymlinks = PolicyOverride.Enabled,
            continueOnError = PolicyOverride.Enabled
          ),
        Vector(sudoSymlinkTool(alphaInstall), beta)
      )

      val result = installer.installPlan(plan)

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("sudo credentials canceled")))
      assert(result.lines.exists(_.contains("installed beta")))
      assert(credentials.requests.map(_.toolName.value) == Vector("alpha"))

    test("sudo command failure rendering redacts password from diagnostics"):
      val tempRoot        = tempDirectory("core-sudo-redaction")
      val installDir      = tempRoot.resolve("alpha")
      val password        = "super-secret-password"
      val commandExecutor = PasswordLeakingCommandExecutor(password)
      val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString(password)))
      val installer   = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio,
        commandExecutor,
        credentials
      )
      val plan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        Vector(sudoSymlinkTool(installDir))
      )

      val result = installer.installPlan(plan)

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.mkString("\n").contains("<redacted>"))
      assert(!result.lines.mkString("\n").contains(password))
      assert(!commandExecutor.commands.exists(_.argv.contains(password)))
      assert(!commandExecutor.commands.map(_.toString).exists(_.contains(password)))

    test("sudo password is redacted from events and apply state"):
      val tempRoot        = tempDirectory("core-sudo-state-redaction")
      val installDir      = tempRoot.resolve("alpha")
      val stateFile       = "sudo-redaction.state.json"
      val password        = "state-secret-password"
      val commandExecutor = PasswordLeakingCommandExecutor(password)
      val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString(password)))
      val installer   = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio,
        commandExecutor,
        credentials
      )
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = installer,
        stateStore = ApplyStateStore.nio(tempRoot)
      )
      val config   = writeConfig(tempRoot, sudoSymlinkYaml(tempRoot, installDir, stateFile))
      val observer = RecordingInstallerEventObserver()

      val result   = service.applyWithEvents(applyOptions(config), observer)
      val state    = loadState(tempRoot, stateFile)
      val rendered =
        (result.lines ++
          observer.events.map(_.toString) ++
          state.tools.flatMap(_.message)).mkString("\n")

      assert(result.status == InstallerRunStatus.Failed)
      assert(rendered.contains("<redacted>"))
      assert(!rendered.contains(password))
      assert(!commandExecutor.commands.exists(_.argv.contains(password)))

    test("local and sudo symlink creation refuse existing directories at link path"):
      val tempRoot   = tempDirectory("core-symlink-existing-dir")
      val installDir = Files.createDirectory(tempRoot.resolve("alpha"))
      val binDir     = Files.createDirectory(installDir.resolve("bin"))
      val _          = Files.writeString(binDir.resolve("alpha"), "bin")
      val localDir   = Files.createDirectory(binDir.resolve("existing-dir"))

      val localTool = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("bin/existing-dir", "bin/alpha", SymlinkPrivilege.User))
      )
      val localRes = createSymlinks(localTool, RecordingCommandExecutor())
      assert(localRes.left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("existing directory")
        case _                                            => false)
      assert(Files.isDirectory(localDir, java.nio.file.LinkOption.NOFOLLOW_LINKS))

      val sudoDir  = Files.createDirectory(tempRoot.resolve("sudo-existing-dir"))
      val executor = RecordingCommandExecutor()
      val sudoTool = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink(sudoDir.toString, "bin/alpha", SymlinkPrivilege.Sudo))
      )
      val sudoRes = createSymlinks(sudoTool, executor)
      assert(sudoRes.left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("existing directory")
        case _                                            => false)
      assert(executor.commands.isEmpty)

    test("sudo symlink does not prompt for password when sudo -n true fails to spawn or times out"):
      val tempRoot    = tempDirectory("core-sudo-spawn-fail")
      val installDir  = Files.createDirectory(tempRoot.resolve("alpha"))
      val executor    = RecordingCommandExecutor(Left("Cannot run program \"sudo\": ENOENT"))
      val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString("unused")))
      val tool        = sudoSymlinkTool(installDir)

      val result = SymlinkInstaller.create(
        ResolvedPolicy.restricted(installDir.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        tool,
        executor,
        credentials
      )

      assert(result.left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("ENOENT")
        case _                                            => false)
      assert(credentials.requests.isEmpty)
      assert(executor.commands.size == 1)

    test(
      "RenderSafety scrubs Unicode bidi overrides and line separators, and SensitiveValueRedactions has no copy bypass"
    ):
      val bidi      = "safe\u202eevil\u2066iso\u061cal\u200elr\u2028sep\u2029par"
      val displayed = RenderSafety.display(bidi)
      assert(!displayed.contains('\u202e'))
      assert(!displayed.contains('\u2066'))
      assert(!displayed.contains('\u061c'))
      assert(!displayed.contains('\u200e'))
      assert(!displayed.contains('\u2028'))
      assert(!displayed.contains('\u2029'))
      assert(displayed == "safe?evil?iso?al?lr?sep?par")
      assert(RenderSafety.terminalLine(bidi) == displayed)

      val redactions = SensitiveValueRedactions(Vector("tok", "token-secret", ""))
      assert(redactions.values == Vector("token-secret", "tok"))
      assert(redactions.redact("prefix token-secret suffix") == "prefix <redacted> suffix")
      assert(!redactions.isInstanceOf[Product])

    test(
      "Sudo prompt redacts sensitive values and ToolInstallError.render avoids double failed prefix"
    ):
      val tempRoot   = tempDirectory("core-sudo-prompt-redact")
      val secret     = "super-secret-dir-token"
      val installDir = Files.createDirectories(tempRoot.resolve(s"apps-$secret/alpha"))
      val executor   = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          Left(CommandExecutionError(spec, "sudo password required", Some(1)))
      val credentials = RecordingSudoCredentialProvider(Left(SudoCredentialError.Canceled))
      val tool        = sudoSymlinkTool(installDir)
      val redactions  = SensitiveValueRedactions(Vector(secret))

      val result = SymlinkInstaller.create(
        ResolvedPolicy.restricted(installDir.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        tool,
        executor,
        credentials,
        redactions = redactions
      )
      assert(result.isLeft)
      assert(credentials.requests.size == 1)
      assert(!credentials.requests.head.operation.contains(secret))
      assert(credentials.requests.head.operation.contains("<redacted>"))

      val renderedError = ToolInstallError.render(
        ToolInstallError.SudoSymlinkNotAllowed(tool.name),
        redactions
      )
      val terminalLine = TerminalToolResult.line(
        TerminalToolResult.Failed(tool.name, renderedError),
        redactions
      )
      assert(!renderedError.startsWith("failed "))
      assert(terminalLine ==
        s"failed ${tool.name}: sudo symlinks are not allowed by policy.allowSudoSymlinks")

    test("CommandSpec.toString redacts non-allowlisted env values"):
      val secret = "my-secret-env-value"
      val spec   = CommandSpec(
        Vector("sudo", "-n", "true"),
        Path.of("/tmp"),
        Map("PATH" -> "/usr/bin", "MY_TOKEN" -> secret)
      )
      val err = CommandExecutionError(spec, "failed", Some(1))
      assert(!spec.toString.contains(secret))
      assert(spec.toString.contains("MY_TOKEN -> <redacted>"))
      assert(spec.toString.contains("PATH -> /usr/bin"))
      assert(!err.toString.contains(secret))

    test(
      "ProcessCommandExecutor fails fast on non-positive timeout and bounds reparented descendants holding pipes"
    ):
      val tempRoot = tempDirectory("core-cmd-timeout-descendant")
      val zeroRes  = CommandExecutor.processWithTimeout(java.time.Duration.ZERO).run(
        CommandSpec(Vector("sh", "-c", "exit 0"), tempRoot, CommandEnvironment.baseline)
      )
      assert(zeroRes.left.exists(_.message.contains("timed out")))

      val negRes = CommandExecutor.processWithTimeout(java.time.Duration.ofMillis(-50)).run(
        CommandSpec(Vector("sh", "-c", "exit 0"), tempRoot, CommandEnvironment.baseline)
      )
      assert(negRes.left.exists(_.message.contains("timed out")))

      val bgPidFile = tempRoot.resolve("bg.pid")
      val startedAt = System.nanoTime()
      try
        val bgRes = CommandExecutor.processWithTimeout(java.time.Duration.ofSeconds(1)).run(
          CommandSpec(
            Vector(
              "sh",
              "-c",
              "sleep 10 & child=$!; printf '%s\\n' \"$child\" > bg.pid.tmp && mv bg.pid.tmp bg.pid; echo done"
            ),
            tempRoot,
            CommandEnvironment.baseline
          )
        )
        val elapsedMs =
          java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assert(bgRes == Right(()))
        assert(elapsedMs < 5000L)
        assert(Files.exists(bgPidFile))
      finally destroyRecordedPid(bgPidFile)

    test(
      "SymlinkInstaller.createSudoSymlink routes directory and visibility checks through InstallFileSystem"
    ):
      val tempRoot   = tempDirectory("core-sudo-fs-port")
      val installDir = tempRoot.resolve("apps/alpha")
      val linkPath   = tempRoot.resolve("virtual-bin/alpha")
      val tool       = directTool(installDir).copy(
        symlinks = Vector(ResolvedSymlink(linkPath.toString, "bin/alpha", SymlinkPrivilege.Sudo))
      )
      val policy = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
        .copy(allowSudoSymlinks = PolicyOverride.Enabled)

      // 1) Virtual filesystem reports path as directory -> rejected without invoking sudo or disk.
      val dirFs = new StubInstallFileSystem:
        override def isDirectory(path: Path): Boolean = path == linkPath.toAbsolutePath.normalize()

      val executor1 = RecordingCommandExecutor()
      val dirRes    = SymlinkInstaller.create(
        policy,
        tool,
        executor1,
        SudoCredentialProvider.unavailable,
        dirFs
      )
      assert(dirRes.left.exists(_.toString.contains("existing directory")))
      assert(executor1.commands.isEmpty)

      // 2) Virtual filesystem reports non-symlink after sudo ln -> fails verification via port.
      val nonLinkFs = new StubInstallFileSystem:
        override def existsNonSymlink(path: Path): Boolean = path ==
          linkPath.toAbsolutePath.normalize()

      val executor2  = RecordingCommandExecutor()
      val nonLinkRes = SymlinkInstaller.create(
        policy,
        tool,
        executor2,
        SudoCredentialProvider.unavailable,
        nonLinkFs
      )
      assert(nonLinkRes.left.exists(_.toString.contains("not a symbolic link")))
      assert(executor2.commands.nonEmpty)

    test(
      "verifySudoSymlinkIfVisible rejects a regular file left at the sudo link path on real filesystem"
    ):
      val tempRoot   = tempDirectory("core-sudo-postcheck-real")
      val installDir = Files.createDirectory(tempRoot.resolve("alpha"))
      val binDir     = Files.createDirectory(installDir.resolve("bin"))
      val _          = Files.writeString(binDir.resolve("alpha"), "bin")
      val staleFile  = Files.writeString(tempRoot.resolve("sudo-link"), "regular-file")
      val executor   = RecordingCommandExecutor()
      val tool       = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink(staleFile.toString, "bin/alpha", SymlinkPrivilege.Sudo))
      )

      val result = createSymlinks(tool, executor)

      assert(result.left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) =>
          msg.contains("not a symbolic link after sudo ln")
        case _ => false)
      assert(executor.commands.size == 2)
      assert(Files.isRegularFile(staleFile, java.nio.file.LinkOption.NOFOLLOW_LINKS))
      assert(Files.readString(staleFile) == "regular-file")

    test("SymlinkInstaller.create short-circuits after the first symlink failure"):
      val tempRoot   = tempDirectory("core-symlink-short-circuit")
      val installDir = Files.createDirectory(tempRoot.resolve("alpha"))
      val binDir     = Files.createDirectory(installDir.resolve("bin"))
      val _          = Files.writeString(binDir.resolve("alpha"), "bin")
      val firstLink  = tempRoot.resolve("first-sudo-link")
      val secondLink = tempRoot.resolve("second-sudo-link")
      val executor   = SequencedCommandExecutor(Vector(Right(()), Left("ln failed on first")))
      val tool       = directTool(
        installDir,
        symlinks = Vector(
          ResolvedSymlink(firstLink.toString, "bin/alpha", SymlinkPrivilege.Sudo),
          ResolvedSymlink(secondLink.toString, "bin/alpha", SymlinkPrivilege.Sudo)
        )
      )

      val result = createSymlinks(tool, executor)

      assert(result.left.exists:
        case ToolInstallError.SymlinkFailed(_, path, _, msg) =>
          path == firstLink.toAbsolutePath.normalize().toString &&
          msg.contains("ln failed on first")
        case _ => false)
      // Only `sudo -n true` and `sudo -n ln` for the first symlink ran; second was never attempted.
      assert(executor.commands.size == 2)
      assert(!executor.commands.exists(_.argv.contains(secondLink.toString)))

    test(
      "CommandEnvironment handles blank PATH, ProcessCommandExecutor resolves trusted sudo instead of decoy, and timeout reaps child"
    ):
      assert(CommandEnvironment.baselineFor(Map("PATH" -> "")) == Map("PATH" -> "/usr/bin:/bin"))
      assert(CommandEnvironment.baselineFor(Map("PATH" -> "   ")) == Map("PATH" -> "/usr/bin:/bin"))
      assert(CommandEnvironment.baselineFor(Map.empty) == Map("PATH" -> "/usr/bin:/bin"))
      assert(CommandEnvironment.baselineFor(Map("PATH" -> "/custom/bin")) ==
        Map("PATH" -> "/custom/bin"))
      assert(CommandEnvironment.sudoBaseline ==
        Map("PATH" -> CommandEnvironment.trustedSystemPath))

      // Place a decoy `sudo` script in installDir and verify ProcessCommandExecutor uses the
      // resolved trusted sudo executable rather than executing the decoy in cwd/PATH.
      val tempRoot  = tempDirectory("core-trusted-sudo")
      val decoyDir  = Files.createDirectory(tempRoot.resolve("decoy-bin"))
      val decoyMark = tempRoot.resolve("decoy-ran")
      val decoySudo = decoyDir.resolve("sudo")
      Files.writeString(decoySudo, s"#!/bin/sh\necho pwned > '${decoyMark.toString}'\n")
      decoySudo.toFile.setExecutable(true)

      val trustedDir  = Files.createDirectory(tempRoot.resolve("trusted-bin"))
      val trustedMark = tempRoot.resolve("trusted-ran")
      val trustedSudo = trustedDir.resolve("sudo")
      Files.writeString(trustedSudo, s"#!/bin/sh\necho ok > '${trustedMark.toString}'\n")
      trustedSudo.toFile.setExecutable(true)

      val resolved = TrustedExecutables.resolveSudo(Vector(
        tempRoot.resolve("missing/sudo").toString,
        trustedSudo.toString
      ))
      assert(resolved == trustedSudo.toString)
      assert(
        TrustedExecutables.resolve(
          Vector(tempRoot.resolve("missing/tool").toString, trustedDir.toString),
          "fallback-tool"
        ) == "fallback-tool"
      )
      assert(
        TrustedExecutables.resolve(
          Vector(tempRoot.resolve("missing/tool").toString, trustedSudo.toString),
          "fallback-tool"
        ) == trustedSudo.toString
      )

      val executor = ProcessCommandExecutor(
        java.time.Duration.ofSeconds(5),
        resolveSudoExecutable = () => resolved
      )
      val secret = SecretText.fromString("decoy-guard-secret")
      try
        val runRes = executor.run(CommandSpec(
          Vector("sudo", "-S", "true"),
          decoyDir,
          Map("PATH" -> s"${decoyDir.toString}:/usr/bin:/bin"),
          CommandInput.SecretLine(secret)
        ))
        assert(runRes == Right(()))
        assert(Files.exists(trustedMark))
        assert(!Files.exists(decoyMark))
      finally secret.destroy()

      // Timeout kills and reaps a slow child process before returning.
      val pidFile   = tempRoot.resolve("child.pid")
      val startedAt = System.nanoTime()
      try
        val slowRes = CommandExecutor.processWithTimeout(Duration.ofSeconds(1)).run(
          CommandSpec(
            Vector(
              "sh",
              "-c",
              "printf '%s\\n' \"$$\" > child.pid.tmp && mv child.pid.tmp child.pid; exec sleep 30"
            ),
            tempRoot,
            CommandEnvironment.baseline
          )
        )
        val elapsed = Duration.ofNanos(System.nanoTime() - startedAt)
        assert(slowRes.left.exists(_.message.contains("timed out")))
        if !Files.exists(pidFile) then
          abort(
            s"expected child.pid to be created before timeout (elapsed=${elapsed.toMillis}ms, result=$slowRes)"
          )
        val pid = Files.readString(pidFile).trim.toLongOption.getOrElse(
          abort(s"expected numeric PID in child.pid, got '${Files.readString(pidFile)}'")
        )
        assert(processIsDead(pid))
      finally destroyRecordedPid(pidFile)

    test(
      "RenderSafety.envValue scrubs multiline PATH, redacts LC_TOKEN, and CommandSpec/CommandFailureDetails scrub env keys"
    ):
      assert(RenderSafety.envValue("PATH", "/usr/bin\nforged: line") == "/usr/bin forged: line")
      assert(RenderSafety.envValue("LC_ALL", "C.UTF-8") == "C.UTF-8")
      assert(RenderSafety.envValue("LC_TOKEN", "secret-lc-val") == "<redacted>")
      assert(RenderSafety.envValue("LC_PASSWORD", "secret-lc-pass") == "<redacted>")

      val spec = CommandSpec(
        Vector("echo", "hi\nthere"),
        Path.of("/tmp"),
        Map(
          "PATH"             -> "/usr/bin\nforged",
          "LC_TOKEN"         -> "secret-lc-val",
          "BAD\u001b[31mKEY" -> "x"
        )
      )
      val specStr = spec.toString
      assert(!specStr.contains("\n"))
      assert(!specStr.contains("\u001b"))
      assert(!specStr.contains("secret-lc-val"))

      val renderedFailure =
        CommandFailureDetails.render(CommandExecutionError(spec, "boom", Some(1)))
      assert(!renderedFailure.contains("secret-lc-val"))
      assert(!renderedFailure.contains("\u001b"))
      assert(!renderedFailure.linesIterator.exists(_.startsWith("forged")))

    test(
      "signed CDN redirect query tokens never leak into UrlProvenance, ToolInstallError, or progress"
    ):
      val signedFinal =
        "https://objects.example.invalid/bin?X-Amz-Signature=top-sig&X-Amz-Security-Token=tok-99"
      val prov = UrlProvenance(
        initialUrl = "https://example.invalid/release/tool?channel=stable",
        finalUrl = signedFinal,
        redirects = Vector(
          UrlRedirectHop("https://example.invalid/release/tool?channel=stable", signedFinal, 302)
        )
      )
      val suffix      = UrlProvenance.redirectSuffix(Some(prov))
      val detailLines = UrlProvenance.redirectDetailLines("download", Some(prov)).mkString("\n")
      val installErr  = ToolInstallError.render(
        ToolInstallError.DownloadFailed(
          toolName("alpha"),
          prov.initialUrl,
          "HTTP 500",
          Some(prov)
        )
      )
      Vector(suffix, detailLines, installErr).foreach: text =>
        assert(!text.contains("X-Amz-Signature"))
        assert(!text.contains("top-sig"))
        assert(!text.contains("tok-99"))
        assert(text.contains("https://objects.example.invalid/bin"))

    test(
      "SymlinkInstaller defense-in-depth refuses overwriting reserved metadata or declared executables"
    ):
      val tempRoot   = tempDirectory("core-symlink-collision-defense")
      val installDir = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val binDir     = Files.createDirectories(installDir.resolve("bin"))
      Files.writeString(binDir.resolve("alpha"), "alpha-bin")
      Files.writeString(binDir.resolve("beta"), "beta-bin")
      Files.writeString(installDir.resolve(InstalledMetadata.versionFileName), "1.0.0\n")

      val localMetaTool = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink(
          InstalledMetadata.versionFileName,
          "bin/alpha",
          SymlinkPrivilege.User
        ))
      )
      assert(createSymlinks(localMetaTool, RecordingCommandExecutor()).left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("reserved")
        case _                                            => false)
      assert(Files.isRegularFile(
        installDir.resolve(InstalledMetadata.versionFileName),
        java.nio.file.LinkOption.NOFOLLOW_LINKS
      ))

      val execOverwriteTool = directTool(installDir).copy(
        executables = Vector(
          ResolvedExecutable("bin/alpha", None),
          ResolvedExecutable("bin/beta", None)
        ),
        symlinks = Vector(ResolvedSymlink("bin/beta", "bin/alpha", SymlinkPrivilege.User))
      )
      assert(createSymlinks(execOverwriteTool, RecordingCommandExecutor()).left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) =>
          msg.contains("must not overwrite declared executable")
        case _ => false)

      val sudoMetaExecutor = RecordingCommandExecutor()
      val sudoMetaTool     = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink(
          installDir.resolve(InstalledMetadata.checksumFileName).toString,
          "bin/alpha",
          SymlinkPrivilege.Sudo
        ))
      )
      assert(createSymlinks(sudoMetaTool, sudoMetaExecutor).left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("reserved")
        case _                                            => false)
      assert(sudoMetaExecutor.commands.isEmpty)

    test(
      "installWithSudoBarrier with continueOnError disabled discards later prepared stages without replacing or running sudo"
    ):
      val tempRoot  = tempDirectory("core-sudo-barrier-failfast-discard")
      val alphaDir  = Files.createDirectories(tempRoot.resolve("alpha"))
      val betaDir   = Files.createDirectories(tempRoot.resolve("beta"))
      val _         = Files.createDirectories(alphaDir.resolve("bin"))
      val _         = Files.createDirectories(betaDir.resolve("bin"))
      val _         = Files.writeString(alphaDir.resolve("bin/alpha"), "existing-alpha")
      val _         = Files.writeString(betaDir.resolve("bin/beta"), "existing-beta")
      val alphaLink = tempRoot.resolve("sudo-bin/alpha")
      val betaLink  = tempRoot.resolve("sudo-bin/beta")
      val alphaTool = directTool(
        alphaDir,
        symlinks = Vector(ResolvedSymlink(alphaLink.toString, "bin/alpha", SymlinkPrivilege.Sudo))
      )
      val betaTool = directTool(
        betaDir,
        executables = Vector(ResolvedExecutable("bin/beta", None)),
        symlinks = Vector(ResolvedSymlink(betaLink.toString, "bin/beta", SymlinkPrivilege.Sudo))
      ).copy(
        name = toolName("beta"),
        download = ResolvedDownload("https://example.invalid/beta", "beta", None, None)
      )
      val stagedBetaDirs = java.util.concurrent.ConcurrentLinkedQueue[Path]()
      val replacedDirs   = java.util.concurrent.ConcurrentLinkedQueue[Path]()
      val trackingFs     = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def stageDirectBinaryFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            executablePath: String,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          val res = delegate.stageDirectBinaryFromFile(
            installDir,
            createDirectories,
            executablePath,
            artifact
          )
          res.foreach: staged =>
            if installDir.toAbsolutePath.normalize() == betaDir.toAbsolutePath.normalize() then
              val _ = stagedBetaDirs.add(staged.stagingDir)
          res

        override def replaceInstall(
            stagedInstall: StagedInstall
        ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
          val _ = replacedDirs.add(stagedInstall.installDir.toAbsolutePath.normalize())
          delegate.replaceInstall(stagedInstall)

      val executor = SequencedCommandExecutor(Vector(
        Left("sudo password required"),
        Left("ln failed for alpha")
      ))
      val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString("secret")))
      val installer   = DirectBinaryInstaller(
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Right("new-alpha".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta"  -> Right("new-beta".getBytes(StandardCharsets.UTF_8))
        )),
        trackingFs,
        executor,
        credentials
      )
      val policy = ResolvedPolicy.restricted(tempRoot.toString).copy(
        allowSudoSymlinks = PolicyOverride.Enabled,
        continueOnError = PolicyOverride.Disabled
      )
      val plan = ResolvedPlan(policy, Vector(alphaTool, betaTool))

      val result = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = plan.policy,
          redactions = plan.redactions,
          applyParallelism = parallelism(2)
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(stagedBetaDirs.size() == 1)
      val betaStage = stagedBetaDirs.peek()
      assert(!Files.exists(betaStage, java.nio.file.LinkOption.NOFOLLOW_LINKS))
      assert(!hasStagedInstall(tempRoot, "beta"))
      assert(!replacedDirs.contains(betaDir.toAbsolutePath.normalize()))
      assert(Files.readString(betaDir.resolve("bin/beta")) == "existing-beta")
      assert(credentials.requests.map(_.toolName.value) == Vector("alpha"))
      assert(!executor.commands.exists(_.argv.exists(_.contains(betaLink.toString))))

    test(
      "ProcessCommandExecutor caps post-exit pipe drain when a reparented grandchild retains stdio"
    ):
      val tempRoot   = tempDirectory("core-reparented-grandchild-drain")
      val pidFile    = tempRoot.resolve("grandchild.pid")
      val tmpPidFile = tempRoot.resolve("grandchild.pid.tmp")
      // Spawn a subshell that forks `sleep 30` inheriting stdout/stderr, atomically writes the
      // grandchild PID, and exits before the parent shell prints and exits. Waiting for the
      // intermediate subshell guarantees `sleep 30` is spawned, reparented, and recorded without
      // any timing-sensitive sleep.
      val script = s"""(
                      |  sleep 30 </dev/null &
                      |  child=$$!
                      |  printf '%s\\n' "$$child" > '${tmpPidFile.toAbsolutePath}' &&
                      |    mv '${tmpPidFile.toAbsolutePath}' '${pidFile.toAbsolutePath}'
                      |) &
                      |subshell=$$!
                      |wait "$$subshell"
                      |echo parent-done
                      |""".stripMargin
      val executor = CommandExecutor.processWithTimeout(java.time.Duration.ofSeconds(60))
      try
        val start  = System.nanoTime()
        val result = executor.run(CommandSpec(
          Vector("/bin/sh", "-c", script),
          tempRoot,
          CommandEnvironment.baseline
        ))
        val elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000.0
        assert(result.isRight)
        // Must finish within the short post-exit grace window (~2s), far below the 60s timeout.
        assert(elapsedSeconds < 10.0)
        assert(Files.exists(pidFile))
        val pid = scala.util.Try(Files.readString(pidFile).trim.toLong).toOption
        assert(pid.exists(_ > 0L))
      finally
        // Clean up the background sleep grandchild so the test leaves no orphan process.
        Vector(pidFile, tmpPidFile).foreach(destroyRecordedPid)

    test(
      "ProcessCommandExecutor refuses spawning when already interrupted and collapses drain deadline on abnormal exit"
    ):
      val tempRoot   = tempDirectory("core-proc-interrupted-pre-spawn")
      val markerFile = tempRoot.resolve("spawned.marker")
      val executor   = CommandExecutor.processWithTimeout(java.time.Duration.ofSeconds(10))

      // 1) Pre-interrupted thread must throw InterruptedException without spawning child.
      Thread.currentThread().interrupt()
      try
        val _ = assertThrows[InterruptedException]:
          val _ = executor.run(CommandSpec(
            Vector("/bin/sh", "-c", s"touch '${markerFile.toAbsolutePath}'"),
            tempRoot,
            CommandEnvironment.baseline
          ))
      finally
        val _ = Thread.interrupted()
      assert(!Files.exists(markerFile))

      // 2) Destroyed secret triggers abnormal exit during joinRedactedOutput while a reparented
      // grandchild continuously writes to stdout; inner finally must collapse the 2s post-exit
      // drain deadline and close pipes immediately rather than draining for 2s.
      val pidFile    = tempRoot.resolve("writer.pid")
      val tmpPidFile = tempRoot.resolve("writer.pid.tmp")
      val script     = s"""(
                          |  ( while printf 'x\\n' 2>/dev/null; do :; done ) </dev/null &
                          |  child=$$!
                          |  printf '%s\\n' "$$child" > '${tmpPidFile.toAbsolutePath}' &&
                          |    mv '${tmpPidFile.toAbsolutePath}' '${pidFile.toAbsolutePath}'
                          |) &
                          |subshell=$$!
                          |wait "$$subshell"
                          |""".stripMargin
      val destroyedSecret = SecretText.fromString("ephemeral-secret")
      destroyedSecret.destroy()
      try
        val start = System.nanoTime()
        val res   = executor.run(CommandSpec(
          Vector("/bin/sh", "-c", script),
          tempRoot,
          CommandEnvironment.baseline,
          CommandInput.SecretLine(destroyedSecret)
        ))
        val elapsedMillis = java.time.Duration.ofNanos(System.nanoTime() - start).toMillis
        assert(res.left.exists(_.message.contains("secret has been destroyed")))
        assert(elapsedMillis < 1500L)
        assert(Files.exists(pidFile))
        val pid = scala.util.Try(Files.readString(pidFile).trim.toLong).toOption
        assert(pid.exists(_ > 0L))
      finally
        // Clean up the background writer grandchild in case SIGPIPE did not already terminate it.
        Vector(pidFile, tmpPidFile).foreach(destroyRecordedPid)

    test(
      "SudoCredentialError.Unavailable renders redacted/scrubbed diagnostics and respects continueOnError"
    ):
      val tempRoot  = tempDirectory("core-sudo-unavailable")
      val appsDir   = tempRoot.resolve("apps")
      val alphaDir  = appsDir.resolve("alpha")
      val betaDir   = appsDir.resolve("beta")
      val alphaLink = tempRoot.resolve("links/alpha")
      Files.createDirectories(alphaLink.getParent)
      val secret     = "sudo-unavailable-secret-42"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val rawReason  = s"no controlling /dev/tty \u001b[31m\u202e token=$secret"

      val alphaTool = directTool(
        alphaDir,
        symlinks = Vector(ResolvedSymlink(alphaLink.toString, "bin/alpha", SymlinkPrivilege.Sudo))
      ).copy(
        name = toolName("alpha"),
        download = ResolvedDownload("https://example.invalid/alpha", "alpha", None, None),
        executables = Vector(ResolvedExecutable("bin/alpha", None))
      )
      val betaTool = directTool(betaDir).copy(
        name = toolName("beta"),
        download = ResolvedDownload("https://example.invalid/beta", "beta", None, None),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )

      val unavailableProvider = new SudoCredentialProvider:
        def requestSudoPassword(
            request: SudoCredentialRequest
        ): Either[SudoCredentialError, SudoPassword] =
          Left(SudoCredentialError.Unavailable(rawReason))

      val uncachedSudoExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          if spec.argv.contains("true") then
            Left(CommandExecutionError(spec, "auth needed", Some(1)))
          else Right(())

      // 1) Direct SymlinkInstaller returns SudoCredentialsUnavailable and renders redacted/scrubbed details.
      val symlinkOutcome = SymlinkInstaller.create(
        ResolvedPolicy.restricted(appsDir.toString).copy(allowSudoSymlinks =
          PolicyOverride.Enabled
        ),
        alphaTool,
        uncachedSudoExecutor,
        unavailableProvider,
        InstallFileSystem.nio,
        redactions
      )
      val expectedTarget = alphaDir.toAbsolutePath.normalize().resolve("bin/alpha").toString
      val unavailableErr = symlinkOutcome match
        case Left(err: ToolInstallError.SudoCredentialsUnavailable) => err
        case other => abort(s"expected SudoCredentialsUnavailable, got $other")
      assert(unavailableErr.toolName == toolName("alpha"))
      assert(unavailableErr.path == alphaLink.toString)
      assert(unavailableErr.target == expectedTarget)
      assert(unavailableErr.message == rawReason)

      val rendered = ToolInstallError.render(unavailableErr, redactions)
      assert(rendered.contains(s"sudo credentials unavailable for $alphaLink -> $expectedTarget"))
      assert(rendered.contains("  tool: alpha"))
      assert(rendered.contains(s"  path: $alphaLink"))
      assert(rendered.contains(s"  target: $expectedTarget"))
      assert(rendered.contains("  credential: no controlling /dev/tty ?[31m? token=<redacted>"))
      assert(rendered.contains("  suggestion: re-run from an interactive terminal"))
      assert(!rendered.contains(secret))
      assert(!rendered.contains("\u001b"))
      assert(!rendered.contains("\u202e"))

      // 2) continueOnError = Disabled fails fast after alpha's unavailable sudo prompt and skips beta.
      val installer = DirectBinaryInstaller(
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Right("alpha-bin".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta"  -> Right("beta-bin".getBytes(StandardCharsets.UTF_8))
        )),
        InstallFileSystem.nio,
        uncachedSudoExecutor,
        unavailableProvider
      )
      val failFastPolicy = ResolvedPolicy.restricted(appsDir.toString).copy(
        allowSudoSymlinks = PolicyOverride.Enabled,
        continueOnError = PolicyOverride.Disabled
      )
      val failFastResult = installer.installPlanWithContext(
        ResolvedPlan(failFastPolicy, Vector(alphaTool, betaTool), redactions),
        ApplyRunContext(policy = failFastPolicy, redactions = redactions)
      )
      val failFastOutput = failFastResult.lines.mkString("\n")
      assert(failFastResult.status == InstallerRunStatus.Failed)
      assert(failFastOutput.contains("failed alpha: sudo credentials unavailable"))
      assert(failFastOutput.contains("token=<redacted>"))
      assert(!failFastOutput.contains(secret))
      assert(!failFastOutput.contains("\u001b"))
      assert(!Files.exists(betaDir.resolve("bin/beta")))

      // 3) continueOnError = Enabled reports alpha's unavailable sudo error and still installs beta.
      val continuePolicy = failFastPolicy.copy(continueOnError = PolicyOverride.Enabled)
      val continueResult = installer.installPlanWithContext(
        ResolvedPlan(continuePolicy, Vector(alphaTool, betaTool), redactions),
        ApplyRunContext(policy = continuePolicy, redactions = redactions)
      )
      val continueOutput = continueResult.lines.mkString("\n")
      assert(continueResult.status == InstallerRunStatus.Failed)
      assert(continueOutput.contains("failed alpha: sudo credentials unavailable"))
      assert(continueOutput.contains(s"installed beta to $betaDir"))
      assert(!continueOutput.contains(secret))
      assert(Files.readString(betaDir.resolve("bin/beta")) == "beta-bin")

    test(
      "SecretText.redact handles no-match fast path, overlaps, single-char, empty, and destroyed"
    ):
      val secret = SecretText.fromString("aba")
      try
        val noMatch = "nothing here at all"
        assert(secret.redact(noMatch) eq noMatch)

        val falsePrefix = "aaabbb"
        assert(secret.redact(falsePrefix) eq falsePrefix)

        val shorter = "ab"
        assert(secret.redact(shorter) eq shorter)

        assert(secret.redact(null) == null)
        assert(secret.redact("") eq "")
        assert(secret.redact("aba") == "<redacted>")
        assert(secret.redact("aba-middle-aba") == "<redacted>-middle-<redacted>")
        assert(secret.redact("abaaba") == "<redacted><redacted>")
        assert(secret.redact("ababa") == "<redacted>ba")
        assert(secret.redact("aaba") == "a<redacted>")
      finally secret.destroy()

      val afterDestroy = "aba and \u0000\u0000\u0000"
      assert(secret.redact(afterDestroy) eq afterDestroy)

      val prefixOverlap = SecretText.fromString("aab")
      try
        val nearMiss = "aaac"
        assert(prefixOverlap.redact(nearMiss) eq nearMiss)
        assert(prefixOverlap.redact("aaab") == "a<redacted>")
        assert(prefixOverlap.redact("aaabaab") == "a<redacted><redacted>")
      finally prefixOverlap.destroy()

      val singleChar = SecretText.fromString("x")
      try
        val clean = "abc"
        assert(singleChar.redact(clean) eq clean)
        assert(singleChar.redact("x") == "<redacted>")
        assert(singleChar.redact("xx") == "<redacted><redacted>")
        assert(singleChar.redact("axbxc") == "a<redacted>b<redacted>c")
      finally singleChar.destroy()

      val emptySecret = SecretText.fromString("")
      try
        val sample = "unchanged"
        assert(emptySecret.redact(sample) eq sample)
      finally emptySecret.destroy()

    test("CommandFailureDetails.render handles null errors, specs, fields, and outputs safely"):
      val nullErrorRendered = CommandFailureDetails.render(null)
      assert(nullErrorRendered.contains("command: <null>: "))
      assert(nullErrorRendered.contains("  cwd: <null>"))
      assert(nullErrorRendered.contains("  env: <empty>"))

      val nullFieldsRendered = CommandFailureDetails.render(
        CommandExecutionError(null, null, null, null)
      )
      assert(nullFieldsRendered.contains("  command: <null>"))
      assert(nullFieldsRendered.contains("  env: <empty>"))

      val nullSpecFieldsRendered = CommandFailureDetails.render(
        CommandExecutionError(
          CommandSpec(null, null, null, null),
          null,
          None,
          CommandOutput(null, null)
        )
      )
      assert(nullSpecFieldsRendered.contains("  command: <null>"))
      assert(nullSpecFieldsRendered.contains("  cwd: <null>"))
      assert(nullSpecFieldsRendered.contains("  env: <empty>"))

      val nullElementsSpec = CommandSpec(
        argv = Vector("sudo", null),
        cwd = null,
        env = Map((null: String) -> "hidden-secret", "PATH" -> null),
        input = CommandInput.SecretLine(null)
      )
      val renderedWithNullElems = CommandFailureDetails.render(
        context = null,
        spec = nullElementsSpec,
        message = "failed",
        exitCode = Some(1),
        output = CommandOutput(null, "err-line\n")
      )
      assert(renderedWithNullElems.contains("command: 'sudo' <null>: failed"))
      assert(renderedWithNullElems.contains("  exit code: 1"))
      assert(renderedWithNullElems.contains("  stderr: err-line"))
      assert(renderedWithNullElems.contains("<null>=<redacted>"))
      assert(!renderedWithNullElems.contains("hidden-secret"))

    test(
      "throwing CommandExecutor, SudoCredentialProvider, and symlink InstallFileSystem stay contained and redact sudo password"
    ):
      val tempRoot = tempDirectory("core-throwing-sudo-ports")
      val appsDir  = Files.createDirectories(tempRoot.resolve("apps"))
      val alphaDir = appsDir.resolve("alpha")
      val betaDir  = appsDir.resolve("beta")
      val alpha    = sudoSymlinkTool(alphaDir)
      val beta     = directTool(betaDir).copy(
        name = toolName("beta"),
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val continuePolicy = ResolvedPolicy.restricted(appsDir.toString).copy(
        allowSudoSymlinks = PolicyOverride.Enabled,
        continueOnError = PolicyOverride.Enabled
      )
      val client = RoutingBinaryDownloadClient(Map(
        alpha.download.url -> Right("alpha-bin".getBytes(StandardCharsets.UTF_8)),
        beta.download.url  -> Right("beta-bin".getBytes(StandardCharsets.UTF_8))
      ))

      // 1) Throwing CommandExecutor on password-fed sudo command redacts password BEFORE destroy()
      //    and stays contained under continueOnError so beta still installs.
      val secretPassword   = "thrown-sudo-secret-9988"
      val throwingExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          if spec.argv.contains("true") then
            Left(CommandExecutionError(spec, "sudo password required", Some(1)))
          else throw new RuntimeException(s"executor crashed with password $secretPassword")
      val credentials =
        RecordingSudoCredentialProvider(Right(SudoPassword.fromString(secretPassword)))
      val execInstaller = DirectBinaryInstaller(
        client,
        InstallFileSystem.nio,
        throwingExecutor,
        credentials
      )
      val execResult = execInstaller.installPlan(
        ResolvedPlan(continuePolicy, Vector(alpha, beta))
      )
      val execOutput = execResult.lines.mkString("\n")
      assert(execResult.status == InstallerRunStatus.Failed)
      assert(execOutput.contains("failed alpha: symlink"))
      assert(execOutput.contains("executor crashed with password <redacted>"))
      assert(!execOutput.contains(secretPassword))
      assert(Files.readString(betaDir.resolve("bin/beta")) == "beta-bin")

      // 2) Throwing CommandExecutor on cached credential check (`sudo -n true`) fails as
      //    SymlinkFailed without prompting for credentials.
      val checkThrowExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          throw new RuntimeException("spawn probe crashed")
      val unusedCredentials =
        RecordingSudoCredentialProvider(Right(SudoPassword.fromString("unused")))
      val checkRes = SymlinkInstaller.create(
        continuePolicy,
        alpha,
        checkThrowExecutor,
        unusedCredentials,
        InstallFileSystem.nio
      )
      assert(checkRes.left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("spawn probe crashed")
        case _                                            => false)
      assert(unusedCredentials.requests.isEmpty)

      // 3) Throwing SudoCredentialProvider stays contained as SudoCredentialsUnavailable under
      //    continueOnError so beta still installs.
      val appsDir2       = Files.createDirectories(tempRoot.resolve("apps-cred-throw"))
      val alpha2         = sudoSymlinkTool(appsDir2.resolve("alpha"))
      val beta2          = beta.copy(installDir = appsDir2.resolve("beta").toString)
      val promptExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          Left(CommandExecutionError(spec, "auth needed", Some(1)))
      val throwingCredentials = new SudoCredentialProvider:
        def requestSudoPassword(
            request: SudoCredentialRequest
        ): Either[SudoCredentialError, SudoPassword] =
          throw new RuntimeException("tty prompt exploded")
      val credInstaller = DirectBinaryInstaller(
        client,
        InstallFileSystem.nio,
        promptExecutor,
        throwingCredentials
      )
      val credResult = credInstaller.installPlan(
        ResolvedPlan(continuePolicy.copy(appsDir = appsDir2.toString), Vector(alpha2, beta2))
      )
      val credOutput = credResult.lines.mkString("\n")
      assert(credResult.status == InstallerRunStatus.Failed)
      assert(credOutput.contains("failed alpha: sudo credentials unavailable"))
      assert(credOutput.contains("tty prompt exploded"))
      assert(Files.readString(appsDir2.resolve("beta/bin/beta")) == "beta-bin")

      // 4) Throwing createLocalSymlink, isDirectory, and existsNonSymlink stay contained as
      //    SymlinkFailed.
      val localTool = directTool(
        alphaDir,
        symlinks = Vector(ResolvedSymlink("bin/a", "bin/alpha", SymlinkPrivilege.User))
      )
      val throwingLocalFs = new StubInstallFileSystem:
        override def createLocalSymlink(installRoot: Path, path: Path, target: Path) =
          throw new RuntimeException("local symlink boom")
      assert(SymlinkInstaller.create(
        continuePolicy,
        localTool,
        RecordingCommandExecutor(),
        SudoCredentialProvider.unavailable,
        throwingLocalFs
      ).left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("local symlink boom")
        case _                                            => false)

      val throwingDirFs = new StubInstallFileSystem:
        override def isDirectory(path: Path): Boolean =
          throw new RuntimeException("isDirectory boom")
      assert(SymlinkInstaller.create(
        continuePolicy,
        alpha,
        RecordingCommandExecutor(),
        SudoCredentialProvider.unavailable,
        throwingDirFs
      ).left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("isDirectory boom")
        case _                                            => false)

      val throwingExistsFs = new StubInstallFileSystem:
        override def existsNonSymlink(path: Path): Boolean =
          throw new RuntimeException("existsNonSymlink boom")
      assert(SymlinkInstaller.create(
        continuePolicy,
        alpha,
        RecordingCommandExecutor(),
        SudoCredentialProvider.unavailable,
        throwingExistsFs
      ).left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) => msg.contains("existsNonSymlink boom")
        case _                                            => false)

    test(
      "SymlinkInstaller redacts sudo password even when custom CommandExecutor returns null spec or CommandInput.Empty"
    ):
      val tempRoot   = tempDirectory("core-sudo-custom-executor-redaction")
      val installDir = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val policy     = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
        .copy(allowSudoSymlinks = PolicyOverride.Enabled)
      val tool     = sudoSymlinkTool(installDir)
      val password = "custom-exec-sudo-secret-7744"

      def leakingExecutor(
          errorSpecFor: CommandSpec => CommandSpec
      ): CommandExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          if spec.argv.contains("true") then
            Left(CommandExecutionError(spec, "sudo password required", Some(1)))
          else
            Left(CommandExecutionError(
              spec = errorSpecFor(spec),
              message = s"ln failed with password $password",
              exitCode = Some(1),
              output = CommandOutput(
                stdout = s"stdout leaked $password",
                stderr = s"stderr leaked $password"
              )
            ))

      val cases: Vector[(String, CommandSpec => CommandSpec)] = Vector(
        ("null spec", _ => null),
        ("CommandInput.Empty", _.copy(input = CommandInput.Empty))
      )
      cases.foreach: (label, errorSpecFor) =>
        val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString(password)))
        val result      = SymlinkInstaller.create(
          policy,
          tool,
          leakingExecutor(errorSpecFor),
          credentials,
          InstallFileSystem.nio
        )
        val message = result match
          case Left(ToolInstallError.SymlinkFailed(_, _, _, rendered)) => rendered
          case other => abort(s"expected SymlinkFailed for $label, got $other")
        assert(message.contains("ln failed with password <redacted>"))
        assert(message.contains("stdout leaked <redacted>"))
        assert(message.contains("stderr leaked <redacted>"))
        assert(!message.contains(password))

      // Tool with no symlinks short-circuits without touching commandExecutor or credentials.
      val noSymlinkTool = directTool(installDir, symlinks = Vector.empty)
      val unusedExec    = RecordingCommandExecutor()
      val unusedCreds   = RecordingSudoCredentialProvider(Right(SudoPassword.fromString("unused")))
      assert(SymlinkInstaller.create(policy, noSymlinkTool, unusedExec, unusedCreds) == Right(()))
      assert(unusedExec.commands.isEmpty)
      assert(unusedCreds.requests.isEmpty)

    test(
      "BoundedPipeReader keeps exact 65536 bytes unclipped and clips at 65537 bytes with truncation suffix"
    ):
      val truncationSuffix = "\n... output truncated after 65536 bytes ..."
      val exactPayload     = "a" * 65536
      val exactStream      = RecordingPipeStream(
        Vector(exactPayload.getBytes(StandardCharsets.UTF_8))
      )
      val exactOutput = BoundedPipeReader(exactStream, AtomicReference(None)).readAll()
      assert(exactOutput == exactPayload)
      assert(!exactOutput.endsWith(truncationSuffix))
      assert(exactStream.closed.get())

      val overflowPayload = "a" * 65537
      val overflowStream  = RecordingPipeStream(
        Vector(overflowPayload.getBytes(StandardCharsets.UTF_8))
      )
      val overflowOutput = BoundedPipeReader(overflowStream, AtomicReference(None)).readAll()
      assert(overflowOutput == exactPayload + truncationSuffix)
      assert(overflowStream.closed.get())

      val straddleStream = RecordingPipeStream(Vector(
        ("a" * 65530).getBytes(StandardCharsets.UTF_8),
        ("b" * 10).getBytes(StandardCharsets.UTF_8)
      ))
      val straddleOutput = BoundedPipeReader(straddleStream, AtomicReference(None)).readAll()
      assert(straddleOutput == ("a" * 65530) + ("b" * 6) + truncationSuffix)
      assert(straddleStream.closed.get())

    test(
      "BoundedPipeReader stops on IOException from available() or mid-stream read() while preserving captured bytes"
    ):
      val immediateAvailStream = RecordingPipeStream(
        Vector.empty,
        onAvailableAfterChunks = () => throw IOException("stream closed")
      )
      assert(BoundedPipeReader(immediateAvailStream, AtomicReference(None)).readAll() == "")
      assert(immediateAvailStream.closed.get())

      val afterChunkAvailStream = RecordingPipeStream(
        Vector("prefix-avail".getBytes(StandardCharsets.UTF_8)),
        onAvailableAfterChunks = () => throw IOException("pipe broken")
      )
      assert(
        BoundedPipeReader(afterChunkAvailStream, AtomicReference(None)).readAll() == "prefix-avail"
      )
      assert(afterChunkAvailStream.closed.get())

      val midReadStream = RecordingPipeStream(
        Vector("prefix-read".getBytes(StandardCharsets.UTF_8)),
        onReadAfterChunks = () => throw IOException("pipe closed mid-read")
      )
      assert(BoundedPipeReader(midReadStream, AtomicReference(None)).readAll() == "prefix-read")
      assert(midReadStream.closed.get())

    test(
      "BoundedPipeReader stops immediately on expired drainDeadlineNanos under continuous available() > 0"
    ):
      val readCalls  = AtomicInteger(0)
      val busyStream = RecordingPipeStream(
        Vector.empty,
        onAvailableAfterChunks = () => 1024,
        onReadAfterChunks = () =>
          val _ = readCalls.incrementAndGet()
          1
      )
      val expired = AtomicReference[Option[Long]](Some(System.nanoTime() - 1L))
      assert(BoundedPipeReader(busyStream, expired).readAll() == "")
      assert(readCalls.get() == 0)
      assert(busyStream.closed.get())

      val idleChecks = AtomicInteger(0)
      val idleStream = RecordingPipeStream(
        Vector.empty,
        onAvailableAfterChunks = () =>
          val _ = idleChecks.incrementAndGet()
          0
      )
      assert(
        BoundedPipeReader(
          idleStream,
          AtomicReference[Option[Long]](Some(System.nanoTime() - 1L))
        ).readAll() == ""
      )
      assert(idleChecks.get() == 1)
      assert(idleStream.closed.get())

    test(
      "BoundedPipeReader settles after 25ms postExitIdleSettleNanos when pipe remains idle under an active deadline"
    ):
      val idleStream = RecordingPipeStream(
        Vector("idle-settled".getBytes(StandardCharsets.UTF_8)),
        onAvailableAfterChunks = () => 0
      )
      val activeDeadline =
        AtomicReference[Option[Long]](Some(System.nanoTime() + Duration.ofSeconds(5).toNanos))
      val startedAt    = System.nanoTime()
      val output       = BoundedPipeReader(idleStream, activeDeadline).readAll()
      val elapsedNanos = System.nanoTime() - startedAt

      assert(output == "idle-settled")
      assert(elapsedNanos >= Duration.ofMillis(25).toNanos)
      assert(elapsedNanos < Duration.ofSeconds(2).toNanos)
      assert(idleStream.closed.get())

    test(
      "BoundedPipeReader stops on InterruptedException during poll and always closes the input stream"
    ):
      val stream = RecordingPipeStream(
        Vector("before-interrupt".getBytes(StandardCharsets.UTF_8)),
        onAvailableAfterChunks = () =>
          // Interrupt right before returning 0 so sleepPoll observes InterruptedException
          // deterministically without a background-thread timing race.
          Thread.currentThread().interrupt()
          0
      )
      val output =
        try BoundedPipeReader(stream, AtomicReference(None)).readAll()
        finally
          val _ = Thread.interrupted()

      assert(output == "before-interrupt")
      assert(stream.closed.get())
      assert(!Thread.currentThread().isInterrupted)

    test(
      "binstaller plan redacts sensitive runtime variables containing single quotes in symlink commands and checksum provenance"
    ):
      val secret        = "tok'en-secret-42"
      val escapedSecret = secret.replace("'", "'\"'\"'")
      val yaml          = s"""apiVersion: binstaller.io/v1alpha1
                             |kind: BinaryDistributionProfile
                             |metadata:
                             |  name: single-quote-secret-plan
                             |spec:
                             |  policy:
                             |    appsDir: /tmp/apps-$${DEPLOY_TOKEN}
                             |    allowSudoSymlinks: true
                             |  vars: {}
                             |  versions:
                             |    alpha: "1.0.0"
                             |  plan:
                             |    - name: alpha
                             |      kind: binary-tool
                             |      spec:
                             |        versionRef: alpha
                             |        installDir: $${appsDir}/alpha
                             |        download:
                             |          url: https://example.invalid/$${DEPLOY_TOKEN}/alpha
                             |          filename: alpha
                             |          checksum:
                             |            algorithm: sha256
                             |            value: ${"a" * 64}
                             |        executables:
                             |          - path: bin/alpha
                             |        symlinks:
                             |          - path: bin/link-$${DEPLOY_TOKEN}
                             |            target: bin/alpha
                             |          - path: /usr/local/bin/alpha-$${DEPLOY_TOKEN}
                             |            target: bin/alpha
                             |            sudo: true
                             |""".stripMargin
      val service = testResolvingService(
        resolutionOptions = ResolutionOptions(
          Map("DEPLOY_TOKEN" -> secret),
          HostPlatform("linux", "x86_64")
        ),
        profileSource = ProfileSource.yamlText(yaml)
      )

      val result = service.plan(applyOptions(Path.of("inline-single-quote-secret.yaml")))
      val output = result.lines.mkString("\n")

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(!output.contains(secret))
      assert(!output.contains(escapedSecret))
      assert(
        output.contains(
          "[local] ln -sfn '/tmp/apps-<redacted>/alpha/bin/alpha' '/tmp/apps-<redacted>/alpha/bin/link-<redacted>'"
        )
      )
      assert(
        output.contains(
          "[sudo risk] sudo ln -sfn '/tmp/apps-<redacted>/alpha/bin/alpha' '/usr/local/bin/alpha-<redacted>'"
        )
      )

      // PlanRenderer also redacts secrets in checksum provenance and tolerates null plan.redactions.
      val digest         = binstaller.config.Sha256Digest.trusted("b" * 64)
      val discoveredTool = directTool(Path.of("/tmp/apps/alpha")).copy(
        download = ResolvedDownload(
          url = s"https://example.invalid/$secret/alpha",
          filename = "alpha",
          checksum = Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            digest,
            ResolvedChecksumSource.Discovered(
              url = s"https://example.invalid/$secret/SHA256SUMS",
              file = s"alpha-$secret",
              provenance = UrlProvenance(
                initialUrl = s"https://example.invalid/$secret/SHA256SUMS",
                finalUrl = s"https://cdn.example.invalid/$secret/SHA256SUMS",
                redirects = Vector(UrlRedirectHop(
                  s"https://example.invalid/$secret/SHA256SUMS",
                  s"https://cdn.example.invalid/$secret/SHA256SUMS",
                  302
                ))
              )
            )
          )),
          archive = None
        )
      )
      val renderedPlan = PlanRenderer.render(
        ResolvedPlan(
          ResolvedPolicy.restricted("/tmp/apps"),
          Vector(discoveredTool),
          SensitiveValueRedactions(Vector(secret))
        ),
        statePath = None,
        lockedProvenance = None
      )
      val renderedPlanText = renderedPlan.lines.mkString("\n")
      assert(!renderedPlanText.contains(secret))
      assert(
        renderedPlanText.contains("discovered from https://example.invalid/<redacted>/SHA256SUMS")
      )
      assert(
        renderedPlanText.contains("final url: https://cdn.example.invalid/<redacted>/SHA256SUMS")
      )

      // InstalledMetadata.writeChecksumFile rejects null entries/fields upfront before writing headers.
      val validEntry = InstalledFileChecksum("bin/alpha", digest)
      val badInputs  = Vector(
        ("fileChecksums must not contain null entries", Vector(validEntry, null)),
        (
          "fileChecksum.relativePath must not be null",
          Vector(validEntry, InstalledFileChecksum(null, digest))
        ),
        (
          "fileChecksum.sha256 must not be null",
          Vector(validEntry, InstalledFileChecksum("bin/beta", null))
        )
      )
      badInputs.foreach: (expectedMsg, entries) =>
        val writer = java.io.StringWriter()
        val err    = assertThrows[NullPointerException]:
          InstalledMetadata.writeChecksumFile(writer, digest, None, entries)
        assert(Option(err.getMessage).exists(_.contains(expectedMsg)))
        assert(writer.toString.isEmpty)

    test(
      "SudoCredentialRequest redacts sensitive values and scrubs control characters in destinationPath, targetPath, and operation"
    ):
      val secret = "sudo-req-secret-9412"
      // installDir can carry both ISO controls (ESC, newline) and Unicode bidi overrides into
      // targetPath; destinationPath can carry Unicode bidi/line-separator controls past
      // PathSyntaxRules (which checks Character.isISOControl).
      val rawInstallDir = Path.of(s"/tmp/apps-$secret-\u001b[31m\u202e\n/alpha")
      val rawDestPath   = s"/usr/local/bin/alpha-$secret-\u202e\u2028link"
      val tool          = directTool(rawInstallDir).copy(
        symlinks = Vector(ResolvedSymlink(rawDestPath, "bin/alpha", SymlinkPrivilege.Sudo))
      )
      val redactions = SensitiveValueRedactions(Vector(secret))
      val executor   = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          Left(CommandExecutionError(spec, "sudo password required", Some(1)))
      val credentials = RecordingSudoCredentialProvider(Left(SudoCredentialError.Canceled))

      val result = SymlinkInstaller.create(
        ResolvedPolicy.restricted(rawInstallDir.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        tool,
        executor,
        credentials,
        new StubInstallFileSystem,
        redactions
      )

      assert(result.isLeft)
      assert(credentials.requests.size == 1)
      val request        = credentials.requests.head
      val resolvedDest   = Path.of(rawDestPath).toString
      val resolvedTarget = rawInstallDir.toAbsolutePath.normalize().resolve("bin/alpha").toString
      Vector(request.destinationPath, request.targetPath, request.operation).foreach: field =>
        assert(!field.contains(secret))
        assert(!field.contains("\u001b"))
        assert(!field.contains("\u202e"))
        assert(!field.contains("\u2028"))
        assert(!field.contains("\n"))
        assert(field.contains("<redacted>"))
      assert(request.destinationPath == RenderSafety.terminalLine(resolvedDest, redactions))
      assert(request.targetPath == RenderSafety.terminalLine(resolvedTarget, redactions))
      assert(
        request.operation == RenderSafety.terminalLine(
          s"create sudo symlink $resolvedDest -> $resolvedTarget",
          redactions
        )
      )

    test(
      "null, Right(null), and Left(null) returns from SudoCredentialProvider and CommandExecutor stay isolated under continueOnError and persist state"
    ):
      def twoToolContinueYaml(appsDir: Path, stateFile: String): String =
        val alphaDir = appsDir.resolve("alpha")
        val betaDir  = appsDir.resolve("beta")
        s"""apiVersion: binstaller.io/v1alpha1
           |kind: BinaryDistributionProfile
           |metadata:
           |  name: null-port-isolation
           |spec:
           |  policy:
           |    appsDir: "$appsDir"
           |    stateFile: "$stateFile"
           |    allowSudoSymlinks: true
           |    continueOnError: true
           |  versions:
           |    alpha: "1.0.0"
           |    beta: "1.0.0"
           |  plan:
           |    - name: alpha
           |      kind: binary-tool
           |      spec:
           |        versionRef: alpha
           |        installDir: "$alphaDir"
           |        createDirectories:
           |          - bin
           |        download:
           |          url: "https://example.invalid/alpha"
           |          filename: alpha
           |        executables:
           |          - path: bin/alpha
           |        symlinks:
           |          - path: /usr/local/bin/alpha
           |            target: "$alphaDir/bin/alpha"
           |            sudo: true
           |    - name: beta
           |      kind: binary-tool
           |      spec:
           |        versionRef: beta
           |        installDir: "$betaDir"
           |        createDirectories:
           |          - bin
           |        download:
           |          url: "https://example.invalid/beta"
           |          filename: beta
           |        executables:
           |          - path: bin/beta
           |""".stripMargin

      val client = RoutingBinaryDownloadClient(Map(
        "https://example.invalid/alpha" -> Right("alpha-bin".getBytes(StandardCharsets.UTF_8)),
        "https://example.invalid/beta"  -> Right("beta-bin".getBytes(StandardCharsets.UTF_8))
      ))

      def verifyContinueApply(
          label: String,
          executor: CommandExecutor,
          credentials: SudoCredentialProvider,
          expectedLineFragment: String
      ): Unit =
        val tempRoot  = tempDirectory(s"core-null-port-$label")
        val appsDir   = Files.createDirectories(tempRoot.resolve("apps"))
        val stateFile = "apply-state.json"
        val config    = writeConfig(tempRoot, twoToolContinueYaml(appsDir, stateFile))
        val service   = testResolvingService(
          httpTextClient = FakeHttpTextClient(""),
          installer = DirectBinaryInstaller(client, InstallFileSystem.nio, executor, credentials),
          stateStore = ApplyStateStore.nio(appsDir)
        )
        val result   = service.apply(applyOptions(config))
        val state    = loadState(appsDir, stateFile)
        val rendered = result.lines.mkString("\n")
        assert(result.status == InstallerRunStatus.Failed)
        assert(rendered.contains(expectedLineFragment))
        assert(rendered.contains("installed beta"))
        assert(Files.readString(appsDir.resolve("beta/bin/beta")) == "beta-bin")
        val byName = state.tools.map(t => t.name -> t).toMap
        assert(byName(toolName("alpha")).status == ApplyStateToolStatus.Failed)
        assert(byName(toolName("alpha")).message.exists(_.nonEmpty))
        assert(byName(toolName("beta")).status == ApplyStateToolStatus.Completed)

      val promptExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          Left(CommandExecutionError(spec, "sudo password required", Some(1)))

      val badCredentialCases: Vector[(String, () => Either[SudoCredentialError, SudoPassword])] =
        Vector(
          ("cred-null", () => null.asInstanceOf[Either[SudoCredentialError, SudoPassword]]),
          ("cred-right-null", () => Right(null.asInstanceOf[SudoPassword])),
          ("cred-left-null", () => Left(null.asInstanceOf[SudoCredentialError]))
        )
      badCredentialCases.foreach: (label, reply) =>
        val provider = new SudoCredentialProvider:
          def requestSudoPassword(
              request: SudoCredentialRequest
          ): Either[SudoCredentialError, SudoPassword] = reply()
        verifyContinueApply(
          label,
          promptExecutor,
          provider,
          "failed alpha: sudo credentials unavailable"
        )

      val badExecCases: Vector[(String, () => Either[CommandExecutionError, Unit])] = Vector(
        ("null", () => null.asInstanceOf[Either[CommandExecutionError, Unit]]),
        ("left-null", () => Left(null.asInstanceOf[CommandExecutionError]))
      )
      badExecCases.foreach: (label, reply) =>
        // 1) Bad return on `sudo -n true` probe fails alpha without prompting and still installs beta.
        val probeCreds =
          RecordingSudoCredentialProvider(Right(SudoPassword.fromString("unused-probe-secret")))
        val probeExec = new CommandExecutor:
          def run(spec: CommandSpec): Either[CommandExecutionError, Unit] = reply()
        verifyContinueApply(s"exec-probe-$label", probeExec, probeCreds, "failed alpha: symlink")
        assert(probeCreds.requests.isEmpty)

        // 2) Bad return on password-fed `sudo -S ln` fails alpha, destroys password, and installs beta.
        val issuedPassword = SudoPassword.fromString(s"sudo-pw-$label")
        val lnCreds        = RecordingSudoCredentialProvider(Right(issuedPassword))
        val lnExec         = new CommandExecutor:
          def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
            if spec.argv.contains("true") then
              Left(CommandExecutionError(spec, "sudo password required", Some(1)))
            else reply()
        verifyContinueApply(s"exec-ln-$label", lnExec, lnCreds, "failed alpha: symlink")
        assert(lnCreds.requests.size == 1)
        val destroyedErr = assertThrows[IllegalStateException]:
          issuedPassword.secret.writeLineTo(new java.io.ByteArrayOutputStream())
        assert(Option(destroyedErr.getMessage).exists(_.contains("destroyed")))

      // Also verify null exitCode on CommandExecutionError fails cleanly without prompting.
      val nullExitRoot  = tempDirectory("core-null-exit-code")
      val nullExitTool  = sudoSymlinkTool(Files.createDirectories(nullExitRoot.resolve("alpha")))
      val nullExitCreds = RecordingSudoCredentialProvider(Right(SudoPassword.fromString("unused")))
      val nullExitExec  = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          Left(CommandExecutionError(spec, "spawn error with null exitCode", null))
      val nullExitRes = SymlinkInstaller.create(
        ResolvedPolicy.restricted(nullExitRoot.toString)
          .copy(allowSudoSymlinks = PolicyOverride.Enabled),
        nullExitTool,
        nullExitExec,
        nullExitCreds,
        InstallFileSystem.nio
      )
      assert(nullExitRes.left.exists:
        case ToolInstallError.SymlinkFailed(_, _, _, msg) =>
          msg.contains("spawn error with null exitCode")
        case _ => false)
      assert(nullExitCreds.requests.isEmpty)

    test(
      "UrlProvenance.toString, redirect helpers, and ApplyPreflightError redaction block token/newline leaks and null inputs"
    ):
      def assertNpeMessage(expectedMessage: String)(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains(expectedMessage)))

      val signedHop   = "https://cdn.example.invalid/step1\nforged?X-Amz-Signature=mid-sig"
      val signedFinal =
        "https://objects.example.invalid/bin\u001b[31m\nforged?X-Amz-Signature=top-sig&X-Amz-Security-Token=tok-99"
      val prov = UrlProvenance(
        initialUrl = "https://example.invalid/release/tool?channel=stable",
        finalUrl = signedFinal,
        redirects = Vector(
          UrlRedirectHop("https://example.invalid/release/tool?channel=stable", signedHop, 302),
          UrlRedirectHop(signedHop, signedFinal, 307)
        )
      )

      val renderedProv = prov.toString
      assert(!renderedProv.contains("mid-sig"))
      assert(!renderedProv.contains("top-sig"))
      assert(!renderedProv.contains("tok-99"))
      assert(!renderedProv.contains("\n"))
      assert(!renderedProv.contains("\u001b"))
      assert(renderedProv.contains("channel=stable"))
      assert(renderedProv.contains("https://objects.example.invalid/bin"))

      val suffix = UrlProvenance.redirectSuffix(Some(prov))
      assert(!suffix.contains("\n"))
      assert(!suffix.contains("\u001b"))
      assert(!suffix.contains("top-sig"))
      assert(!suffix.contains("mid-sig"))

      val detailLines = UrlProvenance.redirectDetailLines("download", Some(prov))
      assert(detailLines.size == 3)
      detailLines.foreach: line =>
        assert(!line.contains("\n"))
        assert(!line.contains("\u001b"))
        assert(!line.contains("top-sig"))
        assert(!line.contains("mid-sig"))

      // Package-private redirectDetailPairs enforces label, provenance, and Some(null) guards.
      val someNullProv: Option[UrlProvenance] = Some(null)
      assertNpeMessage("label must not be null")(UrlProvenance.redirectDetailPairs(null, None))
      assertNpeMessage("provenance must not be null")(
        UrlProvenance.redirectDetailPairs("download", null)
      )
      assertNpeMessage("provenance must not contain null")(
        UrlProvenance.redirectDetailPairs("download", someNullProv)
      )

      // Malformed null fields/hops stay safe in redirectChainForDisplay and toString.
      val nullRedirectsProv =
        UrlProvenance("https://example.invalid/a", "https://cdn.example.invalid/b?sig=1", null)
      assert(
        UrlProvenance.redirectChainForDisplay(nullRedirectsProv) ==
          "https://example.invalid/a -> https://cdn.example.invalid/b"
      )
      assert(!nullRedirectsProv.toString.contains("sig=1"))

      // ApplyPreflightError.render and ToolInstallError.renderSudoSymlinkNotAllowed redact sensitive values.
      val secretTool = toolName("secret-tool")
      val redactions = SensitiveValueRedactions(Vector("secret-tool"))
      val preflight  = ApplyPreflightError.SudoSymlinkNotAllowed(secretTool)
      val redacted   = ApplyPreflightError.render(preflight, redactions)
      val directCall = ToolInstallError.renderSudoSymlinkNotAllowed(secretTool, redactions)
      assert(!redacted.contains("secret-tool"))
      assert(redacted ==
        "failed <redacted>: sudo symlinks are not allowed by policy.allowSudoSymlinks")
      assert(directCall == redacted)
      assertNpeMessage("toolName must not be null")(
        ToolInstallError.renderSudoSymlinkNotAllowed(null, redactions)
      )

    test("LocalSymlinkPort returning null or Left(null) maps to typed SymlinkFailed"):
      val tempRoot   = tempDirectory("core-local-symlink-null-port")
      val installDir = tempRoot.resolve("alpha")
      val tool       = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("bin/a", "bin/alpha", SymlinkPrivilege.User))
      )
      val policy = ResolvedPolicy.restricted(tempRoot.toString)
      val cases: Vector[(String, () => Either[String, Unit])] = Vector(
        ("null", () => null.asInstanceOf[Either[String, Unit]]),
        ("left-null", () => Left(null.asInstanceOf[String]))
      )

      cases.foreach: (label, reply) =>
        val fs = new StubInstallFileSystem:
          override def createLocalSymlink(
              root: Path,
              linkPath: Path,
              target: Path
          ): Either[String, Unit] = reply()
        val result = SymlinkInstaller.create(
          policy,
          tool,
          RecordingCommandExecutor(),
          SudoCredentialProvider.unavailable,
          fs
        )
        assert(result match
          case Left(ToolInstallError.SymlinkFailed(toolId, _, _, msg)) => toolId == tool.name &&
            msg.contains("null")
          case other => abort(s"expected SymlinkFailed for $label, got $other"))

    test(
      "ChecksumMismatch.source and apply preflight errors redact sensitive values including control characters"
    ):
      val tempRoot    = tempDirectory("core-checksum-preflight-redact")
      val appsDir     = tempRoot.resolve("apps")
      val tabSecret   = "tok\tsecret-123"
      val toolSecret  = "secret-sudo-tool"
      val redactions  = SensitiveValueRedactions(Vector(tabSecret, toolSecret))
      val checksumUrl = s"https://example.invalid/$tabSecret/SHA256SUMS"
      val checksum    = ResolvedChecksum(
        binstaller.config.ChecksumAlgorithm.Sha256,
        digest("0" * 64),
        ResolvedChecksumSource.Discovered(
          checksumUrl,
          s"$tabSecret-file",
          UrlProvenance.direct(checksumUrl)
        )
      )
      val mismatchTool = directTool(appsDir.resolve("alpha"), checksum = Some(checksum))
      val client = FakeBinaryDownloadClient.success("payload".getBytes(StandardCharsets.UTF_8))

      // 1) ToolArtifactPreparer threads redactions into ChecksumMismatch.source before control scrubbing.
      val preparer = ToolArtifactPreparer(client, InstallFileSystem.nio)
      val prepRes  = preparer.downloadAndStage(
        mismatchTool,
        ToolPrepareOptions(
          appsDir = appsDir.toString,
          verboseOutput = VerboseOutput.Disabled,
          redactions = redactions,
          eventContext = InstallerEventContext.start(InstallerEventObserver.none),
          forceInstalled = ForceInstalled.Enabled
        )
      )
      prepRes match
        case Left(mismatch: ToolInstallError.ChecksumMismatch) =>
          assert(!mismatch.source.contains(tabSecret))
          assert(!mismatch.source.contains("secret-123"))
          assert(mismatch.source.contains("<redacted>"))
        case other => abort(s"expected ChecksumMismatch, got $other")

      // 2) Full plan apply also redacts the checksum mismatch source in rendered lines.
      val installer    = DirectBinaryInstaller(client, InstallFileSystem.nio)
      val mismatchPlan = ResolvedPlan(
        ResolvedPolicy.restricted(appsDir.toString),
        Vector(mismatchTool),
        redactions
      )
      val mismatchRun    = installer.installPlan(mismatchPlan)
      val mismatchOutput = mismatchRun.lines.mkString("\n")
      assert(mismatchRun.status == InstallerRunStatus.Failed)
      assert(!mismatchOutput.contains("secret-123"))
      assert(mismatchOutput.contains("<redacted>"))

      // 3) Sudo-symlink preflight failure applies context.redactions in ToolApplyCoordinator.
      val secretSudoTool = sudoSymlinkTool(appsDir.resolve("secret-sudo-tool"))
        .copy(name = toolName(toolSecret))
      val preflightPlan = ResolvedPlan(
        ResolvedPolicy.restricted(appsDir.toString),
        Vector(secretSudoTool),
        redactions
      )
      val preflightRes = installer.installPlan(preflightPlan)
      assert(preflightRes.status == InstallerRunStatus.Failed)
      assert(preflightRes.lines == Vector(
        "failed <redacted>: sudo symlinks are not allowed by policy.allowSudoSymlinks"
      ))
      assert(!preflightRes.lines.mkString("\n").contains(toolSecret))

      // 4) Unredacted preflight output remains byte-identical when no sensitive values match.
      val plainPreflight = installer.installPlan(ResolvedPlan(
        ResolvedPolicy.restricted(appsDir.toString),
        Vector(sudoSymlinkTool(appsDir.resolve("plain"))),
        SensitiveValueRedactions.empty
      ))
      assert(plainPreflight.status == InstallerRunStatus.Failed)
      assert(plainPreflight.lines == Vector(
        "failed alpha: sudo symlinks are not allowed by policy.allowSudoSymlinks"
      ))
