package binstaller.cli

import binstaller.config.Sha256Digest
import binstaller.config.ToolName
import binstaller.core.ApplyParallelism
import binstaller.core.BinaryInstallerService
import binstaller.core.BinaryDownloadArtifact
import binstaller.core.BinaryDownloadClient
import binstaller.core.BinaryDownloadError
import binstaller.core.BinaryDownloadProgress
import binstaller.core.BinaryDownloadProgressObserver
import binstaller.core.BinaryMetadataClient
import binstaller.core.BinaryMetadataError
import binstaller.core.CommandExecutionError
import binstaller.core.CommandExecutor
import binstaller.core.CommandSpec
import binstaller.core.DirectBinaryInstaller
import binstaller.core.DownloadProgressStatus
import binstaller.core.ForceInstalled
import binstaller.core.HttpTextClient
import binstaller.core.HttpTextError
import binstaller.core.HttpTextResponse
import binstaller.core.HostPlatform
import binstaller.core.InstallFileSystem
import binstaller.core.InstallerEventObserver
import binstaller.core.InstallerEvent
import binstaller.core.InstallerOptions
import binstaller.core.InstallerPhase
import binstaller.core.InstallerResult
import binstaller.core.NewerVersionStatus
import binstaller.core.InstallerRunStatus
import binstaller.core.SudoCredentialError
import binstaller.core.SudoCredentialProvider
import binstaller.core.SudoCredentialRequest
import binstaller.core.SudoPassword
import binstaller.core.ToolResultStatus
import binstaller.core.VersionSummaryRow
import binstaller.core.VersionTransition
import binstaller.core.VersionTransitionOutcome
import binstaller.core.LockFileStore
import binstaller.core.LockedApplyMode
import binstaller.core.LockOptions
import binstaller.core.RenderSafety
import binstaller.core.RenderedTerminalLine
import binstaller.core.ResetState
import binstaller.core.ResolutionOptions
import binstaller.core.ToolSelection
import binstaller.core.ApplyStateStore
import binstaller.core.UrlProvenance
import binstaller.core.UrlRedirectHop
import binstaller.core.VerboseOutput
import picocli.CommandLine
import utest.*

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOError
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import scala.jdk.CollectionConverters.*

object CliModuleTest extends TestSuite:

  // Same leak as the core suite had: nothing deleted the temp directories these tests create, so a
  // run left them behind permanently. `CoreTestSupport`'s registry is `private[core]`, so the CLI
  // suite keeps its own rather than widening that.
  private val createdTempDirectories =
    java.util.concurrent.ConcurrentLinkedQueue[java.nio.file.Path]()

  private def tempDirectory(name: String): java.nio.file.Path =
    val directory = Files.createTempDirectory(s"binstaller-$name-")
    val _         = createdTempDirectories.add(directory)
    directory

  private lazy val cliArtifactsDir: Path = tempDirectory("cli-artifacts")

  private[cli] def createTrackedArtifactFile(): Path =
    Files.createTempFile(cliArtifactsDir, "binstaller-cli-download-", ".artifact")

  override def utestAfterAll(): Unit =
    Iterator.continually(createdTempDirectories.poll()).takeWhile(_ != null).foreach(
      deleteRecursively
    )

  private def deleteRecursively(path: java.nio.file.Path): Unit =
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val visitor = new SimpleFileVisitor[Path]:
        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          val _ = scala.util.Try(Files.deleteIfExists(file))
          FileVisitResult.CONTINUE

        override def visitFileFailed(file: Path, exc: IOException): FileVisitResult =
          val _ = scala.util.Try(Files.deleteIfExists(file))
          FileVisitResult.CONTINUE

        override def postVisitDirectory(dir: Path, exc: IOException): FileVisitResult =
          val _ = scala.util.Try(Files.deleteIfExists(dir))
          FileVisitResult.CONTINUE

      val _ = scala.util.Try(Files.walkFileTree(path, visitor))

  val tests: Tests = Tests:
    test("terminal password conversion copies and clears the mutable input buffer"):
      val chars  = "secret".toCharArray
      val result = TerminalSudoCredentialProvider.passwordFromChars(Some(chars))

      assert(result.isRight)
      assert(chars.forall(_ == '\u0000'))

    test("terminal password conversion treats an empty or missing password as canceled"):
      assert(TerminalSudoCredentialProvider.passwordFromChars(Some(Array.emptyCharArray)) ==
        Left(binstaller.core.SudoCredentialError.Canceled))
      assert(TerminalSudoCredentialProvider.passwordFromChars(None) ==
        Left(binstaller.core.SudoCredentialError.Canceled))

    test("help describes the binstaller binary installer"):
      val result = runCli(Vector("--help"))

      assert(result.exitCode == 0)
      assert(result.out.contains("binstaller"))
      assert(result.out.contains("binary installer"))

    test("help renders a styled binstaller logo"):
      val result = runCli(Vector("--help"))
      val plain  = stripAnsi(result.out)

      assert(result.exitCode == 0)
      assert(plain.contains("| |__ (_)_ __  ___| |_ __ _| | | ___ _ __"))
      assert(plain.contains("binary installer"))
      assert(result.out.contains("\u001b["))

    test("help lists supported commands"):
      val result = runCli(Vector("--help"))

      assert(result.out.contains("plan"))
      assert(result.out.contains("apply"))
      assert(result.out.contains("versions"))
      assert(result.out.contains("lock"))

    test("help omits out-of-scope first-class commands"):
      val result = runCli(Vector("--help"))

      assert(!result.out.contains("apt"))
      assert(!result.out.contains("dotfiles"))
      assert(!result.out.contains("Nerd Fonts"))

    test("bare invocation prints usage and exits with a usage error"):
      val result = runCli(Vector.empty)

      assert(result.exitCode == CommandLine.ExitCode.USAGE)
      assert(result.out.contains("Usage:"))
      assert(result.out.contains("plan"))
      assert(result.out.contains("apply"))

    test("version prints the program name and build version"):
      val result = runCli(Vector("--version"))

      assert(result.exitCode == 0)
      assert(result.out.trim.matches("binstaller \\S+"))

    test("every subcommand reports the same version as the root command"):
      val rootVersion = runCli(Vector("--version")).out

      Vector("plan", "apply", "versions", "lock").foreach: command =>
        val result = runCli(Vector(command, "--version"))
        assert(result.exitCode == 0)
        assert(result.out.nonEmpty)
        assert(result.out == rootVersion)

    test("plan help describes non-mutating output"):
      val result = runCli(Vector("plan", "--help"))

      assert(result.exitCode == 0)
      assert(result.out.contains("Render the binary installer plan without changing files."))
      assert(result.out.contains("Default: cwd config.yaml."))

    test("apply help describes apply output and --force-installed"):
      val result     = runCli(Vector("apply", "--help"))
      val normalized = stripAnsi(result.out).replaceAll("\\s+", " ")

      assert(result.exitCode == 0)
      assert(normalized.contains("Apply the binary installer plan."))
      assert(normalized.contains("--force-installed"))
      assert(
        normalized.contains(
          "Reinstall tools even when the installed version and checksum already match."
        )
      )

    test("help follows the CLI output style"):
      val styled    = runCli(Vector("plan", "--help"), outputStyle = CliOutputStyle.Ansi)
      val plain     = runCli(Vector("plan", "--help"), outputStyle = CliOutputStyle.Plain)
      val plainRoot = runCli(Vector("--help"), outputStyle = CliOutputStyle.Plain)

      assert(styled.out.contains("\u001b["))
      assert(plain.out.contains("Usage:"))
      assert(!plain.out.contains("\u001b["))
      assert(!plainRoot.out.contains("\u001b["))

    test("a usage error follows the CLI output style"):
      val styled = runCli(Vector("plan", "--bogus"), outputStyle = CliOutputStyle.Ansi)
      val plain  = runCli(Vector("plan", "--bogus"), outputStyle = CliOutputStyle.Plain)

      assert(styled.exitCode == CommandLine.ExitCode.USAGE)
      assert(styled.err.contains("\u001b["))
      assert(plain.exitCode == CommandLine.ExitCode.USAGE)
      assert(plain.err.contains("--bogus"))
      assert(!plain.err.contains("\u001b["))

    test("plan uses config.yaml from cwd by default"):
      val service = RecordingInstallerService()
      val result  = runCli(Vector("plan"), service)

      assert(result.exitCode == 0)
      assert(service.planOptions.exists(_.configPath == defaultConfigPath))

    test("apply uses config.yaml from cwd by default"):
      val service = RecordingInstallerService()
      val result  = runCli(Vector("apply"), service)

      assert(result.exitCode == 0)
      assert(service.applyOptions.exists(_.configPath == defaultConfigPath))

    test("versions uses config.yaml from cwd by default"):
      val service = RecordingInstallerService()
      val result  = runCli(Vector("versions"), service)

      assert(result.exitCode == 0)
      assert(service.versionsOptions.exists(_.configPath == defaultConfigPath))

    test("lock uses config.yaml from cwd by default"):
      val service = RecordingInstallerService()
      val result  = runCli(Vector("lock"), service)

      assert(result.exitCode == 0)
      assert(service.lockInstallerOptions.exists(_.configPath == defaultConfigPath))

    test("command hierarchy forwards the options owned by each command level"):
      val selectedOptions = InstallerOptions(
        configPath = "profile.yaml",
        statePath = None,
        resetState = ResetState.Disabled,
        verboseOutput = binstaller.core.VerboseOutput.Disabled,
        selection = ToolSelection(Vector("alpha"), Vector("beta"))
      )
      val commonArgs = Vector(
        "--config",
        "profile.yaml",
        "--only",
        "alpha",
        "--skip",
        "beta"
      )
      val lockedOptions = selectedOptions.copy(
        lockPath = "custom.lock.json",
        lockedApply = LockedApplyMode.Enabled
      )
      val cases = Vector(
        CommandOptionsCase(
          Vector("plan") ++ commonArgs ++ Vector("--locked", "--lock-file", "custom.lock.json"),
          _.planOptions,
          lockedOptions
        ),
        CommandOptionsCase(
          Vector("apply") ++ commonArgs ++ Vector(
            "--locked",
            "--lock-file",
            "custom.lock.json",
            "--parallelism",
            "8",
            "--force-installed"
          ),
          _.applyOptions,
          lockedOptions.copy(
            applyParallelism = positiveParallelism(8),
            forceInstalled = ForceInstalled.Enabled
          )
        ),
        CommandOptionsCase(Vector("versions") ++ commonArgs, _.versionsOptions, selectedOptions),
        CommandOptionsCase(Vector("lock") ++ commonArgs, _.lockInstallerOptions, selectedOptions)
      )

      cases.foreach: commandCase =>
        val service = RecordingInstallerService()
        val result  = runCli(commandCase.args, service)

        assert(result.exitCode == 0)
        assert(commandCase.recordedOptions(service).contains(commandCase.expectedOptions))

    test("--verbose is forwarded across plan, apply, versions, and lock commands"):
      val subcommands = Vector(
        ("plan", (s: RecordingInstallerService) => s.planOptions),
        ("apply", (s: RecordingInstallerService) => s.applyOptions),
        ("versions", (s: RecordingInstallerService) => s.versionsOptions),
        ("lock", (s: RecordingInstallerService) => s.lockInstallerOptions)
      )
      subcommands.foreach:
        case (cmd, recorded) =>
          Vector(Vector("--verbose", cmd), Vector(cmd, "--verbose")).foreach: args =>
            val service = RecordingInstallerService()
            val result  = runCli(args, service)
            assert(result.exitCode == 0)
            assert(recorded(service).exists(_.verboseOutput == VerboseOutput.Enabled))

      // End-to-end apply --verbose renders verbose download diagnostics alongside result lines.
      val tempRoot = tempDirectory("cli-apply-verbose")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ProgressBinaryDownloadClient("alpha-binary".getBytes(StandardCharsets.UTF_8)),
          InstallFileSystem.nio
        )
      )
      val applyRes = runCli(
        Vector("apply", "--verbose", "--config", config.toString),
        service,
        CliOutputStyle.Plain
      )
      assert(applyRes.exitCode == 0)
      assert(applyRes.out.contains("verbose alpha: download https://example.invalid/alpha"))
      assert(applyRes.out.contains(s"installed alpha to ${appsDir.resolve("alpha")}"))

    test("a selection flag holding only separators is a usage error, not an empty filter"):
      Vector("--only", "--skip").foreach: flag =>
        val service = RecordingInstallerService()

        val result = runCli(Vector("apply", flag, ","), service)

        assert(result.exitCode == CommandLine.ExitCode.USAGE)
        assert(result.err.contains(s"$flag needs at least one tool name"))
        assert(service.applyOptions.isEmpty)

    test("an empty selection value is a usage error, not an empty tool name"):
      val service = RecordingInstallerService()

      val result = runCli(Vector("plan", "--only", ""), service)

      assert(result.exitCode == CommandLine.ExitCode.USAGE)
      assert(result.err.contains("--only needs at least one tool name"))
      assert(service.planOptions.isEmpty)

    test("a leading separator in a selection value does not become an empty tool name"):
      Vector(" alpha", ",alpha").foreach: value =>
        val service = RecordingInstallerService()

        val result = runCli(Vector("plan", "--only", value, "--skip", value), service)

        assert(result.exitCode == 0)
        assert(service.planOptions.map(_.selection) ==
          Some(ToolSelection(Vector("alpha"), Vector("alpha"))))

    test("repeated selection flags forward each tool name once, in order"):
      val service = RecordingInstallerService()

      val result = runCli(Vector("plan", "--only", "a,b", "--only", "c", "--skip", "x"), service)

      assert(result.exitCode == 0)
      assert(service.planOptions.map(_.selection) ==
        Some(ToolSelection(Vector("a", "b", "c"), Vector("x"))))

    test("repeated selection flags reject empty or separator-only subsequent values"):
      Vector(
        ("apply", "--only", "alpha", ","),
        ("plan", "--skip", "beta", ""),
        ("plan", "--only", "alpha", ""),
        ("apply", "--skip", "beta", " , ")
      ).foreach: (command, flag, valid, invalid) =>
        val service = RecordingInstallerService()
        val result  = runCli(Vector(command, flag, valid, flag, invalid), service)

        assert(result.exitCode == CommandLine.ExitCode.USAGE)
        assert(result.err.contains(s"$flag needs at least one tool name"))
        assert(service.planOptions.isEmpty)
        assert(service.applyOptions.isEmpty)

      // Valid repeated names (including duplicates) still grow the collected list and succeed.
      val duplicateService = RecordingInstallerService()
      val duplicateResult  = runCli(
        Vector("plan", "--only", "alpha", "--only", "alpha"),
        duplicateService
      )
      assert(duplicateResult.exitCode == 0)
      assert(duplicateService.planOptions.map(_.selection) ==
        Some(ToolSelection(Vector("alpha", "alpha"), Vector.empty)))

    test(
      "public CliModule.commandLine flushes non-auto-flushing PrintWriters for output and errors"
    ):
      case class BufferedResult(exitCode: Int, out: String, err: String)

      def executeBuffered(
          service: BinaryInstallerService,
          args: Vector[String]
      ): BufferedResult =
        val outBytes = ByteArrayOutputStream()
        val errBytes = ByteArrayOutputStream()
        // PrintWriter(OutputStream) defaults to autoFlush = false (backed by BufferedWriter).
        val out      = PrintWriter(outBytes)
        val err      = PrintWriter(errBytes)
        val exitCode = CliModule.commandLine(service, out, err).execute(args*)
        BufferedResult(
          exitCode = exitCode,
          out = outBytes.toString(StandardCharsets.UTF_8),
          err = errBytes.toString(StandardCharsets.UTF_8)
        )

      val stubService = StubBinaryInstallerService
      Vector(
        (Vector("plan"), "binstaller plan"),
        (Vector("apply"), "binstaller apply"),
        (Vector("versions"), "binstaller versions"),
        (Vector("lock"), "binstaller lock")
      ).foreach: (args, expectedOut) =>
        val result = executeBuffered(stubService, args)
        assert(result.exitCode == 0)
        assert(result.out.contains(expectedOut))
        assert(result.err.isEmpty)

      val failingService = new BinaryInstallerService:
        override def planWithEvents(
            options: InstallerOptions,
            eventObserver: InstallerEventObserver
        ): InstallerResult = InstallerResult(Vector("plan failed"), InstallerRunStatus.Failed)

        override def applyWithEvents(
            options: InstallerOptions,
            eventObserver: InstallerEventObserver
        ): InstallerResult = InstallerResult(Vector("apply failed"), InstallerRunStatus.Failed)

        override def versions(options: InstallerOptions): InstallerResult =
          InstallerResult(Vector("versions failed"), InstallerRunStatus.Failed)

        override def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult =
          InstallerResult(Vector("lock failed"), InstallerRunStatus.Failed)

      val failed = executeBuffered(failingService, Vector("plan"))
      assert(failed.exitCode == 1)
      assert(failed.out.isEmpty)
      assert(failed.err.contains("plan failed"))

      val usage = executeBuffered(stubService, Vector("apply", "--parallelism", "0"))
      assert(usage.exitCode == CommandLine.ExitCode.USAGE)
      assert(usage.out.isEmpty)
      assert(usage.err.contains("--parallelism must be at least 1, got 0"))

    test("apply forwards state override and reset-state"):
      val service = RecordingInstallerService()
      val result  = runCli(
        Vector(
          "apply",
          "--config",
          "profile.yaml",
          "--state",
          "custom.state.json",
          "--reset-state"
        ),
        service
      )

      assert(result.exitCode == 0)
      assert(service.applyOptions.exists(_.statePath.contains("custom.state.json")))
      assert(service.applyOptions.exists(_.resetState == ResetState.Enabled))

    test("apply rejects a non-positive parallelism with a usage error, not a stack trace"):
      val service = RecordingInstallerService()
      val result  = runCli(Vector("apply", "--parallelism", "0"), service)

      assert(result.exitCode == 2)
      // The complaint belongs on stderr: apply's stdout is meant to be pipeable, and a usage
      // message mixed into that stream corrupts whatever is consuming it.
      assert(result.err.contains("--parallelism must be at least 1, got 0"))
      assert(!result.out.contains("must be at least 1"))
      assert(service.applyOptions.isEmpty)

    test("output style honors NO_COLOR, TERM=dumb, CLICOLOR, and force-color escape hatches"):
      import CliOutputStyle.{Ansi, Plain}
      assert(CliOutputStyle.forProcessOutput(Map.empty, interactive = true) == Ansi)
      assert(CliOutputStyle.forProcessOutput(Map.empty, interactive = false) == Plain)
      assert(CliOutputStyle.forProcessOutput(Map("NO_COLOR" -> ""), interactive = true) == Plain)
      assert(CliOutputStyle.forProcessOutput(Map("TERM" -> "dumb"), interactive = true) == Plain)
      // stdin redirected (non-interactive) but the user forces color:
      assert(CliOutputStyle.forProcessOutput(Map("FORCE_COLOR" -> "1"), interactive = false) ==
        Ansi)
      assert(
        CliOutputStyle.forProcessOutput(Map("CLICOLOR_FORCE" -> "1"), interactive = false) == Ansi
      )
      assert(CliOutputStyle.forProcessOutput(Map("FORCE_COLOR" -> "0"), interactive = false) ==
        Plain)
      assert(CliOutputStyle.forProcessOutput(Map("FORCE_COLOR" -> ""), interactive = false) ==
        Plain)
      assert(CliOutputStyle.forProcessOutput(Map("CLICOLOR_FORCE" -> ""), interactive = false) ==
        Plain)
      assert(CliOutputStyle.forProcessOutput(Map("CLICOLOR_FORCE" -> "0"), interactive = false) ==
        Plain)
      // CLICOLOR=0 disables color on interactive terminals unless forced:
      assert(CliOutputStyle.forProcessOutput(Map("CLICOLOR" -> "0"), interactive = true) == Plain)
      assert(
        CliOutputStyle.forProcessOutput(
          Map("CLICOLOR" -> "0", "CLICOLOR_FORCE" -> "1"),
          interactive = true
        ) == Ansi
      )
      // NO_COLOR wins even against a force request:
      assert(
        CliOutputStyle.forProcessOutput(
          Map("NO_COLOR" -> "", "FORCE_COLOR" -> "1"),
          interactive = true
        ) == Plain
      )

    test("lock forwards lock file path"):
      val service = RecordingInstallerService()
      val result  = runCli(
        Vector(
          "lock",
          "--config",
          "profile.yaml",
          "--lock-file",
          "custom.lock.json"
        ),
        service
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("lock"))
      assert(service.lockOptions.exists(_.outputPath == "custom.lock.json"))

    test("plan prints all example tools in manifest order"):
      val result = runCli(
        Vector("plan", "--config", configExamplePath.toString),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(renderedToolNames(result.out) == exampleToolNames)

    test("plan only selection prints one requested tool"):
      val result = runCli(
        Vector("plan", "--config", configExamplePath.toString, "--only", "yazi"),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("tools: 1"))
      assert(renderedToolNames(result.out) == Vector("yazi"))

    test("plan only selection accepts a comma-separated list in a single flag"):
      val result = runCli(
        Vector("plan", "--config", configExamplePath.toString, "--only", "yazi,lazygit"),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("tools: 2"))
      assert(renderedToolNames(result.out).toSet == Set("yazi", "lazygit"))

    test("plan only selection accepts a space-separated list in a single flag"):
      val result = runCli(
        Vector("plan", "--config", configExamplePath.toString, "--only", "yazi", "lazygit"),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("tools: 2"))
      assert(renderedToolNames(result.out).toSet == Set("yazi", "lazygit"))

    test("plan only selection combines comma-separated values across repeated flags"):
      val result = runCli(
        Vector(
          "plan",
          "--config",
          configExamplePath.toString,
          "--only",
          "yazi,lazygit",
          "--only",
          "neovim"
        ),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("tools: 3"))
      assert(renderedToolNames(result.out).toSet == Set("yazi", "lazygit", "neovim"))

    test("plan skip selection omits the requested tool and preserves order"):
      val result = runCli(
        Vector("plan", "--config", configExamplePath.toString, "--skip", "neovim"),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(renderedToolNames(result.out) == exampleToolNames.filterNot(_ == "neovim"))

    test("plan renders every sudo symlink command and marks sudo risk"):
      val result = runCli(
        Vector("plan", "--config", configExamplePath.toString, "--only", "neovim"),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("sudo risk: YES"))
      assert(result.out.linesIterator.count(_.contains("sudo ln -sfn")) == 5)

    test("versions output shows package summary without URL provenance"):
      val service = testResolvingService(
        httpTextClient = RedirectingHttpTextClient(
          "v1.34.0",
          UrlProvenance(
            "https://dl.k8s.io/release/stable.txt",
            "https://cdn.example.invalid/kubernetes/stable.txt",
            Vector(UrlRedirectHop(
              "https://dl.k8s.io/release/stable.txt",
              "https://cdn.example.invalid/kubernetes/stable.txt",
              302
            ))
          )
        ),
        resolutionOptions = exampleResolutionOptions
      )

      val result = runCli(Vector("versions", "--config", configExamplePath.toString), service)

      assert(result.exitCode == 0)
      assert(result.out.contains("\u001b["))
      val plainOutput = stripAnsi(result.out)
      assert(plainOutput.contains("package"))
      assert(plainOutput.contains("newer version"))
      assert(plainOutput.contains("kubectl"))
      assert(plainOutput.contains("v1.34.0"))
      assert(!plainOutput.contains("https://dl.k8s.io/release/stable.txt"))
      assert(!plainOutput.contains("https://cdn.example.invalid/kubernetes/stable.txt"))
      assert(!plainOutput.contains("final url"))

    test("plain versions output preserves every core-authored line"):
      // Plain output adds no styling, so rebuilding its table from structured rows can only lose
      // information, including successful diagnostics that core appends after the table.
      val awkward = VersionSummaryRow("alpha", "1.0  beta", NewerVersionStatus.UpToDate)
      val result  = InstallerResult(
        Vector(
          "binstaller versions",
          "package  version    newer version",
          "alpha    1.0  beta  -",
          "latest-version lookup completed with one recoverable diagnostic"
        ),
        InstallerRunStatus.Succeeded,
        versionRows = Vector(awkward)
      )

      assert(CliVersionsOutput.colorLines(result, CliOutputStyle.Plain) == result.lines)
      val ansiLines = CliVersionsOutput.colorLines(result, CliOutputStyle.Ansi)
      assert(ansiLines.map(stripAnsi) == CliVersionsOutput.colorLines(result, CliOutputStyle.Plain))

    test("styled versions preserve spaces within a version value"):
      val result = InstallerResult(
        Vector("binstaller versions"),
        InstallerRunStatus.Succeeded,
        versionRows = Vector(VersionSummaryRow("alpha", "1.0  beta", NewerVersionStatus.UpToDate))
      )
      val styled = CliVersionsOutput.colorLines(result, CliOutputStyle.Ansi).mkString("\n")
      val plain  = stripAnsi(styled)

      assert(styled.contains("\u001b["))
      assert(plain.contains("1.0  beta"))
      assert(plain.linesIterator.exists(line => line.startsWith("alpha") && line.endsWith("-")))

    test("styled empty versions selection colors the header row and preserves trailing lines"):
      val emptySelection = InstallerResult(
        Vector(
          "binstaller versions",
          "package  version  newer version",
          "note: all tools skipped"
        ),
        InstallerRunStatus.Succeeded,
        versionRows = Vector.empty
      )
      val ansiLines = CliVersionsOutput.colorLines(emptySelection, CliOutputStyle.Ansi)
      assert(ansiLines.size == 3)
      assert(ansiLines(0).contains("\u001b["))
      assert(ansiLines(1).contains("\u001b["))
      assert(ansiLines(2) == "note: all tools skipped")
      assert(ansiLines.map(stripAnsi) == emptySelection.lines)

      val stubSingleLine = InstallerResult(
        Vector("binstaller versions placeholder for config.yaml"),
        InstallerRunStatus.Succeeded,
        versionRows = Vector.empty
      )
      val styledStub = CliVersionsOutput.colorLines(stubSingleLine, CliOutputStyle.Ansi)
      assert(styledStub.size == 1)
      assert(styledStub.map(stripAnsi) == stubSingleLine.lines)

    test(
      "CliVersionsOutput.colorLines scrubs ANSI/OSC escapes, bidi overrides, and controls while preserving alignment"
    ):
      val dirtyTitle = "binstaller\u001b]0;pwned\u0007 \u001b[31mversions\u202e\nnext\trow\r"
      val dirtyRow   = VersionSummaryRow(
        packageName = "pkg\u001b]0;title\u0007\u202e\n",
        version = "1.0\u001b[31m\t\r\u009b32m",
        newer = NewerVersionStatus.Available("2.0\u001b]0;osc\u0007\u202e\n\u001b[35m")
      )
      val cleanRow = VersionSummaryRow("alpha", "0.9.0", NewerVersionStatus.UpToDate)
      val rows     = Vector(dirtyRow, cleanRow)
      val layout   = VersionSummaryRow.layoutFor(VersionSummaryRow.header +: rows)
      val result   = InstallerResult(
        lines = Vector(dirtyTitle),
        status = InstallerRunStatus.Succeeded,
        versionRows = rows
      )

      val ansiLines = CliVersionsOutput.colorLines(result, CliOutputStyle.Ansi)
      assert(ansiLines.size == 4)
      assert(ansiLines.forall(_.contains("\u001b[")))

      val plainLines = ansiLines.map(stripAnsi)
      val forbidden  = Set('\u001b', '\u0007', '\u009b', '\u202e', '\r', '\n', '\t')
      assert(plainLines.forall(line => !line.exists(forbidden.contains)))
      assert(plainLines(0) == RenderSafety.terminalLine(dirtyTitle))
      assert(plainLines(1) == VersionSummaryRow.renderPlainRow(VersionSummaryRow.header, layout))
      assert(plainLines(2) == VersionSummaryRow.renderPlainRow(dirtyRow, layout))
      assert(plainLines(3) == VersionSummaryRow.renderPlainRow(cleanRow, layout))

      val emptyHeaderResult = InstallerResult(
        lines = Vector(dirtyTitle, "package  version  newer version", "trailing note"),
        status = InstallerRunStatus.Succeeded,
        versionRows = Vector.empty
      )
      val styledEmptyHeader = CliVersionsOutput.colorLines(emptyHeaderResult, CliOutputStyle.Ansi)
      assert(styledEmptyHeader.size == 3)
      assert(stripAnsi(styledEmptyHeader(0)) == RenderSafety.terminalLine(dirtyTitle))
      assert(!stripAnsi(styledEmptyHeader(0)).exists(forbidden.contains))

      val singleLineResult = InstallerResult(
        lines = Vector(dirtyTitle),
        status = InstallerRunStatus.Succeeded,
        versionRows = Vector.empty
      )
      val styledSingle = CliVersionsOutput.colorLines(singleLineResult, CliOutputStyle.Ansi)
      assert(styledSingle.size == 1)
      assert(stripAnsi(styledSingle(0)) == RenderSafety.terminalLine(dirtyTitle))
      assert(!stripAnsi(styledSingle(0)).exists(forbidden.contains))

    test("versions honours --only and reports an unknown tool"):
      // `versions` used to resolve the whole manifest and ignore the selection flags, so a caller
      // passing --only got every tool anyway, with no indication the flag had been dropped.
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        resolutionOptions = exampleResolutionOptions
      )

      val selected = runCli(
        Vector("versions", "--config", configExamplePath.toString, "--only", "kubectl"),
        service
      )

      assert(selected.exitCode == 0)
      val plainSelected = stripAnsi(selected.out)
      assert(plainSelected.contains("kubectl"))
      assert(!plainSelected.contains("helm"))

      val unknown = runCli(
        Vector("versions", "--config", configExamplePath.toString, "--only", "nope"),
        service
      )

      assert(unknown.exitCode == 1)
      assert(unknown.err.contains("unknown tool 'nope'"))

    test("a failed plan, versions or lock run reports its reason on stderr, not stdout"):
      // stdout carries the data a caller redirects: a reason printed there disappears with
      // `>/dev/null` or ends up inside the data file.
      val missing = tempDirectory("cli-missing-config").resolve("missing.yaml")

      Vector("plan", "versions", "lock").foreach: command =>
        val result = runCli(Vector(command, "--config", missing.toString), resolvingService)

        assert(result.exitCode == 1)
        assert(result.err.contains("config read failed"))
        assert(result.out.isEmpty)

    test("a failed apply keeps its report on stdout"):
      // apply's report mixes per-tool results with the failure, so it stays in one stream.
      val missing = tempDirectory("cli-missing-config").resolve("missing.yaml")

      val result = runCli(Vector("apply", "--config", missing.toString), resolvingService)

      assert(result.exitCode == 1)
      assert(result.out.contains("config read failed"))
      assert(result.err.isEmpty)

    test("plan renders local and sudo symlink actions without executing them"):
      val tempRoot = tempDirectory("cli-dry-symlinks")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, noWriteYaml(appsDir, "state.json"))

      val result = runCli(
        Vector("plan", "--config", config.toString),
        resolvingService
      )

      assert(result.exitCode == 0)
      assert(result.out.contains("[local] ln -sfn"))
      assert(result.out.contains("[sudo risk] sudo ln -sfn"))
      assert(!Files.exists(appsDir))

    test("plan does not create install or state paths"):
      val tempRoot  = tempDirectory("cli-test")
      val appsDir   = tempRoot.resolve("apps")
      val stateFile = tempRoot.resolve("state.json")
      val config    = writeConfig(tempRoot, noWriteYaml(appsDir, stateFile.getFileName.toString))
      val service   = resolvingServiceWithStateRoot(tempRoot)

      val planResult = runCli(Vector("plan", "--config", config.toString), service)

      assert(planResult.exitCode == 0)
      assert(!Files.exists(appsDir))
      assert(!Files.exists(stateFile))
      assert(!Files.exists(appsDir.resolve("alpha")))

    test("apply forwards --force-installed and defaults it to disabled"):
      val defaultService = RecordingInstallerService()
      val forcedService  = RecordingInstallerService()

      val defaultResult = runCli(Vector("apply", "--config", "profile.yaml"), defaultService)
      val forcedResult  = runCli(
        Vector("apply", "--config", "profile.yaml", "--force-installed"),
        forcedService
      )

      assert(defaultResult.exitCode == 0)
      assert(defaultService.applyOptions.exists(_.forceInstalled == ForceInstalled.Disabled))
      assert(forcedResult.exitCode == 0)
      assert(forcedService.applyOptions.exists(_.forceInstalled == ForceInstalled.Enabled))

    test("apply renders download progress bar in place with version and summary transition"):
      val tempRoot = tempDirectory("cli-progress")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ProgressBinaryDownloadClient("alpha-binary".getBytes),
          InstallFileSystem.nio
        )
      )

      val result = runCli(
        Vector("apply", "--config", config.toString),
        service
      )

      assert(result.exitCode == 0)
      val plainOutput = stripAnsi(result.out)
      assert(plainOutput.contains("\r⬇ downloading alpha (1.0.0)"))
      assert(plainOutput.contains("[███████████████░░░░░░░░░░░░░░░] 50%"))
      assert(
        plainOutput.contains("\r✅ completed alpha (1.0.0) [██████████████████████████████] 100%")
      )
      assert(!plainOutput.contains("\n⬇ downloading alpha"))
      assert(result.out.contains(fansi.Color.Yellow("alpha").toString))
      assert(result.out.contains(fansi.Color.Magenta("(1.0.0)").toString))
      assert(plainOutput.contains("installed alpha"))
      assert(plainOutput.contains("✨ Summary"))
      assert(plainOutput.contains("✅ installed: 1"))
      assert(plainOutput.contains("🔄 versions:"))
      assert(plainOutput.contains("• alpha: none -> 1.0.0 (installed)"))
      assert(plainOutput.contains("🎉 apply completed successfully"))
      assert(result.out.contains("\u001b["))
      assert(Files.readString(appsDir.resolve("alpha/bin/alpha")) == "alpha-binary")

    test("apply progress row includes distinct filename after version"):
      val tempRoot = tempDirectory("cli-progress-distinct-file")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(
        tempRoot,
        progressYaml(
          appsDir,
          version = "v26.5.6",
          toolName = "yazi",
          downloadUrl = "https://example.invalid/yazi.zip"
        )
      )
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ProgressBinaryDownloadClient("yazi-binary!".getBytes),
          InstallFileSystem.nio
        )
      )

      val result = runCli(Vector("apply", "--config", config.toString), service)

      assert(result.exitCode == 0)
      val plainOutput = stripAnsi(result.out)
      assert(
        plainOutput.contains(
          "\r⬇ downloading yazi (v26.5.6) yazi.zip [███████████████░░░░░░░░░░░░░░░] 50%"
        )
      )
      assert(
        plainOutput.contains(
          "\r✅ completed yazi (v26.5.6) yazi.zip [██████████████████████████████] 100%"
        )
      )

    test("apply plain output omits ANSI and cursor controls while showing version and transitions"):
      val tempRoot = tempDirectory("cli-progress-plain")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ProgressBinaryDownloadClient("alpha-binary".getBytes),
          InstallFileSystem.nio
        )
      )

      val result = runCli(
        Vector("apply", "--config", config.toString),
        service,
        CliOutputStyle.Plain
      )

      assert(result.exitCode == 0)
      assert(!result.out.contains("\u001b["))
      assert(!result.out.contains("\r"))
      assert(
        result.out.contains("✅ completed alpha (1.0.0) [██████████████████████████████] 100%")
      )
      assert(result.out.contains("installed alpha"))
      assert(result.out.contains("✨ Summary"))
      assert(result.out.contains("🔄 versions:"))
      assert(result.out.contains("• alpha: none -> 1.0.0 (installed)"))

    test("apply animates indeterminate progress bars and completes with a full green bar"):
      val tempRoot = tempDirectory("cli-indeterminate-progress")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          IndeterminateProgressBinaryDownloadClient("alpha-binary".getBytes),
          InstallFileSystem.nio
        )
      )

      val result = runCli(Vector("apply", "--config", config.toString), service)

      assert(result.exitCode == 0)
      val plainOutput = stripAnsi(result.out)
      val frame0      = "[██████░░░░░░░░░░░░░░░░░░░░░░░░]"
      val frame1      = "[░██████░░░░░░░░░░░░░░░░░░░░░░░]"
      val frame2      = "[░░██████░░░░░░░░░░░░░░░░░░░░░░]"
      val fullBar     = "[██████████████████████████████]"
      assert(plainOutput.contains(s"\r⬇ downloading alpha (1.0.0) $frame0 0 B"))
      assert(plainOutput.contains(s"\r⬇ downloading alpha (1.0.0) $frame1 4 B"))
      assert(plainOutput.contains(s"\r⬇ downloading alpha (1.0.0) $frame2 8 B"))
      assert(plainOutput.contains(s"\r✅ completed alpha (1.0.0) $fullBar 12 B"))
      val greenFull = s"[${fansi.Color.Green("█" * 30)}]"
      assert(result.out.contains(greenFull))

    test("apply summary reports fresh install, idempotent skip, upgrade, and forced reinstall"):
      val tempRoot  = tempDirectory("cli-version-transitions")
      val appsDir   = tempRoot.resolve("apps")
      val downloads = CountingProgressBinaryDownloadClient(Map(
        "https://example.invalid/alpha-1.0.0" -> "alpha-v1-bin".getBytes,
        "https://example.invalid/alpha-2.0.0" -> "alpha-v2-bin".getBytes
      ))
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(downloads, InstallFileSystem.nio)
      )

      val configV1 = writeConfig(
        tempRoot,
        progressYaml(
          appsDir,
          version = "1.0.0",
          downloadUrl = "https://example.invalid/alpha-1.0.0"
        )
      )

      val fresh = runCli(Vector("apply", "--config", configV1.toString), service)
      assert(fresh.exitCode == 0)
      val freshPlain = stripAnsi(fresh.out)
      assert(downloads.calls == 1)
      assert(freshPlain.contains("✅ installed: 1"))
      assert(freshPlain.contains("⏭ skipped: 0"))
      assert(freshPlain.contains("• alpha: none -> 1.0.0 (installed)"))

      val second = runCli(Vector("apply", "--config", configV1.toString), service)
      assert(second.exitCode == 0)
      val secondPlain = stripAnsi(second.out)
      assert(downloads.calls == 1)
      assert(secondPlain.contains("✅ installed: 0"))
      assert(secondPlain.contains("⏭ skipped: 1"))
      assert(secondPlain.contains("• alpha: 1.0.0 -> 1.0.0 (skipped)"))

      val forced = runCli(
        Vector("apply", "--config", configV1.toString, "--force-installed"),
        service
      )
      assert(forced.exitCode == 0)
      val forcedPlain = stripAnsi(forced.out)
      assert(downloads.calls == 2)
      assert(forcedPlain.contains("✅ installed: 1"))
      assert(forcedPlain.contains("⏭ skipped: 0"))
      assert(forcedPlain.contains("• alpha: 1.0.0 -> 1.0.0 (reinstalled)"))

      val configV2 = writeConfig(
        tempRoot,
        progressYaml(
          appsDir,
          version = "2.0.0",
          downloadUrl = "https://example.invalid/alpha-2.0.0"
        )
      )
      val upgraded = runCli(Vector("apply", "--config", configV2.toString), service)
      assert(upgraded.exitCode == 0)
      val upgradedPlain = stripAnsi(upgraded.out)
      assert(downloads.calls == 3)
      assert(upgradedPlain.contains("✅ installed: 1"))
      assert(upgradedPlain.contains("⏭ skipped: 0"))
      assert(upgradedPlain.contains("• alpha: 1.0.0 -> 2.0.0 (updated)"))
      assert(Files.readString(appsDir.resolve("alpha/bin/alpha")) == "alpha-v2-bin")

    test("summary styles each version transition outcome and scrubs control characters"):
      val summaryEvent = new InstallerEvent.Summary(
        status = InstallerRunStatus.Failed,
        installed = 3,
        failed = 1,
        skipped = 1,
        stateFilePath = None,
        elapsedTime = Duration.ZERO,
        versionTransitions = Vector(
          VersionTransition(
            ToolName.trusted("a"),
            None,
            "1.0.0",
            VersionTransitionOutcome.Installed
          ),
          VersionTransition(
            ToolName.trusted("b"),
            Some("1.0.0"),
            "2.0.0",
            VersionTransitionOutcome.Updated
          ),
          VersionTransition(
            ToolName.trusted("c"),
            Some("1.0.0"),
            "1.0.0",
            VersionTransitionOutcome.Reinstalled
          ),
          VersionTransition(
            ToolName.trusted("d"),
            Some("1.0.0"),
            "1.0.0",
            VersionTransitionOutcome.Skipped
          ),
          VersionTransition(
            ToolName.trusted("e"),
            Some("1.0.0\u001b[31m"),
            "2.0.0\nnext",
            VersionTransitionOutcome.Failed
          )
        )
      )

      val ansiLines  = CliApplyOutput.summary(summaryEvent, CliOutputStyle.Ansi)
      val plainLines = CliApplyOutput.summary(summaryEvent, CliOutputStyle.Plain)

      assert(
        ansiLines.exists(_.contains(fansi.Color.Green("• a: none -> 1.0.0 (installed)").toString))
      )
      assert(
        ansiLines.exists(_.contains(fansi.Color.Cyan("• b: 1.0.0 -> 2.0.0 (updated)").toString))
      )
      assert(
        ansiLines.exists(
          _.contains(fansi.Color.Magenta("• c: 1.0.0 -> 1.0.0 (reinstalled)").toString)
        )
      )
      assert(
        ansiLines.exists(_.contains(fansi.Color.Yellow("• d: 1.0.0 -> 1.0.0 (skipped)").toString))
      )
      assert(
        ansiLines.exists(
          _.contains(fansi.Color.Red("• e: 1.0.0?[31m -> 2.0.0 next (failed)").toString)
        )
      )

      val joinedPlain = plainLines.mkString("\n")
      assert(!joinedPlain.contains("\u001b["))
      assert(joinedPlain.contains("  🔄 versions:"))
      assert(joinedPlain.contains("    • a: none -> 1.0.0 (installed)"))
      assert(joinedPlain.contains("    • b: 1.0.0 -> 2.0.0 (updated)"))
      assert(joinedPlain.contains("    • c: 1.0.0 -> 1.0.0 (reinstalled)"))
      assert(joinedPlain.contains("    • d: 1.0.0 -> 1.0.0 (skipped)"))
      assert(joinedPlain.contains("    • e: 1.0.0?[31m -> 2.0.0 next (failed)"))

    test("CliModule.commandLine and CliModule.run fail fast on null arguments"):
      val out = java.io.PrintWriter(java.io.StringWriter())
      val err = java.io.PrintWriter(java.io.StringWriter())
      val svc = RecordingInstallerService()
      def assertNpeContains(fragment: String)(thunk: => Any): Unit =
        val ex = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(ex.getMessage).exists(_.contains(fragment)))
      assertNpeContains("service")(CliModule.commandLine(null, out, err))
      assertNpeContains("out")(CliModule.commandLine(svc, null, err))
      assertNpeContains("err")(CliModule.commandLine(svc, out, null))
      assertNpeContains("args")(CliModule.run(null))
      assertNpeContains("args")(CliModule.run(null, out, err))
      assertNpeContains("out")(CliModule.run(Vector.empty, null, err))
      assertNpeContains("err")(CliModule.run(Vector.empty, out, null))

    test("CliModule.run fails fast on null argument elements without printing to stderr"):
      val outBuffer       = StringWriter()
      val errBuffer       = StringWriter()
      val out             = PrintWriter(outBuffer, true)
      val err             = PrintWriter(errBuffer, true)
      val argsWithNull    = Vector("plan", null)
      val leadingNullArgs = Vector[String](null)

      val singleArgError = assertThrows[NullPointerException]:
        val _ = CliModule.run(argsWithNull)
      assert(Option(singleArgError.getMessage).contains("args must not contain null elements"))

      val leadingNullError = assertThrows[NullPointerException]:
        val _ = CliModule.run(leadingNullArgs, out, err)
      assert(Option(leadingNullError.getMessage).contains("args must not contain null elements"))

      val injectedWritersError = assertThrows[NullPointerException]:
        val _ = CliModule.run(argsWithNull, out, err)
      assert(
        Option(injectedWritersError.getMessage).contains("args must not contain null elements")
      )
      assert(outBuffer.toString.isEmpty)
      assert(errBuffer.toString.isEmpty)

    test("public CliModule.run executes help, version, and bare usage in Plain output"):
      def runPublic(args: Vector[String]): CliRunResult =
        val outBuffer = StringWriter()
        val errBuffer = StringWriter()
        val exitCode  = CliModule.run(
          args,
          PrintWriter(outBuffer, true),
          PrintWriter(errBuffer, true)
        )
        CliRunResult(exitCode, outBuffer.toString, errBuffer.toString)

      val help = runPublic(Vector("--help"))
      assert(help.exitCode == 0)
      assert(help.out.contains("binstaller"))
      assert(help.out.contains("Usage:"))
      assert(!help.out.contains("\u001b["))
      assert(help.err.isEmpty)

      val version = runPublic(Vector("--version"))
      assert(version.exitCode == 0)
      assert(version.out.trim.matches("binstaller \\S+"))
      assert(!version.out.contains("\u001b["))
      assert(version.err.isEmpty)

      val empty = runPublic(Vector.empty)
      assert(empty.exitCode == CommandLine.ExitCode.USAGE)
      assert(empty.out.contains("Usage:"))
      assert(!empty.out.contains("\u001b["))
      assert(empty.err.isEmpty)

    test("apply writes an in-place progress row with terminal auto-wrap off"):
      // A row wider than the terminal would otherwise wrap, and `\r` only returns to the start of
      // the last physical line, so every update would leave a stale line behind.
      val tempRoot = tempDirectory("cli-progress-no-wrap")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ProgressBinaryDownloadClient("alpha-binary".getBytes),
          InstallFileSystem.nio
        )
      )

      val result = runCli(Vector("apply", "--config", config.toString), service)

      val wrapping = outputWithAutoWrapOn(result.out)
      assert(result.exitCode == 0)
      assert(result.out.contains(s"$AutoWrapOff\r"))
      assert(!wrapping.contains("downloading alpha"))
      assert(!wrapping.contains("completed alpha"))
      assert(!wrapping.contains(AutoWrapOff))

    test("apply clears an active progress row before Picocli reports an exception"):
      val sharedBuffer = StringWriter()
      val out          = PrintWriter(sharedBuffer, true)
      val err          = PrintWriter(sharedBuffer, true)
      val exitCode     = CliModule
        .commandLine(ExceptionalApplyInstallerService, out, err, CliOutputStyle.Ansi)
        .execute("apply")
      val output       = sharedBuffer.toString
      val cleanupIndex = output.indexOf("\r\u001b[K")
      val errorIndex   = output.indexOf(ExceptionalApplyInstallerService.message)

      assert(exitCode != 0)
      assert(cleanupIndex >= 0)
      assert(errorIndex > cleanupIndex)

    test("apply switches terminal auto-wrap back on before a failed run reports its error"):
      val sharedBuffer = StringWriter()
      val out          = PrintWriter(sharedBuffer, true)
      val err          = PrintWriter(sharedBuffer, true)
      val exitCode     = CliModule
        .commandLine(ExceptionalApplyInstallerService, out, err, CliOutputStyle.Ansi)
        .execute("apply")
      val output       = sharedBuffer.toString
      val wrapOffIndex = output.lastIndexOf(AutoWrapOff)
      val wrapOnIndex  = output.lastIndexOf(AutoWrapOn)
      val errorIndex   = output.indexOf(ExceptionalApplyInstallerService.message)

      assert(exitCode != 0)
      assert(wrapOffIndex >= 0)
      assert(wrapOnIndex > wrapOffIndex)
      assert(errorIndex > wrapOnIndex)

    test("apply colours result lines by their status, not by their wording"):
      // The colour must come from the typed status core pairs with each rendered line. A prefix
      // test on the text would keep passing here while silently losing its colour the moment core
      // reworded "installed " or "failed ".
      val tempRoot = tempDirectory("cli-result-colour")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ProgressBinaryDownloadClient("alpha-binary".getBytes),
          InstallFileSystem.nio
        )
      )

      val result = runCli(Vector("apply", "--config", config.toString), service)

      assert(result.exitCode == 0)
      // The green escape must sit immediately before the text, i.e. the line itself is coloured.
      val greenPrefix = fansi.Color.Green("x").toString.takeWhile(_ != 'x')
      assert(result.out.contains(s"${greenPrefix}installed alpha"))

    test(
      "CliApplyOutput.colorLines colours completed green, failed red, leaves unmatched and Plain untouched"
    ):
      val lines = Vector(
        "verbose alpha: download https://example.invalid/alpha",
        "installed alpha to /apps/alpha",
        "failed beta: download error",
        "skipped gamma: already installed"
      )
      val terminal = Vector(
        RenderedTerminalLine("installed alpha to /apps/alpha", ToolResultStatus.Completed),
        RenderedTerminalLine("failed beta: download error", ToolResultStatus.Failed)
      )

      val ansiColored = CliApplyOutput.colorLines(lines, terminal, CliOutputStyle.Ansi)
      val greenPrefix = fansi.Color.Green("x").toString.takeWhile(_ != 'x')
      val redPrefix   = fansi.Color.Red("x").toString.takeWhile(_ != 'x')
      assert(ansiColored(0) == lines(0))
      assert(!ansiColored(0).contains("\u001b["))
      assert(ansiColored(1).startsWith(s"${greenPrefix}installed alpha to /apps/alpha"))
      assert(ansiColored(2).startsWith(s"${redPrefix}failed beta: download error"))
      assert(ansiColored(3) == lines(3))
      assert(!ansiColored(3).contains("\u001b["))

      val plainColored = CliApplyOutput.colorLines(lines, terminal, CliOutputStyle.Plain)
      assert(plainColored == lines)
      assert(plainColored.forall(!_.contains("\u001b[")))

      // End-to-end failed apply colours the failed line red in ANSI mode.
      val tempRoot = tempDirectory("cli-result-colour-failed")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, progressYaml(appsDir))
      val failing  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          (url, _) => Left(BinaryDownloadError(url, "connection reset")),
          InstallFileSystem.nio
        )
      )
      val failResult = runCli(Vector("apply", "--config", config.toString), failing)
      assert(failResult.exitCode != 0)
      assert(failResult.out.contains(s"${redPrefix}failed alpha:"))

    test("apply renders overlapping downloads as separate progress lines"):
      val tempRoot = tempDirectory("cli-parallel-progress")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, parallelProgressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ConcurrentProgressBinaryDownloadClient(Map(
            "https://example.invalid/alpha" -> "alpha-binary".getBytes,
            "https://example.invalid/beta"  -> "beta-binary".getBytes
          )),
          InstallFileSystem.nio
        )
      )

      val result = runCli(
        Vector("apply", "--config", config.toString, "--parallelism", "2"),
        service
      )

      assert(result.exitCode == 0)
      val plainOutput = stripAnsi(result.out)
      assert(plainOutput.contains("⬇ downloading alpha (1.0.0)"))
      assert(plainOutput.contains("⬇ downloading beta (1.0.0)"))
      assert(
        plainOutput.contains("✅ completed alpha (1.0.0) [██████████████████████████████] 100%")
      )
      assert(plainOutput.contains("✅ completed beta (1.0.0) [██████████████████████████████] 100%"))
      assert(result.out.contains("\u001b[2A"))
      assert(result.out.contains("\u001b[2K"))
      assert(!plainOutput.contains("https://example.invalid"))
      assert(plainOutput.contains("installed alpha"))
      assert(plainOutput.contains("installed beta"))
      assert(plainOutput.contains("✅ installed: 2"))
      assert(plainOutput.contains("• alpha: none -> 1.0.0 (installed)"))
      assert(plainOutput.contains("• beta: none -> 1.0.0 (installed)"))

    test("apply writes overlapping progress rows with terminal auto-wrap off"):
      // The block redraw climbs one line per row, so a wrapped row would leave stale lines behind.
      val tempRoot = tempDirectory("cli-parallel-progress-no-wrap")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, parallelProgressYaml(appsDir))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          ConcurrentProgressBinaryDownloadClient(Map(
            "https://example.invalid/alpha" -> "alpha-binary".getBytes,
            "https://example.invalid/beta"  -> "beta-binary".getBytes
          )),
          InstallFileSystem.nio
        )
      )

      val result = runCli(
        Vector("apply", "--config", config.toString, "--parallelism", "2"),
        service
      )

      val wrapping = outputWithAutoWrapOn(result.out)
      assert(result.exitCode == 0)
      assert(result.out.contains(s"$AutoWrapOff\r\u001b[2K"))
      assert(!wrapping.contains("downloading"))
      assert(!wrapping.contains("completed alpha"))
      assert(!wrapping.contains("completed beta"))
      assert(!wrapping.contains(AutoWrapOff))
      // With auto-wrap off, the overflow of a clipped row piles up in the last column. Erasing to
      // the end of the line before the newline removes that stray character.
      val blockRows = result.out.split('\n').filter(_.contains("\u001b[2K"))
      assert(blockRows.nonEmpty)
      assert(blockRows.forall(_.endsWith("\u001b[K")))

    test("managed CLI scope does not allocate a service for help, version, or usage errors"):
      val noServiceCases = Vector(
        Vector("--help"),
        Vector("--version"),
        Vector.empty,
        Vector("plan", "--bogus"),
        Vector("apply", "--parallelism", "0"),
        Vector("plan", "--only", ",")
      )
      noServiceCases.foreach: args =>
        var opened = 0
        val scope  = new ManagedServiceScope:
          def use[A](action: BinaryInstallerService => A): A =
            opened += 1
            action(StubBinaryInstallerService)
        val out = PrintWriter(StringWriter(), true)
        val err = PrintWriter(StringWriter(), true)
        val _   = CliModule.runWithScope(args, out, err, CliOutputStyle.Plain, scope)
        assert(opened == 0)

      Vector(
        Vector("plan"),
        Vector("apply"),
        Vector("versions"),
        Vector("lock")
      ).foreach: args =>
        var opened = 0
        var closed = 0
        val scope  = new ManagedServiceScope:
          def use[A](action: BinaryInstallerService => A): A =
            opened += 1
            try action(RecordingInstallerService())
            finally closed += 1
        val out      = PrintWriter(StringWriter(), true)
        val err      = PrintWriter(StringWriter(), true)
        val exitCode = CliModule.runWithScope(args, out, err, CliOutputStyle.Plain, scope)
        assert(exitCode == 0)
        assert(opened == 1)
        assert(closed == 1)

    test("mid-download failure retires the active row cleanly under parallelism 1 and 2"):
      val tempRoot = tempDirectory("cli-mid-download-failure")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(
        tempRoot,
        multiToolProgressYaml(appsDir, Vector("alpha", "beta", "gamma"), continueOnError = true)
      )

      val seqService = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          MidFailureDownloadClient(
            failingUrls = Set("https://example.invalid/alpha"),
            payloads = Map(
              "https://example.invalid/beta"  -> "beta-binary!".getBytes,
              "https://example.invalid/gamma" -> "gamma-binary".getBytes
            ),
            rendezvousCount = 1
          ),
          InstallFileSystem.nio
        )
      )
      val seqResult = runCli(
        Vector("apply", "--config", config.toString, "--parallelism", "1"),
        seqService
      )
      val seqPlain = stripAnsi(seqResult.out)
      assert(seqResult.exitCode == 1)
      assert(seqPlain.contains("❌ failed alpha (1.0.0)"))
      assert(seqPlain.contains("✅ completed beta (1.0.0)"))
      assert(seqPlain.contains("✅ completed gamma (1.0.0)"))
      // Parallelism 1 must never enter concurrent multi-line mode after alpha fails mid-download.
      assert(!seqResult.out.contains("\u001b[2A"))
      assert(seqPlain.contains("✅ installed: 2"))
      assert(seqPlain.contains("❌ failed: 1"))

      val parAppsDir = tempRoot.resolve("apps-par")
      val parConfig  = writeConfig(
        tempRoot,
        multiToolProgressYaml(parAppsDir, Vector("alpha", "beta", "gamma"), continueOnError = true)
      )
      val parService = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          MidFailureDownloadClient(
            failingUrls = Set("https://example.invalid/alpha"),
            payloads = Map(
              "https://example.invalid/beta"  -> "beta-binary!".getBytes,
              "https://example.invalid/gamma" -> "gamma-binary".getBytes
            ),
            rendezvousCount = 2
          ),
          InstallFileSystem.nio
        )
      )
      val parResult = runCli(
        Vector("apply", "--config", parConfig.toString, "--parallelism", "2"),
        parService
      )
      val parPlain = stripAnsi(parResult.out)
      assert(parResult.exitCode == 1)
      assert(parPlain.contains("❌ failed alpha (1.0.0)"))
      assert(parPlain.contains("✅ completed beta (1.0.0)"))
      assert(parPlain.contains("✅ completed gamma (1.0.0)"))
      assert(maxCursorUpLines(parResult.out) <= 2)
      assert(parPlain.contains("✅ installed: 2"))
      assert(parPlain.contains("❌ failed: 1"))

    test("concurrent progress block bounds cursor-up height to active parallelism across waves"):
      val tempRoot = tempDirectory("cli-bounded-block")
      val appsDir  = tempRoot.resolve("apps")
      val tools    = Vector("alpha", "beta", "gamma", "delta")
      val config   = writeConfig(tempRoot, multiToolProgressYaml(appsDir, tools))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        installer = DirectBinaryInstaller(
          WaveConcurrentDownloadClient(
            tools.map(name => s"https://example.invalid/$name" -> s"$name-binary".getBytes).toMap,
            firstWaveSize = 2
          ),
          InstallFileSystem.nio
        )
      )

      val result = runCli(
        Vector("apply", "--config", config.toString, "--parallelism", "2"),
        service
      )
      val plain = stripAnsi(result.out)
      assert(result.exitCode == 0)
      tools.foreach: name =>
        assert(plain.contains(s"✅ completed $name (1.0.0)"))
      // Even with 4 tools across waves, cursor-up never exceeds active concurrency (2).
      assert(maxCursorUpLines(result.out) <= 2)
      assert(maxCursorUpLines(result.out) >= 1)

    test("CliApplyEventRenderer retires tools on ToolResult, ToolSkipped, and post-download phase"):
      val buffer   = StringWriter()
      val renderer = CliApplyEventRenderer(PrintWriter(buffer, true), CliOutputStyle.Ansi)
      val alpha    = ToolName.trusted("alpha")
      val beta     = ToolName.trusted("beta")
      val gamma    = ToolName.trusted("gamma")

      renderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(10L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      renderer.onEvent(InstallerEvent.ToolResult(
        alpha,
        ToolResultStatus.Failed,
        None,
        Some("boom"),
        Duration.ZERO
      ))
      renderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(10L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      renderer.onEvent(InstallerEvent.ToolPhaseChanged(
        beta,
        InstallerPhase.VerifyingChecksum,
        Duration.ZERO
      ))
      renderer.onEvent(InstallerEvent.DownloadProgress(
        gamma,
        "https://example.invalid/gamma",
        0L,
        Some(10L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      renderer.onEvent(InstallerEvent.ToolSkipped(gamma, "already installed", None, Duration.ZERO))
      renderer.finish()

      val raw   = buffer.toString
      val plain = stripAnsi(raw)
      assert(plain.contains("❌ failed alpha (1.0.0)"))
      assert(!raw.contains("\u001b[2A"))

    test(
      "CliApplyEventRenderer retains row on Downloading phase, retires silently on Completed, and handles Advanced without Started"
    ):
      val alpha = ToolName.trusted("alpha")
      val beta  = ToolName.trusted("beta")

      // 1) ToolPhaseChanged(Downloading) keeps the active download row in activeDownloads.
      val keepBuf      = StringWriter()
      val keepRenderer = CliApplyEventRenderer(PrintWriter(keepBuf, true), CliOutputStyle.Ansi)
      keepRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      keepRenderer.onEvent(InstallerEvent.ToolPhaseChanged(
        alpha,
        InstallerPhase.Downloading,
        Duration.ZERO
      ))
      // Because alpha is still active, a subsequent failure renders its failed row instead of a no-op.
      keepRenderer.onEvent(InstallerEvent.ToolResult(
        alpha,
        ToolResultStatus.Failed,
        None,
        Some("boom"),
        Duration.ZERO
      ))
      keepRenderer.finish()
      assert(stripAnsi(keepBuf.toString).contains("❌ failed alpha (1.0.0)"))

      // 2) ToolResult(Completed) silently retires an active row when Finished was missed.
      val retireBuf      = StringWriter()
      val retireRenderer = CliApplyEventRenderer(PrintWriter(retireBuf, true), CliOutputStyle.Ansi)
      retireRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      retireRenderer.onEvent(InstallerEvent.ToolResult(
        alpha,
        ToolResultStatus.Completed,
        Some("/tmp/apps/alpha"),
        None,
        Duration.ZERO
      ))
      // Starting beta after alpha's silent retirement stays in single-line mode (no 2-row block).
      retireRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("2.0.0")
      ))
      retireRenderer.finish()
      val retireRaw   = retireBuf.toString
      val retirePlain = stripAnsi(retireRaw)
      assert(!retirePlain.contains("✅ completed alpha"))
      assert(!retirePlain.contains("❌ failed alpha"))
      assert(!retireRaw.contains("\u001b[2A"))

      // 3) ProgressRowFormatter.renderFailed on an indeterminate row renders red prefix + sliding bar.
      val formatter = ProgressRowFormatter(CliOutputStyle.Ansi)
      val indetRow  = DownloadRow(
        toolName = alpha,
        url = "https://example.invalid/alpha",
        downloadedBytes = 4096L,
        totalBytes = None,
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0"),
        animationStep = 3
      )
      val failedAnsi  = formatter.renderFailed(indetRow)
      val failedPlain = stripAnsi(failedAnsi)
      assert(failedPlain.contains("❌ failed alpha (1.0.0)"))
      assert(failedPlain.contains("░"))
      assert(failedPlain.contains("█"))
      assert(!failedPlain.contains("█" * 30))
      assert(!failedAnsi.contains("\u001b[32m"))

      // 4) DownloadProgress(Advanced) without a prior Started renders cleanly in both ANSI and Plain.
      for style <- Vector(CliOutputStyle.Ansi, CliOutputStyle.Plain) do
        val advBuf      = StringWriter()
        val advRenderer = CliApplyEventRenderer(PrintWriter(advBuf, true), style)
        advRenderer.onEvent(InstallerEvent.DownloadProgress(
          alpha,
          "https://example.invalid/alpha",
          50L,
          Some(100L),
          DownloadProgressStatus.Advanced,
          Duration.ZERO,
          Some("1.0.0")
        ))
        advRenderer.onEvent(InstallerEvent.DownloadProgress(
          alpha,
          "https://example.invalid/alpha",
          100L,
          Some(100L),
          DownloadProgressStatus.Finished,
          Duration.ZERO,
          Some("1.0.0")
        ))
        advRenderer.finish()
        val plain = stripAnsi(advBuf.toString)
        assert(plain.contains("✅ completed alpha (1.0.0)"))
        if style.supportsAnsi then assert(plain.contains("50%"))

    test(
      "CliApplyEventRenderer erases vacated rows on silent retirement in concurrent block mode and exits block mode cleanly"
    ):
      val buffer   = StringWriter()
      val renderer = CliApplyEventRenderer(PrintWriter(buffer, true), CliOutputStyle.Ansi)
      val alpha    = ToolName.trusted("alpha")
      val beta     = ToolName.trusted("beta")
      val gamma    = ToolName.trusted("gamma")

      renderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      renderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))

      // Silently retire alpha while beta remains active: block shrinks from 2 rows to 1 and erases
      // the vacated second row with cursor-up adjustment.
      val beforeFirstRetire = buffer.toString.length
      renderer.onEvent(InstallerEvent.ToolSkipped(alpha, "already installed", None, Duration.ZERO))
      val firstRetireDelta = buffer.toString.substring(beforeFirstRetire)
      assert(firstRetireDelta.contains("\u001b[2A"))
      assert(stripAnsi(firstRetireDelta).contains("beta"))
      assert(!stripAnsi(firstRetireDelta).contains("alpha"))
      assert(firstRetireDelta.contains("\u001b[?7l\r\u001b[2K\u001b[K\n\u001b[?7h\u001b[1A"))

      // Silently retire the last active tool via post-download phase: erases final row and exits
      // concurrent block mode.
      val beforeSecondRetire = buffer.toString.length
      renderer.onEvent(InstallerEvent.ToolPhaseChanged(
        beta,
        InstallerPhase.VerifyingChecksum,
        Duration.ZERO
      ))
      val secondRetireDelta = buffer.toString.substring(beforeSecondRetire)
      assert(secondRetireDelta.contains("\u001b[1A"))
      assert(secondRetireDelta.contains("\u001b[?7l\r\u001b[2K\u001b[K\n\u001b[?7h\u001b[1A"))

      // A subsequent single download renders in single-line in-place mode (no block clear / newline).
      val beforeGamma = buffer.toString.length
      renderer.onEvent(InstallerEvent.DownloadProgress(
        gamma,
        "https://example.invalid/gamma",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("2.0.0")
      ))
      val gammaDelta = buffer.toString.substring(beforeGamma)
      assert(stripAnsi(gammaDelta).contains("gamma"))
      assert(!gammaDelta.contains("\u001b[2K"))
      assert(!gammaDelta.contains("\n"))
      renderer.finish()

    test(
      "ProgressRowFormatter.progressBucket and CliApplyEventRenderer suppress duplicate-bucket Advanced redraws"
    ):
      def row(downloaded: Long, total: Option[Long], step: Int = 3): DownloadRow = DownloadRow(
        ToolName.trusted("alpha"),
        "https://example.invalid/alpha",
        downloadedBytes = downloaded,
        totalBytes = total,
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0"),
        animationStep = step
      )

      // 1% buckets in single-line mode.
      assert(ProgressRowFormatter.progressBucket(row(0L, Some(1000L)), concurrent = false) == 0)
      assert(ProgressRowFormatter.progressBucket(row(9L, Some(1000L)), concurrent = false) == 0)
      assert(ProgressRowFormatter.progressBucket(row(10L, Some(1000L)), concurrent = false) == 1)
      assert(ProgressRowFormatter.progressBucket(row(19L, Some(1000L)), concurrent = false) == 1)
      assert(ProgressRowFormatter.progressBucket(row(20L, Some(1000L)), concurrent = false) == 2)
      assert(
        ProgressRowFormatter.progressBucket(row(1000L, Some(1000L)), concurrent = false) == 100
      )

      // 10% buckets in concurrent mode.
      assert(ProgressRowFormatter.progressBucket(row(0L, Some(1000L)), concurrent = true) == 0)
      assert(ProgressRowFormatter.progressBucket(row(99L, Some(1000L)), concurrent = true) == 0)
      assert(ProgressRowFormatter.progressBucket(row(100L, Some(1000L)), concurrent = true) == 10)
      assert(ProgressRowFormatter.progressBucket(row(199L, Some(1000L)), concurrent = true) == 10)
      assert(ProgressRowFormatter.progressBucket(row(200L, Some(1000L)), concurrent = true) == 20)
      assert(ProgressRowFormatter.progressBucket(row(1000L, Some(1000L)), concurrent = true) == 100)

      // Indeterminate / zero-total falls back to animationStep in both modes.
      assert(ProgressRowFormatter.progressBucket(row(50L, None, step = 7), concurrent = false) == 7)
      assert(ProgressRowFormatter.progressBucket(row(50L, None, step = 7), concurrent = true) == 7)
      assert(
        ProgressRowFormatter.progressBucket(row(50L, Some(0L), step = 4), concurrent = true) == 4
      )

      // Single-line renderer throttles duplicate 1%-bucket Advanced updates.
      val singleBuf      = StringWriter()
      val singleRenderer = CliApplyEventRenderer(PrintWriter(singleBuf, true), CliOutputStyle.Ansi)
      val alpha          = ToolName.trusted("alpha")
      val beta           = ToolName.trusted("beta")
      singleRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(1000L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      singleRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        10L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      val afterOnePercent = singleBuf.toString.length
      singleRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        15L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      assert(singleBuf.toString.length == afterOnePercent)
      singleRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        20L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      assert(singleBuf.toString.length > afterOnePercent)
      singleRenderer.finish()

      // Concurrent renderer throttles duplicate 10%-bucket Advanced updates.
      val concBuf      = StringWriter()
      val concRenderer = CliApplyEventRenderer(PrintWriter(concBuf, true), CliOutputStyle.Ansi)
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(1000L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(1000L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        100L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      val afterTenPercent = concBuf.toString.length
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        150L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        199L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      assert(concBuf.toString.length == afterTenPercent)
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        200L,
        Some(1000L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      assert(concBuf.toString.length > afterTenPercent)
      concRenderer.finish()

    test(
      "CliApplyEventRenderer.onDownloadFailed prints failure in Plain mode and ignores inactive tools"
    ):
      val plainBuf      = StringWriter()
      val plainRenderer = CliApplyEventRenderer(PrintWriter(plainBuf, true), CliOutputStyle.Plain)
      val alpha         = ToolName.trusted("alpha")
      val unknown       = ToolName.trusted("unknown")

      // Inactive tool before any start is a no-op.
      plainRenderer.onDownloadFailed(unknown, "https://example.invalid/unknown", "timeout")
      assert(plainBuf.toString.isEmpty)

      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.2.3")
      ))
      assert(plainBuf.toString.isEmpty)

      plainRenderer.onDownloadFailed(alpha, "https://example.invalid/alpha", "connection reset")
      val afterFail = plainBuf.toString
      assert(afterFail.contains("failed alpha (1.2.3)"))
      assert(!afterFail.contains("\u001b["))

      // Repeated failure for already-retired tool and unknown tool are no-ops.
      plainRenderer.onDownloadFailed(alpha, "https://example.invalid/alpha", "duplicate")
      plainRenderer.onDownloadFailed(unknown, "https://example.invalid/unknown", "missing")
      assert(plainBuf.toString == afterFail)
      plainRenderer.finish()

      // ANSI mode also ignores onDownloadFailed for an inactive tool.
      val ansiBuf      = StringWriter()
      val ansiRenderer = CliApplyEventRenderer(PrintWriter(ansiBuf, true), CliOutputStyle.Ansi)
      ansiRenderer.onDownloadFailed(unknown, "https://example.invalid/unknown", "missing")
      assert(ansiBuf.toString.isEmpty)
      ansiRenderer.finish()

    test(
      "CliApplyEventRenderer.onDownloadCancelled retires single-line, concurrent, plain, and inactive tools"
    ):
      val alpha   = ToolName.trusted("alpha")
      val beta    = ToolName.trusted("beta")
      val unknown = ToolName.trusted("unknown")

      // 1) Single-line ANSI mode clears the active line silently and leaves finish() idle.
      val singleBuf      = StringWriter()
      val singleRenderer = CliApplyEventRenderer(PrintWriter(singleBuf, true), CliOutputStyle.Ansi)
      singleRenderer.onDownloadCancelled(unknown)
      assert(singleBuf.toString.isEmpty)

      singleRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      assert(stripAnsi(singleBuf.toString).contains("⬇ downloading alpha"))

      val beforeSingleCancel = singleBuf.toString.length
      singleRenderer.onDownloadCancelled(alpha)
      val singleCancelDelta = singleBuf.toString.substring(beforeSingleCancel)
      assert(singleCancelDelta == "\r\u001b[K")
      assert(!stripAnsi(singleBuf.toString).contains("❌ failed alpha"))
      assert(!stripAnsi(singleBuf.toString).contains("✅ completed alpha"))

      // Repeated cancellation and finish() emit nothing once retired.
      val afterSingleCancel = singleBuf.toString.length
      singleRenderer.onDownloadCancelled(alpha)
      singleRenderer.finish()
      assert(singleBuf.toString.length == afterSingleCancel)

      // 2) Concurrent-block ANSI mode shrinks on partial cancel and drains to idle on final cancel.
      val concBuf      = StringWriter()
      val concRenderer = CliApplyEventRenderer(PrintWriter(concBuf, true), CliOutputStyle.Ansi)
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      concRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      assert(stripAnsi(concBuf.toString).contains("⬇ downloading alpha"))
      assert(stripAnsi(concBuf.toString).contains("⬇ downloading beta"))

      val beforeBetaCancel = concBuf.toString.length
      concRenderer.onDownloadCancelled(beta)
      val betaCancelDelta = concBuf.toString.substring(beforeBetaCancel)
      assert(betaCancelDelta.contains("\u001b[2A"))
      assert(stripAnsi(betaCancelDelta).contains("⬇ downloading alpha"))
      assert(!stripAnsi(betaCancelDelta).contains("beta"))
      assert(!stripAnsi(concBuf.toString).contains("❌ failed beta"))
      assert(!stripAnsi(concBuf.toString).contains("✅ completed beta"))

      val beforeAlphaCancel = concBuf.toString.length
      concRenderer.onDownloadCancelled(alpha)
      val alphaCancelDelta = concBuf.toString.substring(beforeAlphaCancel)
      assert(alphaCancelDelta.contains("\u001b[1A"))
      assert(!stripAnsi(concBuf.toString).contains("❌ failed alpha"))
      assert(!stripAnsi(concBuf.toString).contains("✅ completed alpha"))

      val afterAllCancelled = concBuf.toString.length
      concRenderer.onDownloadCancelled(alpha)
      concRenderer.onDownloadCancelled(unknown)
      concRenderer.finish()
      assert(concBuf.toString.length == afterAllCancelled)

      // 3) Plain mode silently retires active and inactive tools without printing.
      val plainBuf      = StringWriter()
      val plainRenderer = CliApplyEventRenderer(PrintWriter(plainBuf, true), CliOutputStyle.Plain)
      plainRenderer.onDownloadCancelled(unknown)
      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      plainRenderer.onDownloadCancelled(alpha)
      plainRenderer.onDownloadCancelled(alpha)
      plainRenderer.finish()
      assert(plainBuf.toString.isEmpty)

    test(
      "ProgressRowFormatter uses unified rounded percentage thresholds for bar and percent color"
    ):
      val formatter = ProgressRowFormatter(CliOutputStyle.Ansi)
      val at70      = formatter.renderActive(DownloadRow(
        ToolName.trusted("alpha"),
        "https://example.invalid/alpha",
        downloadedBytes = 696L,
        totalBytes = Some(1000L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(at70.contains(fansi.Color.Yellow("70%").toString))
      assert(at70.contains(fansi.Color.Yellow("█" * 21).toString))

      val at100 = formatter.renderActive(DownloadRow(
        ToolName.trusted("alpha"),
        "https://example.invalid/alpha",
        downloadedBytes = 996L,
        totalBytes = Some(1000L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(at100.contains(fansi.Color.Green("100%").toString))
      assert(at100.contains(fansi.Color.Green("█" * 30).toString))

    test(
      "ProgressRowFormatter handles bounce-back, zero/overflow clamping, byte units, and scrubbing"
    ):
      // 1) slidingOffset bounce-back past maxOffset = 24, full-cycle wrap, and zero-range guard
      assert(ProgressRowFormatter.slidingOffset(0, 30, 6) == 0)
      assert(ProgressRowFormatter.slidingOffset(24, 30, 6) == 24)
      assert(ProgressRowFormatter.slidingOffset(25, 30, 6) == 23)
      assert(ProgressRowFormatter.slidingOffset(47, 30, 6) == 1)
      assert(ProgressRowFormatter.slidingOffset(48, 30, 6) == 0)
      assert(ProgressRowFormatter.slidingOffset(49, 30, 6) == 1)
      assert(ProgressRowFormatter.slidingOffset(5, 6, 6) == 0)
      assert(ProgressRowFormatter.slidingOffset(5, 4, 6) == 0)

      val plainFmt = ProgressRowFormatter(CliOutputStyle.Plain)
      val ansiFmt  = ProgressRowFormatter(CliOutputStyle.Ansi)
      val alpha    = ToolName.trusted("alpha")

      // Indeterminate bar renders peak (step 24), bounce-back (step 25), and wrap (step 48).
      val step24 = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 240L,
        totalBytes = None,
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0"),
        animationStep = 24
      ))
      val step25 = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 250L,
        totalBytes = None,
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0"),
        animationStep = 25
      ))
      val step48 = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 480L,
        totalBytes = None,
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0"),
        animationStep = 48
      ))
      assert(step24.contains(s"[${"░" * 24}${"█" * 6}]"))
      assert(step25.contains(s"[${"░" * 23}${"█" * 6}░]"))
      assert(step48.contains(s"[${"█" * 6}${"░" * 24}]"))

      // 2) Determinate edge cases: totalBytes = Some(0L) falls back to indeterminate;
      // downloaded > total clamps to 100% green; < 70% renders cyan.
      val zeroTotal = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 0L,
        totalBytes = Some(0L),
        status = DownloadProgressStatus.Started,
        version = Some("1.0.0")
      ))
      assert(zeroTotal.contains(s"[${"█" * 6}${"░" * 24}] 0 B/0 B"))

      val overflow = ansiFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 1500L,
        totalBytes = Some(1000L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(overflow.contains(fansi.Color.Green("100%").toString))
      assert(overflow.contains(fansi.Color.Green("█" * 30).toString))

      val under70 = ansiFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 500L,
        totalBytes = Some(1000L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(under70.contains(fansi.Color.Cyan("50%").toString))
      assert(under70.contains(fansi.Color.Cyan("█" * 15).toString))

      // 3) formatBytes across B / KiB / MiB / GiB, independent of JVM format Locale
      val previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT)
      try
        Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY)
        assert(ProgressRowFormatter.formatBytes(0L) == "0 B")
        assert(ProgressRowFormatter.formatBytes(1023L) == "1023 B")
        assert(ProgressRowFormatter.formatBytes(1024L) == "1.0 KiB")
        assert(ProgressRowFormatter.formatBytes(1536L * 1024L) == "1.5 MiB")
        assert(ProgressRowFormatter.formatBytes(2L * 1024L * 1024L * 1024L) == "2.0 GiB")
      finally Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale)

      // 3b) progressBucket clamps ratios to [0.0, 1.0] so oversized responses stop redrawing
      def bucketRow(downloaded: Long, total: Option[Long], step: Int = 0): DownloadRow =
        DownloadRow(
          alpha,
          "https://example.invalid/alpha",
          downloadedBytes = downloaded,
          totalBytes = total,
          status = DownloadProgressStatus.Advanced,
          version = Some("1.0.0"),
          animationStep = step
        )

      assert(ProgressRowFormatter.progressBucket(bucketRow(-50L, Some(100L)), concurrent = false) ==
        0)
      assert(ProgressRowFormatter.progressBucket(bucketRow(-50L, Some(100L)), concurrent = true) ==
        0)
      assert(ProgressRowFormatter.progressBucket(bucketRow(47L, Some(100L)), concurrent = false) ==
        47)
      assert(ProgressRowFormatter.progressBucket(bucketRow(47L, Some(100L)), concurrent = true) ==
        40)
      assert(ProgressRowFormatter.progressBucket(bucketRow(100L, Some(100L)), concurrent = false) ==
        100)
      assert(ProgressRowFormatter.progressBucket(bucketRow(100L, Some(100L)), concurrent = true) ==
        100)
      assert(ProgressRowFormatter.progressBucket(bucketRow(500L, Some(100L)), concurrent = false) ==
        100)
      assert(ProgressRowFormatter.progressBucket(bucketRow(500L, Some(100L)), concurrent = true) ==
        100)
      assert(ProgressRowFormatter.progressBucket(
        bucketRow(50L, None, step = 7),
        concurrent = true
      ) == 7)

      // 4) Control-character scrubbing in version and URL filename, blank version, and fallback.
      val dirtyVersion = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0\u001b[31m\n2")
      ))
      assert(!dirtyVersion.contains("\u001b"))
      assert(!dirtyVersion.contains("\n"))
      assert(dirtyVersion.contains("(1.0?[31m 2)"))

      val blankVersion = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/alpha",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("   ")
      ))
      assert(!blankVersion.contains("()"))
      assert(blankVersion.startsWith("⬇ downloading alpha ["))

      val rootUrlFallback = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(rootUrlFallback.contains("alpha (1.0.0) download ["))

      val badUriFallback = plainFmt.renderActive(DownloadRow(
        alpha,
        "://not a valid uri",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(badUriFallback.contains("alpha (1.0.0) download ["))

      val dirtyUrlName = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/bin/tool%1B%5B31m%0Aname",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(!dirtyUrlName.contains("\u001b"))
      assert(!dirtyUrlName.contains("\n"))
      assert(dirtyUrlName.contains("tool?[31m name"))

      // 5) progressRatio is total for non-positive totals and fileName trims trailing slashes.
      assert(ProgressRowFormatter.progressRatio(0L, 0L) == 0.0)
      assert(!ProgressRowFormatter.progressRatio(0L, 0L).isNaN)
      assert(ProgressRowFormatter.progressRatio(-1L, -1L) == 0.0)
      assert(ProgressRowFormatter.progressRatio(50L, -10L) == 0.0)
      assert(ProgressRowFormatter.progressRatio(50L, 0L) == 0.0)
      assert(ProgressRowFormatter.progressRatio(-5L, 100L) == 0.0)
      assert(ProgressRowFormatter.progressRatio(50L, 100L) == 0.5)
      assert(ProgressRowFormatter.progressRatio(150L, 100L) == 1.0)

      val trailingSlash = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid/bin/tool.tar.gz/",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(trailingSlash.contains("alpha (1.0.0) tool.tar.gz ["))

      val multiSlashFallback = plainFmt.renderActive(DownloadRow(
        alpha,
        "https://example.invalid///",
        downloadedBytes = 10L,
        totalBytes = Some(100L),
        status = DownloadProgressStatus.Advanced,
        version = Some("1.0.0")
      ))
      assert(multiSlashFallback.contains("alpha (1.0.0) download ["))

    test("CliApplyEventRenderer handles concurrent finish reset and Plain concurrent output"):
      val alpha = ToolName.trusted("alpha")
      val beta  = ToolName.trusted("beta")
      val gamma = ToolName.trusted("gamma")

      // 1) ANSI concurrent block interrupted mid-download -> finish() resets state so a
      // subsequent single download renders in single-line mode without cursor-up moves.
      val ansiBuffer   = StringWriter()
      val ansiRenderer = CliApplyEventRenderer(PrintWriter(ansiBuffer, true), CliOutputStyle.Ansi)
      ansiRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      ansiRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("2.0.0")
      ))
      ansiRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        40L,
        Some(100L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      // Interrupt before either finishes: finish() must clear the 2 live rows and reset state.
      val beforeInterruptPos = ansiBuffer.toString.length
      ansiRenderer.finish()
      val afterInterruptPos = ansiBuffer.toString.length
      val interruptCleanup  = ansiBuffer.toString.substring(beforeInterruptPos, afterInterruptPos)
      assert(interruptCleanup.startsWith("\u001b[2A"))
      assert(interruptCleanup.endsWith("\u001b[2A"))
      assert(interruptCleanup.contains("\r\u001b[2K\u001b[K\n"))

      // New single download after finish() must NOT use concurrent block cursor-up movement.
      ansiRenderer.onEvent(InstallerEvent.DownloadProgress(
        gamma,
        "https://example.invalid/gamma",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("3.0.0")
      ))
      ansiRenderer.onEvent(InstallerEvent.DownloadProgress(
        gamma,
        "https://example.invalid/gamma",
        100L,
        Some(100L),
        DownloadProgressStatus.Finished,
        Duration.ZERO,
        Some("3.0.0")
      ))
      ansiRenderer.finish()

      val postResetRaw   = ansiBuffer.toString.substring(afterInterruptPos)
      val postResetPlain = stripAnsi(postResetRaw)
      assert(maxCursorUpLines(postResetRaw) == 0)
      assert(postResetPlain.contains("✅ completed gamma (3.0.0)"))

      // 1b) Normal concurrent completion leaves progressBlockHeight at 0, so finish() emits nothing.
      val normalBuffer   = StringWriter()
      val normalRenderer =
        CliApplyEventRenderer(PrintWriter(normalBuffer, true), CliOutputStyle.Ansi)
      normalRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      normalRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("2.0.0")
      ))
      normalRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        100L,
        Some(100L),
        DownloadProgressStatus.Finished,
        Duration.ZERO,
        Some("1.0.0")
      ))
      normalRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        100L,
        Some(100L),
        DownloadProgressStatus.Finished,
        Duration.ZERO,
        Some("2.0.0")
      ))
      val beforeNormalFinish = normalBuffer.toString.length
      normalRenderer.finish()
      assert(normalBuffer.toString.substring(beforeNormalFinish).isEmpty)

      // 2) Concurrent overlapping downloads in CliOutputStyle.Plain emit no ANSI or CR controls.
      val plainBuffer   = StringWriter()
      val plainRenderer =
        CliApplyEventRenderer(PrintWriter(plainBuffer, true), CliOutputStyle.Plain)
      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        0L,
        Some(100L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        0L,
        Some(200L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("2.0.0")
      ))
      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        50L,
        Some(100L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO,
        Some("1.0.0")
      ))
      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        beta,
        "https://example.invalid/beta",
        200L,
        Some(200L),
        DownloadProgressStatus.Finished,
        Duration.ZERO,
        Some("2.0.0")
      ))
      plainRenderer.onEvent(InstallerEvent.DownloadProgress(
        alpha,
        "https://example.invalid/alpha",
        100L,
        Some(100L),
        DownloadProgressStatus.Finished,
        Duration.ZERO,
        Some("1.0.0")
      ))
      plainRenderer.finish()

      val plainOut = plainBuffer.toString
      assert(!plainOut.contains("\u001b["))
      assert(!plainOut.contains("\r"))
      assert(plainOut.contains("✅ completed beta (2.0.0)"))
      assert(plainOut.contains("✅ completed alpha (1.0.0)"))

    test("ProgressBlockDisplay tracks SingleLine and ConcurrentBlock cursor state cleanly"):
      val buffer  = StringWriter()
      val display = ProgressBlockDisplay(PrintWriter(buffer, true), CliOutputStyle.Ansi)

      assert(!display.isConcurrent)
      display.startTool(Vector("alpha 10%"))
      assert(!display.isConcurrent)

      display.startTool(Vector("alpha 10%", "beta 0%"))
      assert(display.isConcurrent)

      display.updateTool(Vector("alpha 50%", "beta 20%"))
      assert(display.isConcurrent)

      // Completing one of two tools keeps concurrent block mode until the last active row drains.
      display.completeTool("alpha done", Vector("beta 20%"))
      assert(display.isConcurrent)

      // Retiring the final active row exits concurrent block mode automatically.
      display.retireTool(Vector.empty)
      assert(!display.isConcurrent)

      // Interrupting mid-concurrent block via finish() resets back to single-line mode.
      display.startTool(Vector("gamma 0%", "delta 0%"))
      assert(display.isConcurrent)
      display.finish()
      assert(!display.isConcurrent)

    test(
      "terminal sudo stream scrubs operation, emits newline on overflow, and bounds process wait"
    ):
      val validOut    = ByteArrayOutputStream()
      val validInput  = ByteArrayInputStream("hunter2\n".getBytes(StandardCharsets.UTF_8))
      val validResult = TerminalSudoCredentialProvider.readPasswordFromStream(
        "install \u001b[31mtool\nnext",
        validInput,
        validOut
      )
      val validPrompt = validOut.toString(StandardCharsets.UTF_8)
      assert(validResult.isRight)
      assert(!validPrompt.contains("\u001b["))
      assert(validPrompt.contains("sudo password required for install ?[31mtool next\n"))
      assert(validPrompt.endsWith("sudo password: \n"))

      val overflowBytes =
        Array.fill[Byte](TerminalSudoCredentialProvider.maxPasswordBytes + 16)('a'.toByte) :+
          '\n'.toByte
      val overflowOut    = ByteArrayOutputStream()
      val overflowResult = TerminalSudoCredentialProvider.readPasswordFromStream(
        "sudo symlink",
        ByteArrayInputStream(overflowBytes),
        overflowOut
      )
      assert(overflowResult.isLeft)
      assert(overflowOut.toString(StandardCharsets.UTF_8).endsWith("sudo password: \n"))

      assert(TtyEchoControl.minimalEnvironment().keySet == Set("PATH"))
      assert(TtyEchoControl.minimalEnvironment(Map.empty) == Map(
        "PATH" -> "/usr/bin:/bin"
      ))
      assert(TtyEchoControl.minimalEnvironment(Map("PATH" -> "")) == Map(
        "PATH" -> "/usr/bin:/bin"
      ))
      assert(TtyEchoControl.minimalEnvironment(Map("PATH" -> "   ")) == Map(
        "PATH" -> "/usr/bin:/bin"
      ))
      assert(TtyEchoControl.minimalEnvironment(Map("PATH" -> "/custom/bin")) == Map(
        "PATH" -> "/custom/bin"
      ))

      // resolveSttyExecutable selects the first executable regular file, skips directories,
      // and falls back to bare "stty" when no trusted candidate exists.
      val sttyRoot = tempDirectory("cli-stty-resolve")
      val sttyDir  = Files.createDirectory(sttyRoot.resolve("dir-stty"))
      val fakeStty = Files.writeString(sttyRoot.resolve("stty"), "#!/bin/sh\n")
      val _        = Files.setPosixFilePermissions(
        fakeStty,
        PosixFilePermissions.fromString("rwxr-xr-x")
      )
      val nonExec = Files.writeString(sttyRoot.resolve("stty-noexec"), "not exec")
      assert(
        TtyEchoControl.resolveSttyExecutable(Vector(
          sttyRoot.resolve("missing").toString,
          sttyDir.toString,
          nonExec.toString,
          fakeStty.toString
        )) == fakeStty.toString
      )
      assert(
        TtyEchoControl.resolveSttyExecutable(Vector(
          sttyRoot.resolve("missing").toString,
          sttyDir.toString,
          nonExec.toString
        )) == "stty"
      )

      // readPasswordFromConsole converts IOError and Exception into Unavailable and scrubs chars.
      val ioErrorWriter = StringWriter()
      val ioErrorResult = TerminalSudoCredentialProvider.readPasswordFromConsole(
        "sudo symlink",
        PrintWriter(ioErrorWriter, true),
        _ => throw IOError(IOException("terminal disconnected"))
      )
      assert(ioErrorResult match
        case Left(SudoCredentialError.Unavailable(msg)) =>
          msg.contains("terminal password input is unavailable") &&
          msg.contains("terminal disconnected")
        case _ => false)

      val runtimeErrResult = TerminalSudoCredentialProvider.readPasswordFromConsole(
        "sudo symlink",
        PrintWriter(StringWriter(), true),
        _ => throw IllegalStateException("console closed")
      )
      assert(runtimeErrResult match
        case Left(SudoCredentialError.Unavailable(msg)) => msg.contains("console closed")
        case _                                          => false)

      val consoleChars  = "secret".toCharArray
      val consoleResult = TerminalSudoCredentialProvider.readPasswordFromConsole(
        "sudo symlink",
        PrintWriter(StringWriter(), true),
        _ => consoleChars
      )
      assert(consoleResult.isRight)
      assert(consoleChars.forall(_ == '\u0000'))

      val timedOut = TtyEchoControl.runBoundedProcess(
        argv = Vector("sleep", "10"),
        inputFile = None,
        timeoutMillis = 100L
      )
      assert(timedOut.left.exists(_.contains("timed out")))

    test(
      "terminal sudo preserves primary errors over close failures, propagates InterruptedException, and restores tty echo while interrupted"
    ):
      val closedInput  = java.util.concurrent.atomic.AtomicBoolean(false)
      val closedOutput = java.util.concurrent.atomic.AtomicBoolean(false)

      def failingCloseInput(): java.io.InputStream = new java.io.InputStream:
        override def read(): Int   = -1
        override def close(): Unit =
          closedInput.set(true)
          throw IOException("secondary input close failure")

      def failingCloseOutput(): java.io.OutputStream = new java.io.OutputStream:
        override def write(b: Int): Unit = ()
        override def close(): Unit       =
          closedOutput.set(true)
          throw IOException("secondary output close failure")

      // 1) Primary IOException is not masked by secondary close IOExceptions.
      val primaryIo = TerminalSudoCredentialProvider.withDevTtyStreams(
        openInput = () => failingCloseInput(),
        openOutput = () => failingCloseOutput()
      )((_, _) => throw IOException("primary tty read failure"))
      assert(closedInput.get())
      assert(closedOutput.get())
      assert(primaryIo match
        case Left(SudoCredentialError.Unavailable(msg)) =>
          msg.contains("primary tty read failure") && !msg.contains("secondary")
        case _ => false)

      // 2) InterruptedException propagates cleanly out of withDevTtyStreams while closing streams.
      closedInput.set(false)
      closedOutput.set(false)
      val _ = assertThrows[InterruptedException]:
        val _ = TerminalSudoCredentialProvider.withDevTtyStreams(
          openInput = () => failingCloseInput(),
          openOutput = () => failingCloseOutput()
        )((_, _) => throw InterruptedException("tty canceled"))
      assert(closedInput.get())
      assert(closedOutput.get())

      // 3) InterruptedException propagates cleanly out of readPasswordFromConsole.
      val _ = assertThrows[InterruptedException]:
        val _ = TerminalSudoCredentialProvider.readPasswordFromConsole(
          "sudo symlink",
          PrintWriter(StringWriter(), true),
          _ => throw InterruptedException("console canceled")
        )

      // 4) runBoundedProcess fails fast on an already-interrupted thread without spawning, while
      //    readPasswordWithEchoToggle clears and restores the interrupt flag so echo-on succeeds.
      val tempRoot   = tempDirectory("cli-tty-echo-interrupt")
      val markerFile = tempRoot.resolve("should-not-spawn")
      Thread.currentThread().interrupt()
      try
        val skipped = TtyEchoControl.runBoundedProcess(
          argv = Vector("/bin/sh", "-c", s"touch '${markerFile.toAbsolutePath}'"),
          inputFile = None,
          timeoutMillis = 5_000L
        )
        assert(skipped.left.exists(_.contains("interrupted")))
        assert(Thread.currentThread().isInterrupted)
        assert(!Files.exists(markerFile))
      finally
        val _ = Thread.interrupted()

      val echoRestored      = java.util.concurrent.atomic.AtomicBoolean(false)
      val interruptingInput = new java.io.InputStream:
        override def read(): Int =
          Thread.currentThread().interrupt()
          throw InterruptedException("read interrupted")

      try
        val _ = assertThrows[InterruptedException]:
          val _ = TerminalSudoCredentialProvider.readPasswordWithEchoToggle(
            "sudo symlink",
            interruptingInput,
            ByteArrayOutputStream(),
            enabled =>
              if !enabled then Right(())
              else
                assert(!Thread.currentThread().isInterrupted)
                val res = TtyEchoControl.runBoundedProcess(
                  argv = Vector("/bin/sh", "-c", "exit 0"),
                  inputFile = None,
                  timeoutMillis = 5_000L
                )
                assert(res == Right(()))
                echoRestored.set(true)
                res
          )
        assert(echoRestored.get())
        assert(Thread.currentThread().isInterrupted)
      finally
        val _ = Thread.interrupted()

    test(
      "terminal sudo preserves primary IOException and InterruptedException and removes shutdown hook when echo restore throws"
    ):
      val registeredHook   = java.util.concurrent.atomic.AtomicReference[Option[Thread]](None)
      val unregisteredHook = java.util.concurrent.atomic.AtomicReference[Option[Thread]](None)
      val restoreAttempted = java.util.concurrent.atomic.AtomicBoolean(false)

      def throwingEchoRestore(enabled: Boolean): Either[String, Unit] =
        if !enabled then Right(())
        else
          restoreAttempted.set(true)
          throw RuntimeException("secondary echo restore failure")

      // 1) Primary IOException is preserved and the registered shutdown hook is removed.
      val ioError = assertThrows[IOException]:
        val _ = TtyEchoControl.withEchoRestoreHook(
          setEcho = throwingEchoRestore,
          registerShutdownHook = hook => registeredHook.set(Some(hook)),
          unregisterShutdownHook = hook => unregisteredHook.set(Some(hook))
        )(throw IOException("primary tty io failure"))
      assert(Option(ioError.getMessage).contains("primary tty io failure"))
      assert(restoreAttempted.get())
      assert(registeredHook.get().nonEmpty)
      assert(registeredHook.get() == unregisteredHook.get())

      val failingIoInput = new java.io.InputStream:
        override def read(): Int = throw IOException("primary stream read failure")
      val ioOut         = ByteArrayOutputStream()
      val streamIoError = assertThrows[IOException]:
        val _ = TerminalSudoCredentialProvider.readPasswordWithEchoToggle(
          "sudo symlink",
          failingIoInput,
          ioOut,
          throwingEchoRestore
        )
      assert(Option(streamIoError.getMessage).contains("primary stream read failure"))

      // 2) Primary InterruptedException and interrupt status are preserved, echo restore runs with
      //    deferred interrupt, and the shutdown hook is still removed.
      registeredHook.set(None)
      unregisteredHook.set(None)
      val sawClearInterrupt = java.util.concurrent.atomic.AtomicBoolean(false)
      def checkingThrowingEchoRestore(enabled: Boolean): Either[String, Unit] =
        if !enabled then Right(())
        else
          sawClearInterrupt.set(!Thread.currentThread().isInterrupted)
          throw RuntimeException("secondary echo restore failure")

      try
        val interruptError = assertThrows[InterruptedException]:
          val _ = TtyEchoControl.withEchoRestoreHook(
            setEcho = checkingThrowingEchoRestore,
            registerShutdownHook = hook => registeredHook.set(Some(hook)),
            unregisterShutdownHook = hook => unregisteredHook.set(Some(hook))
          ) {
            Thread.currentThread().interrupt()
            throw InterruptedException("primary tty interrupt")
          }
        assert(Option(interruptError.getMessage).contains("primary tty interrupt"))
        assert(sawClearInterrupt.get())
        assert(Thread.currentThread().isInterrupted)
        assert(registeredHook.get().nonEmpty)
        assert(registeredHook.get() == unregisteredHook.get())
      finally
        val _ = Thread.interrupted()

      sawClearInterrupt.set(false)
      val interruptingInput = new java.io.InputStream:
        override def read(): Int =
          Thread.currentThread().interrupt()
          throw InterruptedException("primary stream interrupt")
      val interruptOut = ByteArrayOutputStream()
      try
        val streamInterruptError = assertThrows[InterruptedException]:
          val _ = TerminalSudoCredentialProvider.readPasswordWithEchoToggle(
            "sudo symlink",
            interruptingInput,
            interruptOut,
            checkingThrowingEchoRestore
          )
        assert(Option(streamInterruptError.getMessage).contains("primary stream interrupt"))
        assert(sawClearInterrupt.get())
        assert(Thread.currentThread().isInterrupted)
      finally
        val _ = Thread.interrupted()

    test(
      "TtyEchoControl.runBoundedProcess covers inputFile, non-zero exit, spawn failure, timeout reaping, and mid-wait interrupt reaping"
    ):
      val tempRoot = tempDirectory("cli-tty-bounded-process")

      // (a) inputFile = Some(existingFile) wires stdin; inputFile = Some(missingFile) fails cleanly.
      val existingInput = Files.writeString(tempRoot.resolve("stdin.txt"), "echo-stdin-payload\n")
      val capturedOut   = tempRoot.resolve("captured.txt")
      val withInput     = TtyEchoControl.runBoundedProcess(
        argv = Vector("/bin/sh", "-c", "cat > \"$1\"", "_", capturedOut.toAbsolutePath.toString),
        inputFile = Some(existingInput),
        timeoutMillis = 5_000L
      )
      assert(withInput == Right(()))
      assert(Files.readString(capturedOut) == "echo-stdin-payload\n")

      val missingInput = tempRoot.resolve("missing-stdin.txt")
      val withMissing  = TtyEchoControl.runBoundedProcess(
        argv = Vector("/bin/sh", "-c", "exit 0"),
        inputFile = Some(missingInput),
        timeoutMillis = 5_000L
      )
      assert(withMissing match
        case Left(msg) => msg.startsWith("/bin/sh -c exit 0 failed (") && msg.endsWith(")")
        case Right(_)  => false)

      // (b) Non-zero exit status formatting.
      val nonZero = TtyEchoControl.runBoundedProcess(
        argv = Vector("/bin/sh", "-c", "exit 42"),
        inputFile = None,
        timeoutMillis = 5_000L
      )
      assert(nonZero == Left("/bin/sh -c exit 42 exited with status 42"))

      // (c) Nonexistent executable spawn failure.
      val missingExe = tempRoot.resolve("no-such-stty").toAbsolutePath.toString
      val spawnFail  = TtyEchoControl.runBoundedProcess(
        argv = Vector(missingExe, "-echo"),
        inputFile = None,
        timeoutMillis = 5_000L
      )
      assert(spawnFail match
        case Left(msg) => msg.startsWith(s"$missingExe -echo failed (") && msg.endsWith(")")
        case Right(_)  => false)

      // (d) Timeout kills and reaps the child PID before returning.
      val reapDeadline = Duration.ofSeconds(2L)

      def processIsDead(pid: Long, timeout: Duration): Boolean =
        val deadlineNanos = System.nanoTime() + timeout.toNanos
        def isDead        = ProcessHandle.of(pid).map(handle => !handle.isAlive).orElse(true)
        while !isDead && System.nanoTime() < deadlineNanos do Thread.sleep(10L)
        isDead

      def terminateHandleTree(handle: ProcessHandle): Unit =
        val descendants = scala.util.Try:
          scala.util.Using.resource(handle.descendants())(_.iterator().asScala.toVector)
        .getOrElse(Vector.empty)
        descendants.reverseIterator.foreach: descendant =>
          val _ = scala.util.Try(descendant.destroyForcibly())
        val _ = scala.util.Try(handle.destroyForcibly())

      def forceReapIfPresent(pidFile: Path): Unit =
        val candidates = Vector(pidFile, pidFile.resolveSibling(s"${pidFile.getFileName}.tmp"))
        candidates.foreach: candidate =>
          val pidOpt =
            scala.util.Try(Files.readString(candidate).trim.toLong).toOption.filter(_ > 0L)
          pidOpt.foreach: pid =>
            ProcessHandle.of(pid).ifPresent(terminateHandleTree)

      val timeoutPidFile = tempRoot.resolve("timeout.pid")
      val pidScript      = "echo $$ > \"$1.tmp\" && mv \"$1.tmp\" \"$1\" && exec sleep 60"
      try
        val startedNanos = System.nanoTime()
        val timedOut     = TtyEchoControl.runBoundedProcess(
          argv = Vector("/bin/sh", "-c", pidScript, "_", timeoutPidFile.toAbsolutePath.toString),
          inputFile = None,
          timeoutMillis = 1_000L
        )
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        assert(timedOut.left.exists(_.endsWith(" timed out")))
        if !Files.exists(timeoutPidFile) then
          throw java.lang.AssertionError(
            s"expected $timeoutPidFile to be written before timeout after ${elapsedMillis}ms (result=$timedOut)"
          )
        val timedOutPid = Files.readString(timeoutPidFile).trim.toLong
        assert(processIsDead(timedOutPid, reapDeadline))
      finally forceReapIfPresent(timeoutPidFile)

      // (e) Mid-wait interruption on a background thread reaps the child, restores the interrupt
      //     flag, and returns Left("... interrupted").
      val interruptPidFile = tempRoot.resolve("interrupt.pid")
      val outcomeRef       =
        java.util.concurrent.atomic.AtomicReference[Option[Either[String, Unit]]](None)
      val interruptedAfterRef  = java.util.concurrent.atomic.AtomicBoolean(false)
      val workerTask: Runnable = () =>
        val res = TtyEchoControl.runBoundedProcess(
          argv = Vector("/bin/sh", "-c", pidScript, "_", interruptPidFile.toAbsolutePath.toString),
          inputFile = None,
          timeoutMillis = 10_000L
        )
        interruptedAfterRef.set(Thread.currentThread().isInterrupted)
        val _ = Thread.interrupted()
        outcomeRef.set(Some(res))
      val worker = Thread(workerTask, "tty-bounded-process-interrupt-test")
      worker.setDaemon(true)
      try
        worker.start()
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
        while System.nanoTime() < deadlineNanos &&
          (!Files.exists(interruptPidFile) ||
            (worker.getState != Thread.State.TIMED_WAITING &&
              worker.getState != Thread.State.WAITING))
        do Thread.sleep(5L)
        assert(Files.exists(interruptPidFile))
        assert(
          worker.getState == Thread.State.TIMED_WAITING || worker.getState == Thread.State.WAITING
        )

        worker.interrupt()
        worker.join(5_000L)
        assert(!worker.isAlive)
        assert(interruptedAfterRef.get())
        assert(outcomeRef.get().exists(_.left.exists(_.endsWith(" interrupted"))))
        val interruptedPid = Files.readString(interruptPidFile).trim.toLong
        assert(processIsDead(interruptedPid, reapDeadline))
      finally
        if worker.isAlive then
          worker.interrupt()
          worker.join(2_000L)
        forceReapIfPresent(interruptPidFile)

    test(
      "TtyEchoControl.withEchoRestoreHook tolerates IllegalStateException during hook registration and unregistration on normal and throwing paths"
    ):
      val restoreCalls = java.util.concurrent.atomic.AtomicInteger(0)
      def recordEchoRestore(enabled: Boolean): Either[String, Unit] =
        assert(enabled)
        val _ = restoreCalls.incrementAndGet()
        Right(())
      def failShutdownHook(hook: Thread): Unit =
        val _ = hook
        throw IllegalStateException("Shutdown in progress")

      // 1) registerShutdownHook throws IllegalStateException on normal path.
      val unregisteredOnRegFail = java.util.concurrent.atomic.AtomicBoolean(false)
      val regFailNormal         = TtyEchoControl.withEchoRestoreHook(
        setEcho = recordEchoRestore,
        registerShutdownHook = failShutdownHook,
        unregisterShutdownHook = _ => unregisteredOnRegFail.set(true)
      )("normal-ok")
      assert(regFailNormal == "normal-ok")
      assert(restoreCalls.get() == 1)
      assert(unregisteredOnRegFail.get())

      // 2) Both registerShutdownHook and unregisterShutdownHook throw IllegalStateException on normal path.
      restoreCalls.set(0)
      val bothFailNormal = TtyEchoControl.withEchoRestoreHook(
        setEcho = recordEchoRestore,
        registerShutdownHook = failShutdownHook,
        unregisterShutdownHook = failShutdownHook
      )("both-ok")
      assert(bothFailNormal == "both-ok")
      assert(restoreCalls.get() == 1)

      // 3) Both registerShutdownHook and unregisterShutdownHook throw IllegalStateException on throwing path.
      restoreCalls.set(0)
      val bothFailError = assertThrows[IOException]:
        val _ = TtyEchoControl.withEchoRestoreHook(
          setEcho = recordEchoRestore,
          registerShutdownHook = failShutdownHook,
          unregisterShutdownHook = failShutdownHook
        )(throw IOException("primary body failure"))
      assert(Option(bothFailError.getMessage).contains("primary body failure"))
      assert(restoreCalls.get() == 1)

      // 4) unregisterShutdownHook throws IllegalStateException on normal and throwing paths.
      restoreCalls.set(0)
      val registered      = java.util.concurrent.atomic.AtomicBoolean(false)
      val unregFailNormal = TtyEchoControl.withEchoRestoreHook(
        setEcho = recordEchoRestore,
        registerShutdownHook = _ => registered.set(true),
        unregisterShutdownHook = failShutdownHook
      )("unreg-ok")
      assert(unregFailNormal == "unreg-ok")
      assert(registered.get())
      assert(restoreCalls.get() == 1)

      restoreCalls.set(0)
      registered.set(false)
      val unregFailError = assertThrows[IOException]:
        val _ = TtyEchoControl.withEchoRestoreHook(
          setEcho = recordEchoRestore,
          registerShutdownHook = _ => registered.set(true),
          unregisterShutdownHook = failShutdownHook
        )(throw IOException("primary unreg failure"))
      assert(Option(unregFailError.getMessage).contains("primary unreg failure"))
      assert(registered.get())
      assert(restoreCalls.get() == 1)

    test(
      "TerminalSudoCredentialProvider.requestSudoPassword handles console, /dev/tty echo toggle, unavailable tty, and echo failure"
    ):
      val request = SudoCredentialRequest(
        toolName = ToolName.trusted("neovim"),
        destinationPath = "/usr/local/bin/nvim",
        targetPath = "/opt/apps/neovim/bin/nvim",
        operation = "sudo ln -sfn \u001b[31m/opt/nvim\n/usr/local/bin/nvim"
      )
      val expectedOperationLine =
        "sudo password required for sudo ln -sfn ?[31m/opt/nvim /usr/local/bin/nvim"

      // 1) Console path: scrubs operation, passes prompt, zeroes char buffer, and bypasses /dev/tty.
      val consoleErr   = StringWriter()
      val consoleChars = "console-pass".toCharArray
      var seenPrompt   = Option.empty[String]
      val consoleIo    = new TerminalSudoIO:
        override def consolePasswordReader(): Option[String => Array[Char]] = Some: prompt =>
          seenPrompt = Some(prompt)
          consoleChars
        override def isDevTtyAvailable: Boolean =
          throw java.lang.AssertionError("console path must not probe /dev/tty")
        override def openDevTtyInput(): java.io.InputStream =
          throw java.lang.AssertionError("console path must not open /dev/tty input")
        override def openDevTtyOutput(): java.io.OutputStream =
          throw java.lang.AssertionError("console path must not open /dev/tty output")
        override def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
          throw java.lang.AssertionError(s"console path must not toggle /dev/tty echo ($enabled)")

      val consoleProvider: SudoCredentialProvider =
        TerminalSudoCredentialProvider(PrintWriter(consoleErr, true), consoleIo)
      val consoleResult = consoleProvider.requestSudoPassword(request)
      assert(consoleResult.isRight)
      consoleResult.foreach(_.close())
      assert(consoleChars.forall(_ == '\u0000'))
      assert(seenPrompt.contains("sudo password: "))
      assert(!consoleErr.toString.contains("\u001b["))
      assert(consoleErr.toString.contains(expectedOperationLine))

      val eofConsoleIo = new TerminalSudoIO:
        override def consolePasswordReader(): Option[String => Array[Char]] = Some(_ => null)
        override def isDevTtyAvailable: Boolean                             = false
        override def openDevTtyInput(): java.io.InputStream                 =
          throw java.lang.AssertionError("unexpected openDevTtyInput")
        override def openDevTtyOutput(): java.io.OutputStream =
          throw java.lang.AssertionError("unexpected openDevTtyOutput")
        override def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
          throw java.lang.AssertionError(s"unexpected setDevTtyEcho($enabled)")

      val eofProvider: SudoCredentialProvider =
        TerminalSudoCredentialProvider(PrintWriter(StringWriter(), true), eofConsoleIo)
      assert(eofProvider.requestSudoPassword(request) == Left(SudoCredentialError.Canceled))

      // 2) /dev/tty echo-toggle path: disables echo, prompts on tty, restores echo, closes streams.
      val ttyErr       = StringWriter()
      val ttyInClosed  = java.util.concurrent.atomic.AtomicBoolean(false)
      val ttyOutClosed = java.util.concurrent.atomic.AtomicBoolean(false)
      val ttyOutBuffer = ByteArrayOutputStream()
      var ttyEchoCalls = Vector.empty[Boolean]
      val ttyIo        = new TerminalSudoIO:
        override def consolePasswordReader(): Option[String => Array[Char]] = None
        override def isDevTtyAvailable: Boolean                             = true
        override def openDevTtyInput(): java.io.InputStream                 =
          new ByteArrayInputStream("tty-secret\n".getBytes(StandardCharsets.UTF_8)):
            override def close(): Unit =
              ttyInClosed.set(true)
              super.close()
        override def openDevTtyOutput(): java.io.OutputStream = new java.io.OutputStream:
          override def write(b: Int): Unit                             = ttyOutBuffer.write(b)
          override def write(b: Array[Byte], off: Int, len: Int): Unit =
            ttyOutBuffer.write(b, off, len)
          override def close(): Unit =
            ttyOutClosed.set(true)
            ttyOutBuffer.close()
        override def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
          ttyEchoCalls = ttyEchoCalls :+ enabled
          Right(())

      val ttyProvider: SudoCredentialProvider =
        TerminalSudoCredentialProvider(PrintWriter(ttyErr, true), ttyIo)
      val ttyResult = ttyProvider.requestSudoPassword(request)
      val ttyPrompt = ttyOutBuffer.toString(StandardCharsets.UTF_8)
      assert(ttyResult.isRight)
      ttyResult.foreach(_.close())
      assert(ttyEchoCalls == Vector(false, true))
      assert(ttyErr.toString.isEmpty)
      assert(!ttyPrompt.contains("\u001b["))
      assert(ttyPrompt.contains(s"$expectedOperationLine\n"))
      assert(ttyPrompt.endsWith("sudo password: \n"))
      assert(ttyInClosed.get())
      assert(ttyOutClosed.get())

      // 3) Unavailable /dev/tty path: fails cleanly without opening streams or toggling echo.
      val unavailableIo = new TerminalSudoIO:
        override def consolePasswordReader(): Option[String => Array[Char]] = None
        override def isDevTtyAvailable: Boolean                             = false
        override def openDevTtyInput(): java.io.InputStream                 =
          throw java.lang.AssertionError("unavailable tty must not open input")
        override def openDevTtyOutput(): java.io.OutputStream =
          throw java.lang.AssertionError("unavailable tty must not open output")
        override def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
          throw java.lang.AssertionError(s"unavailable tty must not toggle echo ($enabled)")

      val unavailableProvider: SudoCredentialProvider =
        TerminalSudoCredentialProvider(PrintWriter(StringWriter(), true), unavailableIo)
      assert(
        unavailableProvider.requestSudoPassword(request) ==
          Left(SudoCredentialError.Unavailable(
            "sudo credentials required, but no interactive terminal is available"
          ))
      )

      // 4) Echo disable failure path: reports reason, skips prompt/read, does not re-enable echo,
      //    and still closes both tty streams.
      val echoFailInClosed  = java.util.concurrent.atomic.AtomicBoolean(false)
      val echoFailOutClosed = java.util.concurrent.atomic.AtomicBoolean(false)
      val echoFailReadTried = java.util.concurrent.atomic.AtomicBoolean(false)
      val echoFailOutBuf    = ByteArrayOutputStream()
      var echoFailCalls     = Vector.empty[Boolean]
      val echoFailIo        = new TerminalSudoIO:
        override def consolePasswordReader(): Option[String => Array[Char]] = None
        override def isDevTtyAvailable: Boolean                             = true
        override def openDevTtyInput(): java.io.InputStream = new java.io.InputStream:
          override def read(): Int =
            echoFailReadTried.set(true)
            -1
          override def close(): Unit = echoFailInClosed.set(true)
        override def openDevTtyOutput(): java.io.OutputStream = new java.io.OutputStream:
          override def write(b: Int): Unit                             = echoFailOutBuf.write(b)
          override def write(b: Array[Byte], off: Int, len: Int): Unit =
            echoFailOutBuf.write(b, off, len)
          override def close(): Unit = echoFailOutClosed.set(true)
        override def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
          echoFailCalls = echoFailCalls :+ enabled
          Left("stty -echo exited with status 1")

      val echoFailProvider: SudoCredentialProvider =
        TerminalSudoCredentialProvider(PrintWriter(StringWriter(), true), echoFailIo)
      val echoFailResult = echoFailProvider.requestSudoPassword(request)
      assert(echoFailResult match
        case Left(SudoCredentialError.Unavailable(msg)) =>
          msg.contains("terminal password input is unavailable") &&
          msg.contains("stty -echo exited with status 1")
        case _ => false)
      assert(echoFailCalls == Vector(false))
      assert(!echoFailReadTried.get())
      assert(echoFailOutBuf.size() == 0)
      assert(echoFailInClosed.get())
      assert(echoFailOutClosed.get())

    test(
      "readPasswordFromStream enforces exact maxPasswordBytes boundary, drains overflow through newline, and replaces malformed UTF-8"
    ):
      assert(TerminalSudoCredentialProvider.maxPasswordBytes == 4096)

      // Exact 4096-byte password is accepted.
      val exactBytes =
        Array.fill[Byte](TerminalSudoCredentialProvider.maxPasswordBytes)('a'.toByte) :+ '\n'.toByte
      val exactOut    = ByteArrayOutputStream()
      val exactResult = TerminalSudoCredentialProvider.readPasswordFromStream(
        "sudo symlink",
        ByteArrayInputStream(exactBytes),
        exactOut
      )
      assert(exactResult.isRight)
      exactResult.foreach(_.close())
      assert(exactOut.toString(StandardCharsets.UTF_8).endsWith("sudo password: \n"))

      // Exact 4097-byte password is rejected as exceeding the supported length.
      val oneOverBytes =
        Array.fill[Byte](TerminalSudoCredentialProvider.maxPasswordBytes + 1)('a'.toByte) :+
          '\n'.toByte
      val oneOverOut    = ByteArrayOutputStream()
      val oneOverResult = TerminalSudoCredentialProvider.readPasswordFromStream(
        "sudo symlink",
        ByteArrayInputStream(oneOverBytes),
        oneOverOut
      )
      assert(oneOverResult match
        case Left(SudoCredentialError.Unavailable(msg)) =>
          msg.contains("exceeds the supported length")
        case _ => false)
      assert(oneOverOut.toString(StandardCharsets.UTF_8).endsWith("sudo password: \n"))

      // Overflow drains through the terminating newline while leaving a trailing second line unread.
      val overflowLine =
        Array.fill[Byte](TerminalSudoCredentialProvider.maxPasswordBytes + 1)('b'.toByte) ++
          "overflow-tail\n".getBytes(StandardCharsets.UTF_8)
      val trailingLine = "next-shell-command\n"
      val drainInput   =
        ByteArrayInputStream(overflowLine ++ trailingLine.getBytes(StandardCharsets.UTF_8))
      val drainOut    = ByteArrayOutputStream()
      val drainResult = TerminalSudoCredentialProvider.readPasswordFromStream(
        "sudo symlink",
        drainInput,
        drainOut
      )
      assert(drainResult match
        case Left(SudoCredentialError.Unavailable(msg)) =>
          msg.contains("exceeds the supported length")
        case _ => false)
      assert(String(drainInput.readAllBytes(), StandardCharsets.UTF_8) == trailingLine)

      // Malformed UTF-8 bytes decode via CodingErrorAction.REPLACE without throwing.
      val malformedUtf8 = Array[Byte](
        0x80.toByte,
        0xff.toByte,
        0xc3.toByte,
        0x28.toByte,
        '\n'.toByte
      )
      val malformedOut    = ByteArrayOutputStream()
      val malformedResult = TerminalSudoCredentialProvider.readPasswordFromStream(
        "sudo symlink",
        ByteArrayInputStream(malformedUtf8),
        malformedOut
      )
      assert(malformedResult.isRight)
      malformedResult.foreach(_.close())
      assert(malformedOut.toString(StandardCharsets.UTF_8).endsWith("sudo password: \n"))

    test(
      "fail-fast cancellation under sudo barrier retires cancelled ANSI progress rows before sudo prompt"
    ):
      val tempRoot = tempDirectory("cli-sudo-barrier-cancel-retire")
      val appsDir  = tempRoot.resolve("apps")
      val s0Link   = tempRoot.resolve("links/s0")
      val s0Dir    = appsDir.resolve("s0")
      val s1Dir    = appsDir.resolve("s1")
      val s2Dir    = appsDir.resolve("s2")
      Files.createDirectories(s0Link.getParent)

      val s2Started     = java.util.concurrent.CountDownLatch(1)
      val s2Interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
      val progressBuf   = StringWriter()
      val renderer      = CliApplyEventRenderer(PrintWriter(progressBuf, true), CliOutputStyle.Ansi)
      val promptSnapshot =
        java.util.concurrent.atomic.AtomicReference[Option[(String, String)]](None)

      val downloadClient = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          if url.endsWith("/s0") then
            val bytes = "s0-bin".getBytes(StandardCharsets.UTF_8)
            val tmp   = Files.createTempFile(tempRoot, "s0-", ".bin")
            Files.write(tmp, bytes)
            progressObserver.onProgress(BinaryDownloadProgress.Started(
              url,
              Some(bytes.length.toLong)
            ))
            progressObserver.onProgress(BinaryDownloadProgress.Finished(
              url,
              bytes.length.toLong,
              Some(bytes.length.toLong)
            ))
            Right(BinaryDownloadArtifact(
              tmp,
              UrlProvenance.direct(url),
              binstaller.config.Sha256Digest.fromString(
                java.util.HexFormat.of().formatHex(
                  java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                )
              ).toOption.get,
              bytes.length.toLong
            ))
          else if url.endsWith("/s1") then
            progressObserver.onProgress(BinaryDownloadProgress.Started(url, Some(100L)))
            requireRendezvous(s2Started, "s2 download to start")
            Left(BinaryDownloadError(url, "s1 failed"))
          else
            progressObserver.onProgress(BinaryDownloadProgress.Started(url, Some(1000L)))
            s2Started.countDown()
            try
              Thread.sleep(30_000L)
              Left(BinaryDownloadError(url, "s2 unexpected completion"))
            catch
              case interrupted: InterruptedException =>
                s2Interrupted.set(true)
                throw interrupted

      val commandExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          if spec.argv.contains("true") then
            Left(CommandExecutionError(spec, "auth required", Some(1)))
          else Right(())

      val sudoCredentials = new SudoCredentialProvider:
        def requestSudoPassword(
            request: SudoCredentialRequest
        ): Either[SudoCredentialError, SudoPassword] =
          // Snapshot ANSI buffer right when sudo prompt starts, then call finish(): if renderer
          // still had an active concurrent row, finish() would emit cursor-up / erase sequences.
          val beforePrompt = progressBuf.toString
          renderer.finish()
          val emittedByFinish = progressBuf.toString.substring(beforePrompt.length)
          promptSnapshot.set(Some(beforePrompt -> emittedByFinish))
          Left(SudoCredentialError.Canceled)

      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: sudo-barrier-cancel
                    |spec:
                    |  policy:
                    |    appsDir: "$appsDir"
                    |    allowSudoSymlinks: true
                    |    allowMissingChecksums: true
                    |    continueOnError: false
                    |  vars: {}
                    |  versions:
                    |    s0: "1.0.0"
                    |    s1: "1.0.0"
                    |    s2: "1.0.0"
                    |  plan:
                    |    - name: s0
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: s0
                    |        installDir: "$s0Dir"
                    |        createDirectories: [bin]
                    |        download:
                    |          url: https://example.invalid/s0
                    |          filename: s0
                    |        executables:
                    |          - path: bin/s0
                    |        symlinks:
                    |          - path: "$s0Link"
                    |            target: bin/s0
                    |            sudo: true
                    |    - name: s1
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: s1
                    |        installDir: "$s1Dir"
                    |        createDirectories: [bin]
                    |        download:
                    |          url: https://example.invalid/s1
                    |          filename: s1
                    |        executables:
                    |          - path: bin/s1
                    |    - name: s2
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: s2
                    |        installDir: "$s2Dir"
                    |        createDirectories: [bin]
                    |        download:
                    |          url: https://example.invalid/s2
                    |          filename: s2
                    |        executables:
                    |          - path: bin/s2
                    |""".stripMargin
      val configFile = Files.writeString(tempRoot.resolve("sudo-barrier.yaml"), yaml)
      val installer  = DirectBinaryInstaller(
        downloadClient,
        InstallFileSystem.nio,
        commandExecutor,
        sudoCredentials
      )
      val service = testResolvingService(
        httpTextClient = new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Left(HttpTextError(url, "unused"))
        ,
        installer = installer,
        stateStore = ApplyStateStore.nio(tempRoot)
      )
      val result = service.applyWithEvents(
        InstallerOptions(
          configPath = configFile.toString,
          statePath = None,
          resetState = ResetState.Disabled,
          verboseOutput = binstaller.core.VerboseOutput.Disabled,
          applyParallelism = ApplyParallelism.fromInt(3).toOption.get
        ),
        renderer
      )
      assert(result.status == InstallerRunStatus.Failed)
      assert(s2Interrupted.get())
      val snapshot = promptSnapshot
        .get()
        .getOrElse(throw java.lang.AssertionError("expected sudo prompt to run"))
      val plainBeforePrompt = stripAnsi(snapshot._1)
      assert(plainBeforePrompt.contains("⬇ downloading s2"))
      assert(!plainBeforePrompt.contains("❌ failed s2"))
      assert(!plainBeforePrompt.contains("✅ completed s2"))
      assert(plainBeforePrompt.contains("❌ failed s1"))
      assert(plainBeforePrompt.contains("✅ completed s0"))
      // Before sudo prompt ran, s2's progress row was already retired and ProgressBlockDisplay
      // was completely idle (finish() emitted zero ANSI cursor-up / erase sequences).
      assert(snapshot._2.isEmpty)

  private def runCli(
      args: Vector[String],
      service: BinaryInstallerService = StubBinaryInstallerService,
      outputStyle: CliOutputStyle = CliOutputStyle.Ansi
  ): CliRunResult =
    val outBuffer = StringWriter()
    val errBuffer = StringWriter()
    val out       = PrintWriter(outBuffer, true)
    val err       = PrintWriter(errBuffer, true)
    val exitCode  = CliModule.commandLine(service, out, err, outputStyle).execute(args*)
    CliRunResult(exitCode, outBuffer.toString, errBuffer.toString)

  private def renderedToolNames(output: String): Vector[String] =
    stripAnsi(output).linesIterator.toVector.collect:
      case ToolHeading(name) => name

  private def stripAnsi(output: String): String = output.replaceAll("\u001b\\[[;\\d]*m", "")

  private val CursorUpPattern = """\u001b\[(\d+)A""".r

  private def maxCursorUpLines(output: String): Int =
    CursorUpPattern.findAllMatchIn(output).map(_.group(1).toInt).foldLeft(0)(_ max _)

  // DECAWM: `ESC[?7l` switches terminal auto-wrap off and `ESC[?7h` switches it back on.
  private val AutoWrapOff = "\u001b[?7l"
  private val AutoWrapOn  = "\u001b[?7h"

  /** What the terminal receives while auto-wrap is on: every closed wrap-off span is removed. */
  private def outputWithAutoWrapOn(output: String): String =
    output.replaceAll(s"(?s)${Pattern.quote(AutoWrapOff)}.*?${Pattern.quote(AutoWrapOn)}", "")

  private def defaultConfigPath: String = Path.of("config.yaml").toAbsolutePath.normalize().toString

  private def positiveParallelism(value: Int): ApplyParallelism =
    ApplyParallelism.fromInt(value) match
      case Right(parallelism) => parallelism
      case Left(error) => throw java.lang.AssertionError(s"unexpected parallelism error: $error")

  private def writeConfig(tempRoot: Path, content: String): Path =
    val path = tempRoot.resolve("profile.yaml")
    Files.writeString(path, content)
    path

  private def noWriteYaml(appsDir: Path, stateFile: String): String =
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: no-writes
       |spec:
       |  policy:
       |    appsDir: "$appsDir"
       |    stateFile: "$stateFile"
       |    allowSudoSymlinks: true
       |  vars: {}
       |  versions:
       |    alpha: "1.0.0"
       |  plan:
       |    - name: alpha
       |      kind: binary-tool
       |      spec:
       |        versionRef: alpha
       |        installDir: "$appsDir/alpha"
       |        download:
       |          url: https://example.invalid/alpha
       |          filename: alpha
       |        executables:
       |          - path: bin/alpha
       |        symlinks:
       |          - path: bin/a
       |            target: bin/alpha
       |          - path: /usr/local/bin/alpha
       |            target: "$appsDir/alpha/bin/alpha"
       |            sudo: true
       |""".stripMargin

  private def progressYaml(
      appsDir: Path,
      version: String = "1.0.0",
      toolName: String = "alpha",
      downloadUrl: String = "https://example.invalid/alpha"
  ): String = s"""
                 |apiVersion: binstaller.io/v1alpha1
                 |kind: BinaryDistributionProfile
                 |metadata:
                 |  name: progress
                 |spec:
                 |  policy:
                 |    appsDir: "$appsDir"
                 |  vars: {}
                 |  versions:
                 |    $toolName: "$version"
                 |  plan:
                 |    - name: $toolName
                 |      kind: binary-tool
                 |      spec:
                 |        versionRef: $toolName
                 |        installDir: "$appsDir/$toolName"
                 |        download:
                 |          url: $downloadUrl
                 |          filename: $toolName
                 |        executables:
                 |          - path: bin/$toolName
                 |""".stripMargin

  private def parallelProgressYaml(appsDir: Path): String =
    multiToolProgressYaml(appsDir, Vector("alpha", "beta"))

  private def multiToolProgressYaml(
      appsDir: Path,
      tools: Vector[String],
      continueOnError: Boolean = false
  ): String =
    val versionsBlock = tools.map(name => s"""    $name: "1.0.0"""").mkString("\n")
    val planBlock     = tools.map: name =>
      s"""    - name: $name
         |      kind: binary-tool
         |      spec:
         |        versionRef: $name
         |        installDir: "$appsDir/$name"
         |        download:
         |          url: https://example.invalid/$name
         |          filename: $name
         |        executables:
         |          - path: bin/$name""".stripMargin
    .mkString("\n")
    s"""apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: multi-progress
       |spec:
       |  policy:
       |    appsDir: "$appsDir"
       |    continueOnError: $continueOnError
       |  vars: {}
       |  versions:
       |$versionsBlock
       |  plan:
       |$planBlock
       |""".stripMargin

  private def findExampleConfig(): Path =
    val directCandidate = sys.props
      .get("binstaller.exampleConfig")
      .filter(_.nonEmpty)
      .iterator
      .map(Path.of(_).toAbsolutePath)
    (directCandidate ++ repoRootCandidates.map(_.resolve("config.example.yaml")))
      .find(Files.isRegularFile(_))
      .getOrElse(
        throw java.lang.AssertionError(
          s"could not find config.example.yaml from ${Path.of("").toAbsolutePath}"
        )
      )

  private def repoRootCandidates: Iterator[Path] =
    sys.props.get("binstaller.repoRoot").iterator.map(Path.of(_).toAbsolutePath) ++
      Iterator.iterate(Path.of("").toAbsolutePath)(_.getParent).takeWhile(_ != null)

  private val ToolHeading = """^\d+\. (\S+)$""".r

  private val configExamplePath: Path = findExampleConfig()

  private val exampleResolutionOptions: ResolutionOptions = ResolutionOptions(
    Map("HOME" -> "/home/test"),
    binstaller.core.SensitiveValueRedactions.empty,
    HostPlatform("linux", "amd64")
  )

  private val noNetworkMetadataClient: BinaryMetadataClient = url =>
    Left(BinaryMetadataError(url, s"unexpected metadata request in CLI test: $url"))

  private val noNetworkDownloadClient: BinaryDownloadClient = (url, _) =>
    Left(BinaryDownloadError(url, s"unexpected download request in CLI test: $url"))

  private val noNetworkInstaller: DirectBinaryInstaller =
    DirectBinaryInstaller(noNetworkDownloadClient, InstallFileSystem.nio)

  private def testResolvingService(
      httpTextClient: HttpTextClient,
      installer: DirectBinaryInstaller = noNetworkInstaller,
      stateStore: ApplyStateStore = ApplyStateStore.cwd,
      metadataClient: BinaryMetadataClient = noNetworkMetadataClient,
      lockFileStore: LockFileStore = LockFileStore.nio,
      resolutionOptions: ResolutionOptions = exampleResolutionOptions
  ): BinaryInstallerService = BinaryInstallerService.resolving(
    httpTextClient,
    installer,
    stateStore,
    metadataClient,
    lockFileStore,
    resolutionOptions
  )

  private val resolvingService: BinaryInstallerService = testResolvingService(
    httpTextClient = FakeHttpTextClient("v1.34.0"),
    resolutionOptions = exampleResolutionOptions
  )

  private def resolvingServiceWithStateRoot(stateRoot: Path): BinaryInstallerService =
    testResolvingService(
      httpTextClient = FakeHttpTextClient("v1.34.0"),
      stateStore = ApplyStateStore.nio(stateRoot),
      resolutionOptions = exampleResolutionOptions
    )

  private val exampleToolNames: Vector[String] = Vector(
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

private final case class CliRunResult(exitCode: Int, out: String, err: String)

private final case class CommandOptionsCase(
    args: Vector[String],
    recordedOptions: RecordingInstallerService => Option[InstallerOptions],
    expectedOptions: InstallerOptions
)

private object ExceptionalApplyInstallerService extends BinaryInstallerService:
  val message: String = "apply failed after progress started"

  def planWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult = StubBinaryInstallerService.planWithEvents(options, eventObserver)

  def applyWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult =
    eventObserver.onEvent(InstallerEvent.DownloadProgress(
      ToolName.trusted("alpha"),
      "https://example.invalid/alpha",
      0L,
      Some(10L),
      DownloadProgressStatus.Started,
      Duration.ZERO
    ))
    throw IllegalStateException(message)

  def versions(options: InstallerOptions): InstallerResult =
    StubBinaryInstallerService.versions(options)

  def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult =
    StubBinaryInstallerService.lock(options, lockOptions)

private final class FakeHttpTextClient(text: String) extends HttpTextClient:

  def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
    if url == "https://dl.k8s.io/release/stable.txt" then
      Right(HttpTextResponse(text, UrlProvenance.direct(url)))
    else Left(HttpTextError(url, s"unexpected URL $url"))

private final class RedirectingHttpTextClient(text: String, provenance: UrlProvenance)
    extends HttpTextClient:

  override def getText(url: String): Either[HttpTextError, String] =
    getTextWithProvenance(url).map(_.text)

  override def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
    if url == provenance.initialUrl then Right(HttpTextResponse(text, provenance))
    else Left(HttpTextError(url, s"unexpected URL $url"))

/**
 * Await a test rendezvous latch, aborting with a named message on timeout rather than silently
 * proceeding (the old `val _ = await(...)` shape) or hanging the suite.
 */
private def requireRendezvous(latch: CountDownLatch, description: String): Unit =
  if !latch.await(5, TimeUnit.SECONDS) then
    throw java.lang.AssertionError(s"rendezvous timed out waiting for $description")

/**
 * Writes a literal payload to a temp artifact, so a CLI fake states only its progress behaviour.
 *
 * Core has an equivalent base for its own fakes, but that one is `private[core]`.
 */
private def testArtifact(url: String, bytes: Array[Byte]): BinaryDownloadArtifact =
  val path = CliModuleTest.createTrackedArtifactFile()
  Files.write(path, bytes)
  val hex = java.security.MessageDigest
    .getInstance("SHA-256")
    .digest(bytes)
    .map(byte => f"${byte & 0xff}%02x")
    .mkString
  val digest = Sha256Digest.fromString(hex) match
    case Right(value) => value
    case Left(error)  => throw java.lang.AssertionError(s"unexpected test digest: $error")
  BinaryDownloadArtifact(path, UrlProvenance.direct(url), digest, bytes.length.toLong)

private final class ProgressBinaryDownloadClient(bytes: Array[Byte]) extends BinaryDownloadClient:

  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    val halfway = bytes.length.toLong / 2L
    val total   = Some(bytes.length.toLong)
    progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
    progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, halfway, total))
    progressObserver.onProgress(BinaryDownloadProgress.Finished(url, bytes.length.toLong, total))
    Right(testArtifact(url, bytes))

private final class IndeterminateProgressBinaryDownloadClient(bytes: Array[Byte])
    extends BinaryDownloadClient:

  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    val step1 = bytes.length.toLong / 3L
    val step2 = (bytes.length.toLong * 2L) / 3L
    progressObserver.onProgress(BinaryDownloadProgress.Started(url, None))
    progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, step1, None))
    progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, step2, None))
    progressObserver.onProgress(BinaryDownloadProgress.Finished(url, bytes.length.toLong, None))
    Right(testArtifact(url, bytes))

private final class CountingProgressBinaryDownloadClient(payloads: Map[String, Array[Byte]])
    extends BinaryDownloadClient:
  var calls: Int = 0

  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] = payloads.get(url) match
    case None        => Left(BinaryDownloadError(url, s"unexpected URL $url"))
    case Some(bytes) =>
      calls += 1
      val total   = Some(bytes.length.toLong)
      val halfway = bytes.length.toLong / 2L
      progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
      progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, halfway, total))
      progressObserver.onProgress(BinaryDownloadProgress.Finished(url, bytes.length.toLong, total))
      Right(testArtifact(url, bytes))

private final class ConcurrentProgressBinaryDownloadClient(payloads: Map[String, Array[Byte]])
    extends BinaryDownloadClient:

  private val starts = CountDownLatch(payloads.size)

  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] = payloads.get(url) match
    case None        => Left(BinaryDownloadError(url, s"unexpected URL $url"))
    case Some(bytes) =>
      val total   = Some(bytes.length.toLong)
      val halfway = bytes.length.toLong / 2L
      progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
      starts.countDown()
      requireRendezvous(starts, "all concurrent downloads to start")
      progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, halfway, total))
      progressObserver.onProgress(BinaryDownloadProgress.Finished(url, bytes.length.toLong, total))
      Right(testArtifact(url, bytes))

private final class MidFailureDownloadClient(
    failingUrls: Set[String],
    payloads: Map[String, Array[Byte]],
    rendezvousCount: Int
) extends BinaryDownloadClient:
  private val starts = CountDownLatch(rendezvousCount)

  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
    if failingUrls.contains(url) then
      progressObserver.onProgress(BinaryDownloadProgress.Started(url, Some(100L)))
      starts.countDown()
      requireRendezvous(starts, "initial wave downloads to start")
      progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, 40L, Some(100L)))
      Left(BinaryDownloadError(url, "connection reset mid-stream"))
    else
      payloads.get(url) match
        case None        => Left(BinaryDownloadError(url, s"unexpected URL $url"))
        case Some(bytes) =>
          val total   = Some(bytes.length.toLong)
          val halfway = bytes.length.toLong / 2L
          progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
          starts.countDown()
          requireRendezvous(starts, "initial wave downloads to start")
          progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, halfway, total))
          progressObserver.onProgress(
            BinaryDownloadProgress.Finished(url, bytes.length.toLong, total)
          )
          Right(testArtifact(url, bytes))

private final class WaveConcurrentDownloadClient(
    payloads: Map[String, Array[Byte]],
    firstWaveSize: Int
) extends BinaryDownloadClient:
  private val firstWave = CountDownLatch(firstWaveSize)

  def downloadArtifactWithProvenance(
      url: String,
      progressObserver: BinaryDownloadProgressObserver
  ): Either[BinaryDownloadError, BinaryDownloadArtifact] = payloads.get(url) match
    case None        => Left(BinaryDownloadError(url, s"unexpected URL $url"))
    case Some(bytes) =>
      val total   = Some(bytes.length.toLong)
      val halfway = bytes.length.toLong / 2L
      progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
      firstWave.countDown()
      requireRendezvous(firstWave, "first wave concurrent downloads to start")
      progressObserver.onProgress(BinaryDownloadProgress.Advanced(url, halfway, total))
      progressObserver.onProgress(BinaryDownloadProgress.Finished(url, bytes.length.toLong, total))
      Right(testArtifact(url, bytes))

private final class RecordingInstallerService extends BinaryInstallerService:

  private var recordedPlanOptions: Option[InstallerOptions]     = None
  private var recordedApplyOptions: Option[InstallerOptions]    = None
  private var recordedVersionsOptions: Option[InstallerOptions] = None
  private var recordedLockOptions: Option[LockOptions]          = None
  private var recordedLockInstaller: Option[InstallerOptions]   = None

  def planOptions: Option[InstallerOptions] = recordedPlanOptions

  def applyOptions: Option[InstallerOptions] = recordedApplyOptions

  def versionsOptions: Option[InstallerOptions] = recordedVersionsOptions

  def lockOptions: Option[LockOptions] = recordedLockOptions

  def lockInstallerOptions: Option[InstallerOptions] = recordedLockInstaller

  def planWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult =
    recordedPlanOptions = Some(options)
    InstallerResult(Vector("plan"), InstallerRunStatus.Succeeded)

  def applyWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult =
    recordedApplyOptions = Some(options)
    InstallerResult(Vector("apply"), InstallerRunStatus.Succeeded)

  def versions(options: InstallerOptions): InstallerResult =
    recordedVersionsOptions = Some(options)
    InstallerResult(Vector("versions"), InstallerRunStatus.Succeeded)

  def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult =
    recordedLockInstaller = Some(options)
    recordedLockOptions = Some(lockOptions)
    InstallerResult(Vector("lock"), InstallerRunStatus.Succeeded)
