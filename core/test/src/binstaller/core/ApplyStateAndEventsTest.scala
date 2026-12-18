package binstaller.core

import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import scala.jdk.CollectionConverters.*
import upickle.default.read
import upickle.default.write

/** Apply-state persistence and resume, and the renderer-agnostic event contract. */
object ApplyStateAndEventsTest extends TestSuite with CoreTestSupport:

  /** The two-tool profile with a local symlink on alpha, for resume checks on symlinks. */
  private def symlinkedToolYaml(tempRoot: Path, stateFile: String): String =
    twoToolYaml(tempRoot, stateFile).replace(
      "          - path: bin/alpha\n",
      "          - path: bin/alpha\n        symlinks:\n          - path: bin/a\n" +
        "            target: bin/alpha\n"
    )

  /** Minimal multi-tool profile with pinned direct binaries and an explicit state file. */
  private def multiToolStateYaml(
      tempRoot: Path,
      stateFile: String,
      toolNames: Vector[String]
  ): String =
    val appsDir      = tempRoot.resolve("apps")
    val versionsYaml = toolNames.map(name => s"""    $name: "1.0.0"""").mkString("\n")
    val planYaml     = toolNames
      .map: name =>
        s"""    - name: $name
           |      kind: binary-tool
           |      spec:
           |        versionRef: $name
           |        installDir: "$appsDir/$name"
           |        createDirectories:
           |          - bin
           |        download:
           |          url: https://example.invalid/$name
           |          filename: $name
           |        executables:
           |          - path: bin/$name""".stripMargin
      .mkString("\n")
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: duplicate-state-profile
       |spec:
       |  policy:
       |    appsDir: "$appsDir"
       |    stateFile: "$stateFile"
       |  vars: {}
       |  versions:
       |$versionsYaml
       |  plan:
       |$planYaml
       |""".stripMargin

  val tests: Tests = Tests:
    test("installer event context measures elapsed time from injected monotonic clock"):
      var now     = 1_000L
      val context = InstallerEventContext.start(InstallerEventObserver.none, () => now)

      now = 1_250L

      assert(context.elapsedTime == Duration.ofNanos(250L))

    test("run statistics use structured results rather than rendered wording"):
      val statistics = InstallerRunStatistics.fromResult(InstallerResult(
        lines = Vector("wording can change freely"),
        status = InstallerRunStatus.Failed,
        terminalResults = Vector(
          TerminalToolResult.Completed(toolName("alpha"), "/apps/alpha"),
          TerminalToolResult.Failed(toolName("beta"), "boom")
        ),
        skippedTools = 3
      ))

      assert(statistics == InstallerRunStatistics(installed = 1, failed = 1, skipped = 3))

    test("completed state entries are skipped and failed entries are retried"):
      val tempRoot     = tempDirectory("core-state-resume")
      val config       = writeConfig(tempRoot, twoToolYaml(tempRoot, "resume.state.json"))
      val firstService = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Right("alpha".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta"  -> Left("network unavailable")
        ))
      )

      val firstResult = firstService.apply(applyOptions(config))

      assert(firstResult.status == InstallerRunStatus.Failed)
      assert(Files.isRegularFile(tempRoot.resolve("apps/alpha/bin/alpha")))
      assert(!Files.exists(tempRoot.resolve("apps/beta")))

      val secondService = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      val skippedResult = secondService.apply(
        applyOptions(config).copy(selection = ToolSelection(Vector.empty, Vector("beta")))
      )

      assert(skippedResult.status == InstallerRunStatus.Succeeded)
      assert(skippedResult.lines == Vector("skipped alpha: already completed in state"))
      assert(!Files.exists(tempRoot.resolve("apps/beta")))

      val retryResult = secondService.apply(applyOptions(config))
      val state       = loadState(tempRoot, "resume.state.json")

      assert(retryResult.status == InstallerRunStatus.Succeeded)
      assert(retryResult.lines.exists(_.contains("skipped alpha")))
      assert(retryResult.lines.exists(_.contains("installed beta")))
      assert(Files.isRegularFile(tempRoot.resolve("apps/beta/bin/beta")))
      assert(state.tools.map(tool => tool.name.value -> tool.status) ==
        Vector(
          "alpha" -> ApplyStateToolStatus.Completed,
          "beta"  -> ApplyStateToolStatus.Completed
        ))
      assert(!hasTempStateFile(tempRoot, "resume.state.json"))

    test("incompatible state fails clearly unless reset-state is enabled"):
      val tempRoot  = tempDirectory("core-state-reset")
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, "mismatch.state.json"))
      val store     = ApplyStateStore.nio(tempRoot)
      val statePath = tempRoot.resolve("mismatch.state.json")
      store.save(
        statePath,
        ApplyState.empty("other-profile", "other-fingerprint")
      ) match
        case Right(())   => ()
        case Left(error) => abort(s"failed to seed state: $error")
      val service = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val mismatchResult = service.apply(applyOptions(config))
      val resetResult    = service.apply(applyOptions(config).copy(resetState = ResetState.Enabled))

      assert(mismatchResult.status == InstallerRunStatus.Failed)
      assert(mismatchResult.lines.exists(_.contains("does not match this manifest")))
      assert(mismatchResult.lines.exists(_.contains("--reset-state")))
      assert(resetResult.status == InstallerRunStatus.Succeeded)
      assert(loadState(tempRoot, "mismatch.state.json").profileName == "resume-profile")

    test("plan refuses a --state path that apply refuses, with the same message"):
      val tempRoot = tempDirectory("core-state-plan-path")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "plan.state.json"))
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      val options  = applyOptions(config).copy(statePath = Some("/tmp/elsewhere/x.state.json"))

      val planResult  = service.plan(options)
      val applyResult = service.apply(options)

      assert(planResult.status == InstallerRunStatus.Failed)
      assert(planResult.lines == Vector(
        "state path '/tmp/elsewhere/x.state.json' is invalid: absolute state paths are not allowed"
      ))
      assert(applyResult.status == InstallerRunStatus.Failed)
      assert(applyResult.lines == planResult.lines)
      assert(!Files.exists(tempRoot.resolve("apps")))

    test("state schema version is validated before resume"):
      val tempRoot  = tempDirectory("core-state-schema")
      val stateFile = "schema.state.json"
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      val service   = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      val store        = ApplyStateStore.nio(tempRoot)
      val incompatible = loadState(tempRoot, stateFile).copy(schemaVersion = 999)
      store.save(tempRoot.resolve(stateFile), incompatible) match
        case Left(error) => abort(s"failed to seed state: $error")
        case Right(())   => ()

      val result = service.apply(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("schema version 999")))
      assert(result.lines.exists(_.contains("expected 1")))

    test("completed state is retried when installed executables disappear"):
      val tempRoot  = tempDirectory("core-state-drift")
      val stateFile = "drift.state.json"
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      val service   = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      val alpha = tempRoot.resolve("apps/alpha/bin/alpha")
      Files.delete(alpha)

      val result = service.apply(
        applyOptions(config).copy(selection = ToolSelection(Vector("alpha"), Vector.empty))
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.exists(_.contains("installed alpha")))
      assert(Files.isRegularFile(alpha))

    test("a completed tool is skipped while its symlink still points at the installed target"):
      val tempRoot = tempDirectory("core-state-symlink-kept")
      val config   = writeConfig(tempRoot, symlinkedToolYaml(tempRoot, "symlink.state.json"))
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)

      val result = service.apply(applyOptions(config))

      assert(result.lines.contains("skipped alpha: already completed in state"))

    test("completed state is retried when an installed symlink points elsewhere"):
      val tempRoot = tempDirectory("core-state-symlink-drift")
      val config   = writeConfig(tempRoot, symlinkedToolYaml(tempRoot, "symlink.state.json"))
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      val link = tempRoot.resolve("apps/alpha/bin/a")
      Files.delete(link)
      Files.createSymbolicLink(link, tempRoot.resolve("apps/beta/bin/beta"))

      val result = service.apply(applyOptions(config))

      assert(result.lines.exists(_.contains("installed alpha")))
      assert(Files.readSymbolicLink(link) == tempRoot.resolve("apps/alpha/bin/alpha"))

    test("a completed tool is reinstalled when its resolved download URL changes"):
      val tempRoot = tempDirectory("core-state-resolver-drift")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(
        tempRoot,
        kubectlResolverYaml.replace(
          "appsDir: \"${HOME}/.apps\"",
          s"appsDir: \"$appsDir\"\n    stateFile: drift.state.json"
        )
      )
      val downloads = RoutingBinaryDownloadClient(Map(
        "https://dl.k8s.io/release/v1.33.0/bin/linux/amd64/kubectl" ->
          Right("old".getBytes(StandardCharsets.UTF_8)),
        "https://dl.k8s.io/release/v1.34.0/bin/linux/amd64/kubectl" ->
          Right("new".getBytes(StandardCharsets.UTF_8))
      ))
      def serviceResolving(version: String): BinaryInstallerService = testResolvingService(
        httpTextClient = FakeHttpTextClient(version),
        installer = DirectBinaryInstaller(downloads, InstallFileSystem.nio),
        stateStore = ApplyStateStore.nio(tempRoot)
      )
      assert(
        serviceResolving("v1.33.0").apply(applyOptions(config)).status ==
          InstallerRunStatus.Succeeded
      )

      val result = serviceResolving("v1.34.0").apply(applyOptions(config))

      assert(result.lines.exists(_.contains("installed kubectl")))
      assert(Files.readString(appsDir.resolve("kubectl/bin/kubectl")) == "new")

    test("state paths must be cwd-local filenames"):
      val tempRoot = tempDirectory("core-state-path")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "valid.state.json"))
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val absoluteResult = service.apply(
        applyOptions(config).copy(statePath =
          Some(tempRoot.resolve("absolute.state.json").toString)
        )
      )
      val nestedResult = service.apply(
        applyOptions(config).copy(statePath = Some("nested/state.json"))
      )
      val malformedResult = service.apply(
        applyOptions(config).copy(statePath = Some("bad\u0000state.json"))
      )

      assert(absoluteResult.status == InstallerRunStatus.Failed)
      assert(absoluteResult.lines.exists(_.contains("absolute state paths are not allowed")))
      assert(nestedResult.status == InstallerRunStatus.Failed)
      assert(nestedResult.lines.exists(_.contains("current working directory")))
      assert(malformedResult.status == InstallerRunStatus.Failed)
      assert(StatePathResolver.resolve("bad\u0000state.json", tempRoot).left.exists(
        _.isInstanceOf[ApplyStateError.InvalidPath]
      ))
      assert(!Files.exists(tempRoot.resolve("apps")))

    test("state is saved after each terminal tool result"):
      val tempRoot = tempDirectory("core-state-writes")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "writes.state.json"))
      val store    = RecordingApplyStateStore(ApplyStateStore.nio(tempRoot))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        stateStore = store
      )

      val result = service.apply(applyOptions(config))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(store.savedStates.size == 2)
      assert(store.savedStates.map(_.tools.map(tool => tool.name.value -> tool.status)) ==
        Vector(
          Vector("alpha" -> ApplyStateToolStatus.Completed),
          Vector(
            "alpha" -> ApplyStateToolStatus.Completed,
            "beta"  -> ApplyStateToolStatus.Completed
          )
        ))

    test("state write failure keeps its wording and discards the next prepared stage"):
      val tempRoot     = tempDirectory("core-state-write-failure")
      val config       = writeConfig(tempRoot, twoToolYaml(tempRoot, "failed.state.json"))
      val delegate     = ApplyStateStore.nio(tempRoot)
      val failingStore = new ApplyStateStore:
        def cwd: Path = delegate.cwd

        def load(path: Path): Either[ApplyStateError, Option[ApplyState]] = delegate.load(path)

        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          Left(ApplyStateError.WriteFailed(path, "disk full"))
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        stateStore = failingStore
      )

      val result = service.apply(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(line =>
        line.startsWith("state write failed:") && line.contains("disk full")
      ))
      assert(Files.isRegularFile(tempRoot.resolve("apps/alpha/bin/alpha")))
      assert(!Files.exists(tempRoot.resolve("apps/beta")))
      assert(!hasStagedInstall(tempRoot, "beta"))

    test("temporary cleanup failure cannot escape an atomic write failure"):
      val tempRoot      = tempDirectory("core-persisted-json-cleanup")
      val blockedParent = tempRoot.resolve("not-a-directory")
      Files.writeString(blockedParent, "block the state directory")
      val target   = blockedParent.resolve("state.json")
      val occupied = Files.createDirectory(tempRoot.resolve("occupied-temp"))
      Files.writeString(occupied.resolve("child"), "keep cleanup from deleting the directory")

      val result = PersistedJson.writeAtomically(target, "{}", (_, _) => occupied)

      assert(result.left.exists(_.contains(blockedParent.toString)))
      assert(!result.left.exists(_.contains(occupied.toString)))
      assert(Files.isDirectory(occupied))

    test("rendered terminal lines pair each apply line with its status"):
      val tempRoot = tempDirectory("core-rendered-lines")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "rendered.state.json"))
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.apply(applyOptions(config))

      // Each paired text must be one of the lines actually printed, so a renderer can match on it
      // rather than re-derive it, and the statuses must line up with the terminal results.
      assert(result.renderedTerminalLines.nonEmpty)
      assert(result.renderedTerminalLines.forall(rendered => result.lines.contains(rendered.text)))
      assert(result.renderedTerminalLines.size == result.terminalResults.size)
      assert(result.renderedTerminalLines.map(_.status) == result.terminalResults.map:
        case _: TerminalToolResult.Completed => ToolResultStatus.Completed
        case _: TerminalToolResult.Failed    => ToolResultStatus.Failed)

    test("a hand-edited state file with an unsafe tool name fails to decode"):
      // Tool name keys the state row and is used as a path segment. Reading it back through the
      // same validation the manifest goes through means a hand-edited file cannot smuggle one in.
      val tempRoot  = tempDirectory("core-state-toolname")
      val stateFile = tempRoot.resolve("evil.state.json")
      Files.writeString(
        stateFile,
        """
          |{
          |  "schemaVersion": 1,
          |  "profileName": "profile",
          |  "manifestFingerprint": "fingerprint",
          |  "tools": [
          |    {
          |      "name": "../evil",
          |      "status": "completed",
          |      "installDir": null,
          |      "message": null,
          |      "download": null
          |    }
          |  ]
          |}
          |""".stripMargin
      )

      ApplyStateStore.nio(tempRoot).load(stateFile) match
        case Left(ApplyStateError.DecodeFailed(_, message)) =>
          assert(message.contains("invalid tool name"))
        case other => abort(s"expected a decode failure, got $other")

    test("apply state status remains serialized as a stable string"):
      val state = ApplyState.empty("profile", "fingerprint").copy(tools =
        Vector(ApplyStateTool(
          toolName("alpha"),
          ApplyStateToolStatus.Completed,
          Some("/tmp/apps/alpha"),
          None
        ))
      )

      val encoded = write(state, indent = 2)
      val decoded = read[ApplyState](encoded)

      assert(encoded.contains(""""status": "completed""""))
      assert(decoded.tools.head.status == ApplyStateToolStatus.Completed)

    test("apply state status decodes existing string state files"):
      val decoded = read[ApplyState](
        """
          |{
          |  "schemaVersion": 1,
          |  "profileName": "profile",
          |  "manifestFingerprint": "fingerprint",
          |  "tools": [
          |    {
          |      "name": "alpha",
          |      "status": "failed",
          |      "installDir": null,
          |      "message": "network unavailable",
          |      "download": null
          |    }
          |  ]
          |}
          |""".stripMargin
      )

      assert(decoded.tools.head.status == ApplyStateToolStatus.Failed)
      assert(decoded.tools.head.message.contains("network unavailable"))

    test("an unrecognised apply state status is a decode failure, not a read failure"):
      // The state file is a user-editable JSON artifact in the working directory, so a hand-typed
      // or hand-merged status is a realistic input. Reporting it as "could not read" sends the
      // user looking at file permissions instead of at the line they edited.
      assert(ApplyStateToolStatus.fromString("pending").isEmpty)
      assert(ApplyStateToolStatus.fromString("completed").contains(ApplyStateToolStatus.Completed))

      val tempRoot  = tempDirectory("core-state-status")
      val stateFile = tempRoot.resolve("corrupt.state.json")
      Files.writeString(
        stateFile,
        """
          |{
          |  "schemaVersion": 1,
          |  "profileName": "profile",
          |  "manifestFingerprint": "fingerprint",
          |  "tools": [
          |    {
          |      "name": "alpha",
          |      "status": "pending",
          |      "installDir": null,
          |      "message": null,
          |      "download": null
          |    }
          |  ]
          |}
          |""".stripMargin
      )

      ApplyStateStore.nio(tempRoot).load(stateFile) match
        case Left(ApplyStateError.DecodeFailed(_, message)) =>
          assert(message.contains("unknown apply state tool status"))
        case other => abort(s"expected a decode failure, got $other")

    test("plan emits resolving plan-ready and summary events in order"):
      val tempRoot = tempDirectory("core-events-plan")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "plan.state.json"))
      val observer = RecordingInstallerEventObserver()
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.planWithEvents(applyOptions(config), observer)
      val planReady: PartialFunction[InstallerEvent, Boolean] = {
        case InstallerEvent.PlanReady(names, Some(_), _)
            if names.map(_.value) == Vector("alpha", "beta") => true
      }

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(eventIndex(observer.events, { case InstallerEvent.ResolvingStarted(_, _) => true }) <
        eventIndex(observer.events, planReady))
      assert(eventIndex(observer.events, planReady) <
        eventIndex(
          observer.events,
          {
            case InstallerEvent.Summary(
                  InstallerRunStatus.Succeeded,
                  0,
                  0,
                  0,
                  Some(_),
                  _,
                  Vector()
                ) => true
          }
        ))

    test("successful apply emits tool start progress result and summary in order"):
      val tempRoot = tempDirectory("core-events-success")
      val config   = writeConfig(tempRoot, directBinaryYaml(tempRoot.resolve("alpha")))
      val observer = RecordingInstallerEventObserver()
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(
          ProgressingBinaryDownloadClient("alpha-binary".getBytes(StandardCharsets.UTF_8)),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val result = service.applyWithEvents(applyOptions(config), observer)
      val alphaCompleted: PartialFunction[InstallerEvent, Boolean] = {
        case InstallerEvent.ToolResult(
              named("alpha"),
              ToolResultStatus.Completed,
              Some(_),
              None,
              _
            ) => true
      }

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(eventIndex(
        observer.events,
        {
          case InstallerEvent.ToolStarted(named("alpha"), InstallerPhase.Downloading, _) => true
        }
      ) < eventIndex(
        observer.events,
        {
          case InstallerEvent.DownloadProgress(
                named("alpha"),
                "https://example.invalid/alpha",
                _,
                Some(_),
                DownloadProgressStatus.Advanced,
                _,
                Some("1.0.0")
              ) => true
        }
      ))
      assert(eventIndex(
        observer.events,
        {
          case InstallerEvent.DownloadProgress(
                _,
                _,
                _,
                _,
                DownloadProgressStatus.Finished,
                _,
                Some("1.0.0")
              ) => true
        }
      ) < eventIndex(observer.events, alphaCompleted))
      assert(eventIndex(observer.events, alphaCompleted) < eventIndex(
        observer.events,
        {
          case InstallerEvent.Summary(InstallerRunStatus.Succeeded, 1, 0, 0, None, _, _) => true
        }
      ))

    test("failed apply emits failed result with root-cause summary"):
      val tempRoot = tempDirectory("core-events-failed")
      val config   = writeConfig(tempRoot, directBinaryYaml(tempRoot.resolve("alpha")))
      val observer = RecordingInstallerEventObserver()
      val service  = statefulService(tempRoot, FakeBinaryDownloadClient.failure("network down"))

      val result = service.applyWithEvents(applyOptions(config), observer)

      assert(result.status == InstallerRunStatus.Failed)
      assert(observer.events.exists:
        case InstallerEvent.ToolResult(
              named("alpha"),
              ToolResultStatus.Failed,
              None,
              Some(summary),
              _
            ) => summary.contains("download:") && summary.contains("network down")
        case _ => false)
      assert(observer.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 1, 0, None, _, _) => true
        case _                                                                      => false)

    test("completed state entries emit skipped events with state file path"):
      val tempRoot     = tempDirectory("core-events-skipped")
      val config       = writeConfig(tempRoot, twoToolYaml(tempRoot, "resume.state.json"))
      val firstService = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Right("alpha".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta"  -> Left("network unavailable")
        ))
      )
      val _             = firstService.apply(applyOptions(config))
      val observer      = RecordingInstallerEventObserver()
      val secondService = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = secondService.applyWithEvents(
        applyOptions(config).copy(selection = ToolSelection(Vector.empty, Vector("beta"))),
        observer
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      val skipIndex = eventIndex(
        observer.events,
        {
          case InstallerEvent.ToolSkipped(
                named("alpha"),
                "already completed in state",
                Some(path),
                _
              ) => path.endsWith("resume.state.json")
        }
      )
      val summaryIndex = eventIndex(
        observer.events,
        {
          case InstallerEvent.Summary(InstallerRunStatus.Succeeded, 0, 0, 1, Some(_), _, _) => true
        }
      )
      assert(skipIndex < summaryIndex)

    test("apply with a state file emits a state-loading event without a phantom tool"):
      val tempRoot = tempDirectory("core-events-state-loading")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "loading.state.json"))
      val observer = RecordingInstallerEventObserver()
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.applyWithEvents(applyOptions(config), observer)

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(observer.events.exists:
        case InstallerEvent.StateLoading(path, _) => path == "loading.state.json"
        case _                                    => false)
      assert(!observer.events.exists:
        case InstallerEvent.ToolPhaseChanged(name, _, _) => name.value == "state"
        case _                                           => false)

    test("a throwing event observer does not fail the install it observes"):
      val tempRoot = tempDirectory("core-events-throwing-observer")
      val config   = writeConfig(tempRoot, directBinaryYaml(tempRoot.resolve("alpha")))
      val service  = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val result = service.applyWithEvents(
        applyOptions(config),
        _ => throw RuntimeException("renderer exploded")
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(Files.isRegularFile(tempRoot.resolve("alpha/bin/alpha")))

    test("continue-on-error emits failed then completed results before failed summary"):
      val tempRoot = tempDirectory("core-events-continue")
      val config   = writeConfig(
        tempRoot,
        twoToolYaml(tempRoot, "continue.state.json", continueOnError = true)
      )
      val observer = RecordingInstallerEventObserver()
      val service  = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Left("network unavailable"),
          "https://example.invalid/beta"  -> Right("beta".getBytes(StandardCharsets.UTF_8))
        ))
      )

      val result = service.applyWithEvents(applyOptions(config), observer)
      val betaCompleted: PartialFunction[InstallerEvent, Boolean] = {
        case InstallerEvent.ToolResult(
              named("beta"),
              ToolResultStatus.Completed,
              Some(_),
              None,
              _
            ) => true
      }

      assert(result.status == InstallerRunStatus.Failed)
      assert(eventIndex(
        observer.events,
        {
          case InstallerEvent.ToolResult(
                named("alpha"),
                ToolResultStatus.Failed,
                None,
                Some(_),
                _
              ) => true
        }
      ) < eventIndex(observer.events, betaCompleted))
      assert(eventIndex(observer.events, betaCompleted) < eventIndex(
        observer.events,
        {
          case InstallerEvent.Summary(InstallerRunStatus.Failed, 1, 1, 0, Some(_), _, _) => true
        }
      ))

    test("StatePathResolver rejects backslashes, drive prefixes, and ANSI control characters"):
      val tempRoot = tempDirectory("core-state-syntax")
      Vector("foo\\bar.json", "C:state.json", "foo\u001b[31m.json", "..").foreach: bad =>
        assert(StatePathResolver.resolve(bad, tempRoot).isLeft)

    test("PersistedJson rejects symlinked state files, directories, and oversized files"):
      val tempRoot    = tempDirectory("core-persisted-json-guards")
      val outsideFile = Files.writeString(tempRoot.resolve("outside.json"), "{}")
      val stateLink   = tempRoot.resolve("linked.state.json")
      Files.createSymbolicLink(stateLink, outsideFile)
      assert(
        ApplyStateStore.nio(tempRoot).load(stateLink)
          .left.exists(_.isInstanceOf[ApplyStateError.ReadFailed])
      )

      val dirPath = Files.createDirectory(tempRoot.resolve("dir.state.json"))
      assert(
        ApplyStateStore.nio(tempRoot).load(dirPath)
          .left.exists(_.isInstanceOf[ApplyStateError.ReadFailed])
      )

      val hugeFile = tempRoot.resolve("huge.state.json")
      Files.write(hugeFile, Array.fill[Byte](16 * 1024 * 1024 + 1)(' '.toByte))
      assert(
        ApplyStateStore.nio(tempRoot).load(hugeFile)
          .left.exists:
            case ApplyStateError.ReadFailed(_, msg) => msg.contains("larger than")
            case _                                  => false
      )

    test("reset-state persists fresh state even when all tools are already installed on disk"):
      val tempRoot  = tempDirectory("core-reset-state-persist")
      val stateFile = "reset-skip.state.json"
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      val service   = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      // Initial install populates disk + metadata + state.
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)

      // Corrupt/replace state file with an incompatible fingerprint.
      val store     = ApplyStateStore.nio(tempRoot)
      val statePath = tempRoot.resolve(stateFile)
      assert(store.save(statePath, ApplyState.empty("other-profile", "stale-fp")).isRight)

      // Applying with --reset-state skips both already-installed tools AND persists the reset state.
      val resetResult = service.apply(applyOptions(config).copy(resetState = ResetState.Enabled))
      assert(resetResult.status == InstallerRunStatus.Succeeded)
      assert(resetResult.skippedTools == 2)
      val persisted = loadState(tempRoot, stateFile)
      assert(persisted.profileName == "resume-profile")
      assert(persisted.tools.map(t => t.name.value -> t.status).toMap == Map(
        "alpha" -> ApplyStateToolStatus.Completed,
        "beta"  -> ApplyStateToolStatus.Completed
      ))

      // Subsequent apply without --reset-state now succeeds cleanly!
      val nextResult = service.apply(applyOptions(config))
      assert(nextResult.status == InstallerRunStatus.Succeeded)

    test("lifecycle events redact secrets and scrub control characters in paths"):
      val tempRoot = tempDirectory("core-event-scrub")
      val secret   = "event-secret-token-999"
      val config   = writeConfig(
        tempRoot,
        s"""
           |apiVersion: binstaller.io/v1alpha1
           |kind: BinaryDistributionProfile
           |metadata:
           |  name: scrub-events
           |spec:
           |  policy:
           |    appsDir: "$tempRoot/$secret/apps"
           |  vars: {}
           |  versions:
           |    alpha: "1.0.0"
           |  plan:
           |    - name: alpha
           |      kind: binary-tool
           |      spec:
           |        versionRef: alpha
           |        installDir: "$tempRoot/$secret/apps/alpha"
           |        download:
           |          url: https://example.invalid/alpha
           |          filename: alpha
           |        executables:
           |          - path: bin/alpha
           |""".stripMargin
      )
      val options = ResolutionOptions(
        Map("API_TOKEN" -> secret),
        HostPlatform("linux", "x86_64")
      )
      val service = testResolvingService(
        FakeHttpTextClient(""),
        DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        ApplyStateStore.nio(tempRoot),
        RoutingBinaryMetadataClient(Map.empty),
        LockFileStore.nio,
        resolutionOptions = options
      )
      val observer = RecordingInstallerEventObserver()
      val result   = service.applyWithEvents(
        applyOptions(config).copy(statePath = Some(s"state-$secret.json")),
        observer
      )
      assert(result.status == InstallerRunStatus.Succeeded)
      assert(!observer.events.map(_.toString).mkString("\n").contains(secret))

    test("locked apply rejects invalid state path before lock validation or metadata downloads"):
      val tempRoot      = tempDirectory("core-locked-bad-state")
      val config        = writeConfig(tempRoot, twoToolYaml(tempRoot, "unused.state.json"))
      var lockLoads     = 0
      var metadataCalls = 0
      val lockStore     = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] =
          lockLoads += 1
          Left(LockFileError.Missing(path))
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] = Right(())
      val metadataClient = new BinaryMetadataClient:
        def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] =
          metadataCalls += 1
          Left(BinaryMetadataError(url, "should not be called"))
      val service = testResolvingService(
        FakeHttpTextClient(""),
        DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        ApplyStateStore.nio(tempRoot),
        metadataClient,
        lockStore
      )
      val observer = RecordingInstallerEventObserver()
      val result   = service.applyWithEvents(
        applyOptions(config).copy(
          statePath = Some("../escape.state.json"),
          lockedApply = LockedApplyMode.Enabled
        ),
        observer
      )
      assert(result.status == InstallerRunStatus.Failed)
      assert(lockLoads == 0)
      assert(metadataCalls == 0)
      assert(!observer.events.exists(_.isInstanceOf[InstallerEvent.PlanReady]))
      assert(!observer.events.exists(_.isInstanceOf[InstallerEvent.StateLoading]))

    test("stateful apply fails preflight atomically without emitting ToolSkipped events"):
      val tempRoot  = tempDirectory("core-stateful-preflight")
      val stateFile = "preflight.state.json"
      val alphaDir  = tempRoot.resolve("apps/alpha")
      val betaDir   = tempRoot.resolve("apps/beta")
      val alphaBin  = alphaDir.resolve("bin/alpha")
      Files.createDirectories(alphaBin.getParent)
      Files.writeString(alphaBin, "alpha")
      val alphaTool = directTool(alphaDir)
      val betaTool  = directTool(betaDir).copy(
        name = binstaller.config.ToolName.trusted("beta"),
        symlinks = Vector(ResolvedSymlink(
          tempRoot.resolve("sudo-link/beta").toString,
          "bin/alpha",
          binstaller.config.SymlinkPrivilege.Sudo
        ))
      )
      val plan = ResolvedPlan(
        policy = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
          .copy(stateFile = Some(stateFile)),
        tools = Vector(alphaTool, betaTool)
      )
      val loadedProfile =
        binstaller.config.ConfigModule.loadString(twoToolYaml(tempRoot, stateFile)) match
          case Right(value) => value
          case Left(error)  => abort(s"unexpected config load error: $error")
      val prepared = PreparedPlan(
        profile = loadedProfile,
        profileName = "resume-profile",
        manifestFingerprint = "fp-preflight",
        plan = plan
      )
      val store = ApplyStateStore.nio(tempRoot)
      assert(store.save(
        tempRoot.resolve(stateFile),
        ApplyState(
          ApplyState.schemaVersion,
          "resume-profile",
          "fp-preflight",
          Vector(ApplyStateTool(
            alphaTool.name,
            ApplyStateToolStatus.Completed,
            Some(alphaDir.toString),
            None,
            Some(UrlProvenance.direct(alphaTool.download.url))
          ))
        )
      ).isRight)
      val observer = RecordingInstallerEventObserver()
      val result   = StatefulApplyRunner.run(
        InstallerOptions(
          configPath = "unused.yaml",
          statePath = Some(stateFile),
          resetState = ResetState.Disabled,
          verboseOutput = VerboseOutput.Disabled
        ),
        prepared,
        DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        store,
        InstallerEventContext.start(observer)
      )
      assert(result.status == InstallerRunStatus.Failed)
      assert(result.skippedTools == 0)
      assert(result.lines.exists(_.contains("sudo symlink")))
      assert(!observer.events.exists(_.isInstanceOf[InstallerEvent.ToolSkipped]))

    test("continueOnError flushes post-download verified skip state after an earlier tool failed"):
      val tempRoot  = tempDirectory("core-stateful-continue-flush")
      val stateFile = "continue-flush.state.json"
      val betaBytes = "beta-v1-bytes".getBytes(StandardCharsets.UTF_8)
      val betaDir   = tempRoot.resolve("apps/beta")
      val betaBin   = betaDir.resolve("bin/beta")
      Files.createDirectories(betaBin.getParent)
      Files.write(betaBin, betaBytes)
      val _ = Files.setPosixFilePermissions(betaBin, PosixFilePermissions.fromString("rwxr-xr-x"))
      val betaSha = binstaller.config.Sha256Digest.trusted(sha256(betaBytes))

      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: continue-flush
                    |spec:
                    |  policy:
                    |    appsDir: "$tempRoot/apps"
                    |    continueOnError: true
                    |    allowDynamicLatestUrls: true
                    |    allowMissingChecksums: true
                    |    stateFile: "$stateFile"
                    |  vars: {}
                    |  versions:
                    |    alpha: "1.0.0"
                    |    beta:
                    |      dynamic:
                    |        type: latest-url
                    |  plan:
                    |    - name: alpha
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: alpha
                    |        installDir: "$tempRoot/apps/alpha"
                    |        download:
                    |          url: https://example.invalid/alpha
                    |          filename: alpha
                    |        executables:
                    |          - path: bin/alpha
                    |    - name: beta
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: beta
                    |        installDir: "$tempRoot/apps/beta"
                    |        download:
                    |          url: https://example.invalid/beta-latest
                    |          filename: beta
                    |        executables:
                    |          - path: bin/beta
                    |""".stripMargin
      val betaTool = resolve(yaml).tools.find(_.name.value == "beta")
        .getOrElse(abort("expected beta in the plan"))
      val _         = seedInstalledMetadata(betaDir, betaTool, betaSha)
      val config    = writeConfig(tempRoot, yaml)
      val store     = ApplyStateStore.nio(tempRoot)
      val downloads = RoutingBinaryDownloadClient(Map(
        "https://example.invalid/alpha"       -> Left("network failure"),
        "https://example.invalid/beta-latest" -> Right(betaBytes)
      ))
      val service = testResolvingService(
        FakeHttpTextClient(""),
        DirectBinaryInstaller(downloads, InstallFileSystem.nio),
        store,
        RoutingBinaryMetadataClient(Map.empty),
        LockFileStore.nio
      )
      val result = service.apply(applyOptions(config))
      assert(result.status == InstallerRunStatus.Failed)
      assert(result.skippedTools == 1)

      val saved = store.load(tempRoot.resolve(stateFile)) match
        case Right(Some(state)) => state
        case other              => abort(s"expected saved state, got $other")
      val byName = saved.tools.map(t => t.name.value -> t).toMap
      assert(byName("alpha").status == ApplyStateToolStatus.Failed)
      assert(byName("beta").status == ApplyStateToolStatus.Completed)
      assert(byName("beta").download.exists(_.initialUrl == "https://example.invalid/beta-latest"))

    test("recordVerifiedSkip refreshes stale download URL provenance in persisted state"):
      val tempRoot  = tempDirectory("core-stateful-refresh-url")
      val stateFile = "refresh-url.state.json"
      val v2Bytes   = "alpha-v2".getBytes(StandardCharsets.UTF_8)
      val v2Sha     = binstaller.config.Sha256Digest.trusted(sha256(v2Bytes))
      val alphaDir  = tempRoot.resolve("apps/alpha")
      val alphaBin  = alphaDir.resolve("bin/alpha")
      Files.createDirectories(alphaBin.getParent)
      Files.write(alphaBin, v2Bytes)
      val _ = Files.setPosixFilePermissions(alphaBin, PosixFilePermissions.fromString("rwxr-xr-x"))

      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: refresh-url
                    |spec:
                    |  policy:
                    |    appsDir: "$tempRoot/apps"
                    |    stateFile: "$stateFile"
                    |  vars: {}
                    |  versions:
                    |    alpha:
                    |      resolver:
                    |        type: http-text
                    |        url: https://example.invalid/alpha.version
                    |  plan:
                    |    - name: alpha
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: alpha
                    |        installDir: "$tempRoot/apps/alpha"
                    |        download:
                    |          url: https://example.invalid/alpha-$${version}
                    |          filename: alpha
                    |        executables:
                    |          - path: bin/alpha
                    |""".stripMargin
      val versionClient = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          Right(HttpTextResponse("2.0.0", UrlProvenance.direct(url)))
      val _      = seedInstalledMetadata(alphaDir, onlyTool(resolve(yaml, versionClient)), v2Sha)
      val config = writeConfig(tempRoot, yaml)
      val store  = ApplyStateStore.nio(tempRoot)
      val fp = ManifestFingerprint.profile(binstaller.config.ConfigModule.load(config).toOption.get)
      // Seed state with stale v1 download URL while disk already has verified v2 installed.
      assert(store.save(
        tempRoot.resolve(stateFile),
        ApplyState(
          ApplyState.schemaVersion,
          "refresh-url",
          fp,
          Vector(ApplyStateTool(
            binstaller.config.ToolName.trusted("alpha"),
            ApplyStateToolStatus.Completed,
            Some(alphaDir.toString),
            None,
            Some(UrlProvenance.direct("https://example.invalid/alpha-1.0.0"))
          ))
        )
      ).isRight)

      val service = testResolvingService(
        versionClient,
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("should skip pre-download"),
          InstallFileSystem.nio
        ),
        store,
        RoutingBinaryMetadataClient(Map.empty),
        LockFileStore.nio
      )
      val first = service.apply(applyOptions(config))
      assert(first.status == InstallerRunStatus.Succeeded)
      assert(first.skippedTools == 1)

      val updated = store.load(tempRoot.resolve(stateFile)).toOption.flatten.get
      assert(
        updated.tools.find(_.name.value == "alpha").flatMap(_.download).map(_.initialUrl) ==
          Some("https://example.invalid/alpha-2.0.0")
      )

    test(
      "InstallerEventObserver.none short-circuits serialized event context and download progress adapter"
    ):
      val noneCtx = InstallerEventContext.start(InstallerEventObserver.none)
      val tool    = directTool(Path.of("/tmp/alpha"))
      assert(
        ApplyEventAdapter.downloadProgressObserver(
          tool,
          noneCtx,
          SensitiveValueRedactions.empty
        ) eq BinaryDownloadProgressObserver.none
      )
      ox.supervised:
        given ox.channels.BufferCapacity = ox.channels.BufferCapacity(2)
        assert(noneCtx.serialized eq noneCtx)

    test("reset-state recovers cleanly from a truncated or corrupt JSON state file"):
      val tempRoot  = tempDirectory("core-reset-corrupt-json")
      val stateFile = "corrupt.state.json"
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      Files.writeString(tempRoot.resolve(stateFile), """{"schemaVersion": 1, "tools": [""")
      val service = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val failedWithoutReset = service.apply(applyOptions(config))
      assert(failedWithoutReset.status == InstallerRunStatus.Failed)
      assert(failedWithoutReset.lines.exists(_.contains("state decode failed")))

      val resetResult = service.apply(applyOptions(config).copy(resetState = ResetState.Enabled))
      assert(resetResult.status == InstallerRunStatus.Succeeded)
      val recovered = loadState(tempRoot, stateFile)
      assert(recovered.profileName == "resume-profile")
      assert(recovered.tools.map(t => t.name.value -> t.status) == Vector(
        "alpha" -> ApplyStateToolStatus.Completed,
        "beta"  -> ApplyStateToolStatus.Completed
      ))

    test(
      "final state flush failure after reset-state or on-disk skips fails with redacted state write error"
    ):
      val tempRoot  = tempDirectory("core-flush-error")
      val stateFile = "flush.state.json"
      val secret    = "flush-secret-token-42"
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))

      // Populate verified on-disk installs + metadata first.
      val seedService = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      assert(seedService.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)

      val delegate     = ApplyStateStore.nio(tempRoot)
      val failingStore = new ApplyStateStore:
        def cwd: Path                                                          = delegate.cwd
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = delegate.load(path)
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          Left(ApplyStateError.WriteFailed(path, s"disk full for $secret"))

      val options = ResolutionOptions(
        Map("API_TOKEN" -> secret),
        HostPlatform("linux", "amd64")
      )
      val failingService = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("already installed tools must skip"),
          InstallFileSystem.nio
        ),
        stateStore = failingStore,
        resolutionOptions = options
      )

      // 1) --reset-state skips all tools on disk, then hits flushIfDirty() and fails redacted.
      val resetFlushResult = failingService.apply(
        applyOptions(config).copy(resetState = ResetState.Enabled)
      )
      assert(resetFlushResult.status == InstallerRunStatus.Failed)
      assert(resetFlushResult.skippedTools == 2)
      assert(resetFlushResult.lines.exists(line =>
        line.startsWith("state write failed:") &&
          line.contains("<redacted>") &&
          !line.contains(secret)
      ))

      // 2) Missing state file + on-disk skips also marks stateDirty and surfaces redacted flushError.
      Files.deleteIfExists(tempRoot.resolve(stateFile))
      val skipFlushResult = failingService.apply(applyOptions(config))
      assert(skipFlushResult.status == InstallerRunStatus.Failed)
      assert(skipFlushResult.skippedTools == 2)
      assert(skipFlushResult.lines.exists(line =>
        line.startsWith("state write failed:") &&
          line.contains("<redacted>") &&
          !line.contains(secret)
      ))

    test(
      "PersistedJson.writeAtomically rejects root path and preserves pre-existing temp file on CREATE_NEW failure"
    ):
      val tempRoot = tempDirectory("core-persisted-json-guards")
      val rootRes  = PersistedJson.writeAtomically(Path.of("/"), "{}")
      assert(rootRes == Left("path must name a file"))
      val nullRes = PersistedJson.writeAtomically(null, "{}")
      assert(nullRes == Left("path must name a file"))

      val target   = tempRoot.resolve("state.json")
      val existing = tempRoot.resolve("pre-existing.tmp")
      Files.writeString(existing, "do-not-delete")
      val writeRes = PersistedJson.writeAtomically(target, "{}", (_, _) => existing)
      assert(writeRes.isLeft)
      assert(Files.exists(existing))
      assert(Files.readString(existing) == "do-not-delete")

    test(
      "StatePathResolver rejects trailing slashes and null while keeping absolute path diagnostic"
    ):
      val tempRoot = tempDirectory("core-state-path-trailing")
      assert(StatePathResolver.resolve("state.json/", tempRoot).left.exists(
        _.message == "state path must be a filename in the current working directory"
      ))
      assert(StatePathResolver.resolve("state.json///", tempRoot).isLeft)
      assert(StatePathResolver.resolve(null, tempRoot).isLeft)
      assert(StatePathResolver.resolve("/tmp/state.json", tempRoot).left.exists(
        _.message == "absolute state paths are not allowed"
      ))

    test(
      "StatefulLifecycleHooks.onTerminal serializes SavingState events with concurrent prepareOne forks"
    ):
      val tempRoot              = tempDirectory("core-stateful-event-serial")
      val stateFile             = "serial.state.json"
      val config                = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      val inHandler             = new java.util.concurrent.atomic.AtomicInteger(0)
      val overlap               = new java.util.concurrent.atomic.AtomicBoolean(false)
      val sawSaving             = new java.util.concurrent.atomic.AtomicBoolean(false)
      val sawBetaProgress       = new java.util.concurrent.atomic.AtomicBoolean(false)
      val betaSawSavingSignal   = new java.util.concurrent.atomic.AtomicBoolean(false)
      val betaJoinedWhileSaving = new java.util.concurrent.atomic.AtomicBoolean(false)
      val alphaSavingEntered    = new java.util.concurrent.CountDownLatch(1)
      val betaEmitStarted       = new java.util.concurrent.CountDownLatch(1)
      val observer              = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit =
          if inHandler.incrementAndGet() > 1 then overlap.set(true)
          try
            event match
              case InstallerEvent.ToolPhaseChanged(name, InstallerPhase.SavingState, _)
                  if name.value == "alpha" =>
                sawSaving.set(true)
                alphaSavingEntered.countDown()
                betaJoinedWhileSaving.set(
                  betaEmitStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)
                )
                // Hold the observer while beta concurrently emits DownloadProgress from prepareOne.
                Thread.sleep(50L)
              case InstallerEvent.DownloadProgress(name, _, _, _, _, _, _)
                  if name.value == "beta" => sawBetaProgress.set(true)
              case _ => ()
          finally
            val _ = inHandler.decrementAndGet()

      val coordinatedClient = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          if url.contains("beta") then
            betaSawSavingSignal.set(
              alphaSavingEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )
            betaEmitStarted.countDown()
            val payload = "beta-binary".getBytes(StandardCharsets.UTF_8)
            val total   = Some(payload.length.toLong)
            progressObserver.onProgress(BinaryDownloadProgress.Started(url, total))
            progressObserver.onProgress(
              BinaryDownloadProgress.Advanced(url, payload.length.toLong / 2L, total)
            )
            progressObserver.onProgress(
              BinaryDownloadProgress.Finished(url, payload.length.toLong, total)
            )
            Right(BinaryDownloadResult(payload, UrlProvenance.direct(url)))
          else
            Right(BinaryDownloadResult(
              "alpha-binary".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))

      val service = statefulService(tempRoot, coordinatedClient)
      val result  =
        try service.applyWithEvents(
            applyOptions(config).copy(applyParallelism = parallelism(2)),
            observer
          )
        finally alphaSavingEntered.countDown()
      assert(result.status == InstallerRunStatus.Succeeded)
      assert(sawSaving.get())
      assert(betaSawSavingSignal.get())
      assert(betaJoinedWhileSaving.get())
      assert(sawBetaProgress.get())
      assert(!overlap.get())

    test("stateful apply strips signed CDN redirect query tokens before persisting apply state"):
      val tempRoot  = tempDirectory("core-stateful-strip-redirect-query")
      val stateFile = "signed-redirect.state.json"
      val config    = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      val signedUrl =
        "https://objects.example.invalid/bin?X-Amz-Signature=secret-sig-123&sig=azure-sas-456"
      val client = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          val bytes = s"bytes-$url".getBytes(StandardCharsets.UTF_8)
          val file  = Files.createTempFile(tempRoot, "artifact-", ".bin")
          Files.write(file, bytes)
          val provenance = UrlProvenance(
            initialUrl = url,
            finalUrl = signedUrl,
            redirects = Vector(UrlRedirectHop(url, signedUrl, 302))
          )
          Right(BinaryDownloadArtifact(
            file,
            provenance,
            binstaller.config.Sha256Digest.trusted(sha256(bytes)),
            bytes.length.toLong
          ))

      val service = statefulService(tempRoot, client)
      val result  = service.apply(applyOptions(config))
      assert(result.status == InstallerRunStatus.Succeeded)

      val rawState = Files.readString(tempRoot.resolve(stateFile))
      assert(!rawState.contains("X-Amz-Signature"))
      assert(!rawState.contains("secret-sig-123"))
      assert(!rawState.contains("azure-sas-456"))
      assert(rawState.contains("https://objects.example.invalid/bin"))

    test(
      "stateful apply records interleaved on-disk skips and state-resume skips in manifest order"
    ):
      val tempRoot  = tempDirectory("core-stateful-interleaved-skips")
      val stateFile = "interleaved.state.json"
      val alphaDir  = tempRoot.resolve("apps/alpha")
      val betaDir   = tempRoot.resolve("apps/beta")
      val alphaBin  = alphaDir.resolve("bin/alpha")
      val betaBin   = betaDir.resolve("bin/beta")
      Files.createDirectories(alphaBin.getParent)
      Files.createDirectories(betaBin.getParent)
      Files.writeString(alphaBin, "alpha-payload")
      Files.writeString(betaBin, "beta-payload")
      val execPerms = PosixFilePermissions.fromString("rwxr-xr-x")
      val _         = Files.setPosixFilePermissions(alphaBin, execPerms)
      val _         = Files.setPosixFilePermissions(betaBin, execPerms)
      val alphaSha  = digest(sha256("alpha-payload".getBytes(StandardCharsets.UTF_8)))

      val alphaTool = directTool(alphaDir).copy(
        name = binstaller.config.ToolName.trusted("alpha"),
        download = ResolvedDownload(
          url = "https://example.invalid/alpha",
          filename = "alpha",
          checksum = Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            alphaSha,
            ResolvedChecksumSource.Configured
          )),
          archive = None
        )
      )
      val _        = seedInstalledMetadata(alphaDir, alphaTool, alphaSha)
      val betaTool = directTool(betaDir).copy(
        name = binstaller.config.ToolName.trusted("beta"),
        download = ResolvedDownload("https://example.invalid/beta", "beta", None, None),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val plan = ResolvedPlan(
        policy = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
          .copy(stateFile = Some(stateFile)),
        tools = Vector(alphaTool, betaTool)
      )
      val profile =
        binstaller.config.ConfigModule.loadString(twoToolYaml(tempRoot, stateFile)) match
          case Right(value) => value
          case Left(error)  => abort(s"unexpected config error: $error")
      val prepared = PreparedPlan(profile, "interleaved", "fp-interleaved", plan)
      val store    = ApplyStateStore.nio(tempRoot)
      // Only beta is recorded in state; alpha is up-to-date on disk. Manifest order is [alpha, beta].
      assert(store.save(
        tempRoot.resolve(stateFile),
        ApplyState(
          ApplyState.schemaVersion,
          "interleaved",
          "fp-interleaved",
          Vector(ApplyStateTool(
            betaTool.name,
            ApplyStateToolStatus.Completed,
            Some(betaDir.toString),
            None,
            Some(UrlProvenance.direct(betaTool.download.url))
          ))
        )
      ).isRight)

      val observer  = RecordingInstallerEventObserver()
      val installer =
        DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio)
      val result = StatefulApplyRunner.run(
        InstallerOptions(
          configPath = "unused.yaml",
          statePath = Some(stateFile),
          resetState = ResetState.Disabled,
          verboseOutput = VerboseOutput.Disabled
        ),
        prepared,
        installer,
        store,
        InstallerEventContext.start(observer)
      )
      val skippedEventNames = observer.events.collect:
        case InstallerEvent.ToolSkipped(name, _, _, _) => name.value
      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.skippedTools == 2)
      assert(skippedEventNames == Vector("alpha", "beta"))
      assert(result.lines.map(_.takeWhile(_ != ':')) == Vector("skipped alpha", "skipped beta"))

    test(
      "DirectBinaryInstaller delivers redacted/scrubbed onDownloadFailed via serialized events for Left errors, throwing clients, and throwing observers"
    ):
      val tempRoot   = tempDirectory("core-events-download-failed")
      val secret     = "top-secret-token-42"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val alphaUrl   = s"https://example.invalid/$secret/alpha\u001b[31m"
      val betaUrl    = "https://example.invalid/beta"
      val alpha      = directTool(tempRoot.resolve("alpha")).copy(
        name = toolName("alpha"),
        download = ResolvedDownload(alphaUrl, "alpha", None, None)
      )
      val beta = directTool(tempRoot.resolve("beta")).copy(
        name = toolName("beta"),
        download = ResolvedDownload(betaUrl, "beta", None, None),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val policy = ResolvedPolicy.restricted(tempRoot.toString).copy(
        continueOnError = binstaller.config.PolicyOverride.Enabled
      )

      // 1) Parallel Left(BinaryDownloadError) goes through InstallerEventContext.serialized with
      //    redacted secret and stripped ANSI control sequences, while beta still installs.
      val recordedFailures  = java.util.concurrent.ConcurrentLinkedQueue[(String, String, String)]()
      val recordingObserver = new InstallerEventObserver:
        override def onEvent(event: InstallerEvent): Unit = ()
        override def onDownloadFailed(
            tool: binstaller.config.ToolName,
            url: String,
            reason: String
        ): Unit =
          val _ = recordedFailures.add((tool.value, url, reason))

      val leftClient = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          if url == alphaUrl then
            Left(BinaryDownloadError(url, s"HTTP 500 with $secret\u001b[31m\rspoof"))
          else
            Right(BinaryDownloadResult(
              "beta-ok".getBytes(StandardCharsets.UTF_8),
              UrlProvenance.direct(url)
            ))

      val leftPlan = ResolvedPlan(policy, Vector(alpha, beta), redactions)
      val leftRes = DirectBinaryInstaller(leftClient, InstallFileSystem.nio).installPlanWithContext(
        leftPlan,
        ApplyRunContext(
          policy = policy,
          redactions = redactions,
          eventContext = InstallerEventContext.start(recordingObserver),
          applyParallelism = parallelism(2)
        )
      )
      assert(leftRes.status == InstallerRunStatus.Failed)
      assert(Files.readString(tempRoot.resolve("beta/bin/beta")) == "beta-ok")
      assert(recordedFailures.size() == 1)
      val firstFailure = recordedFailures.poll()
      assert(firstFailure._1 == "alpha")
      assert(!firstFailure._2.contains(secret) && !firstFailure._2.contains("\u001b"))
      assert(firstFailure._2.contains("<redacted>"))
      assert(!firstFailure._3.contains(secret) && !firstFailure._3.contains("\u001b") &&
        !firstFailure._3.contains("\r"))
      assert(firstFailure._3.contains("<redacted>"))

      // 2) Throwing BinaryDownloadClient still emits redacted/scrubbed onDownloadFailed via the
      //    serialized event sink before propagating the exception.
      val throwClient = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          throw new IllegalStateException(s"socket blew up for $secret\u001b[31m\rnext")

      val throwPlan = ResolvedPlan(policy, Vector(alpha), redactions)
      val throwRes  =
        DirectBinaryInstaller(throwClient, InstallFileSystem.nio).installPlanWithContext(
          throwPlan,
          ApplyRunContext(
            policy = policy,
            redactions = redactions,
            eventContext = InstallerEventContext.start(recordingObserver),
            applyParallelism = parallelism(2)
          )
        )
      assert(throwRes.status == InstallerRunStatus.Failed)
      assert(!throwRes.lines.mkString("\n").contains(secret))
      assert(!throwRes.lines.mkString("\n").contains("\u001b"))
      assert(recordedFailures.size() == 1)
      val throwFailure = recordedFailures.poll()
      assert(throwFailure._1 == "alpha")
      assert(!throwFailure._2.contains(secret) && !throwFailure._2.contains("\u001b"))
      assert(throwFailure._2.contains("<redacted>"))
      assert(!throwFailure._3.contains(secret) && !throwFailure._3.contains("\u001b") &&
        !throwFailure._3.contains("\r"))
      assert(throwFailure._3.contains("<redacted>"))

      // 3) A throwing observer.onDownloadFailed must not abort the run or block sibling installs.
      val gammaDir = tempRoot.resolve("gamma")
      val gamma    = directTool(gammaDir).copy(
        name = toolName("gamma"),
        download = ResolvedDownload("https://example.invalid/gamma", "gamma", None, None),
        executables = Vector(ResolvedExecutable("bin/gamma", None))
      )
      val observerCalls    = java.util.concurrent.atomic.AtomicInteger(0)
      val throwingObserver = new InstallerEventObserver:
        override def onEvent(event: InstallerEvent): Unit = ()
        override def onDownloadFailed(
            tool: binstaller.config.ToolName,
            url: String,
            reason: String
        ): Unit =
          val _ = observerCalls.incrementAndGet()
          throw new RuntimeException("observer onDownloadFailed crashed")

      val siblingPlan = ResolvedPlan(policy, Vector(alpha, gamma), redactions)
      val siblingRes  = DirectBinaryInstaller(leftClient, InstallFileSystem.nio)
        .installPlanWithContext(
          siblingPlan,
          ApplyRunContext(
            policy = policy,
            redactions = redactions,
            eventContext = InstallerEventContext.start(throwingObserver),
            applyParallelism = parallelism(2)
          )
        )
      assert(siblingRes.status == InstallerRunStatus.Failed)
      assert(observerCalls.get() == 1)
      assert(Files.readString(gammaDir.resolve("bin/gamma")) == "beta-ok")

    test(
      "ApplyEventAdapter.downloadProgressObserver is race-free under concurrent URL updates and observerFailed scrubs stderr"
    ):
      val secretA    = "secret-alpha-1111"
      val secretB    = "secret-beta-2222"
      val redactions = SensitiveValueRedactions(Vector(secretA, secretB))
      val urlA       = s"https://example.invalid/a?tok=$secretA"
      val urlB       = s"https://example.invalid/b?tok=$secretB"
      val safeA      = "https://example.invalid/a?tok=<redacted>"
      val safeB      = "https://example.invalid/b?tok=<redacted>"
      val observed   = java.util.concurrent.ConcurrentLinkedQueue[(Long, String)]()
      val ctx        = InstallerEventContext.start:
        case p: InstallerEvent.DownloadProgress => val _ = observed.add((p.downloadedBytes, p.url))
        case _                                  => ()
      val observer = ApplyEventAdapter.downloadProgressObserver(
        directTool(Path.of("/tmp/alpha")),
        ctx,
        redactions
      )

      runWorkers((0 until 4).map: idx =>
        () =>
          var i = 0
          while i < 200 do
            val encodedBytes = (i + idx).toLong
            val url          = if encodedBytes % 2L == 0L then urlA else urlB
            observer.onProgress(BinaryDownloadProgress.Advanced(url, encodedBytes, Some(204L)))
            i += 1)
      val events = observed.asScala.toVector
      assert(events.size == 800)
      assert(events.count((bytes, _) => bytes % 2L == 0L) == 400)
      assert(events.count((bytes, _) => bytes % 2L != 0L) == 400)
      assert(events.forall: (bytes, url) =>
        if bytes % 2L == 0L then url == safeA else url == safeB)

      // observerFailed scrubs ANSI escapes, bidi overrides, and newlines before printing to stderr.
      val capturedErr = java.io.ByteArrayOutputStream()
      InstallerEventContext.observerFailed(
        new RuntimeException("boom \u001b[31m\u202e\nforged"),
        java.io.PrintStream(capturedErr, true, StandardCharsets.UTF_8)
      )
      val errText = capturedErr.toString(StandardCharsets.UTF_8).stripSuffix("\n")
      assert(errText.contains("binstaller: event observer failed:"))
      assert(!errText.contains("\u001b"))
      assert(!errText.contains("\u202e"))
      assert(!errText.contains("\n"))

    test(
      "ApplyStateStore rejects JSON null for root document, required fields, value types, and array elements"
    ):
      val tempRoot = tempDirectory("core-state-json-nulls")
      val store    = ApplyStateStore.nio(tempRoot)

      val malformedPayloads = Vector(
        "null",
        """{"schemaVersion":1,"profileName":null,"manifestFingerprint":"fp","tools":[]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":null,"tools":[]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":null}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[null]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":null,"status":"completed","installDir":null,"message":null}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":null,"installDir":null,"message":null}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":null,"message":null,"download":{"initialUrl":null,"finalUrl":"https://a","redirects":[]}}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":null,"message":null,"download":{"initialUrl":"https://a","finalUrl":"https://a","redirects":null}}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":null,"message":null,"download":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[null]}}]}"""
      )
      malformedPayloads.zipWithIndex.foreach: (json, idx) =>
        val path = tempRoot.resolve(s"bad-$idx.state.json")
        Files.writeString(path, json)
        assert(store.load(path) match
          case Left(_: ApplyStateError.DecodeFailed) => true
          case other => abort(s"expected DecodeFailed for payload $idx ($json), got $other"))

      // Optional fields with explicit JSON null still decode cleanly to None.
      val validOptionalNulls = tempRoot.resolve("valid-opt-nulls.state.json")
      Files.writeString(
        validOptionalNulls,
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":null,"message":null,"download":null}]}"""
      )
      assert(store.load(validOptionalNulls) == Right(Some(ApplyState(
        schemaVersion = 1,
        profileName = "p",
        manifestFingerprint = "fp",
        tools = Vector(ApplyStateTool(
          name = toolName("alpha"),
          status = ApplyStateToolStatus.Completed,
          installDir = None,
          message = None,
          download = None
        ))
      ))))

    test(
      "InstallerEventContext.emit isolates observer failures without swallowing event construction bugs"
    ):
      val observerCalls = new java.util.concurrent.atomic.AtomicInteger(0)
      val ctx           = InstallerEventContext.start: _ =>
        val _ = observerCalls.incrementAndGet()
      val thrown = assertThrows[IllegalStateException]:
        ctx.emit(_ => throw new IllegalStateException("core event builder defect"))
      assert(thrown.getMessage == "core event builder defect")
      assert(observerCalls.get() == 0)

    test(
      "fail-fast parallel cancellation emits onDownloadCancelled only for genuinely in-flight sibling downloads"
    ):
      val tempRoot        = tempDirectory("core-cancelled-downloads-exact")
      val betaFinishedDl  = java.util.concurrent.CountDownLatch(1)
      val gammaInFlight   = java.util.concurrent.CountDownLatch(1)
      val deltaStarted    = new java.util.concurrent.atomic.AtomicBoolean(false)
      val cancelledTools  = java.util.concurrent.ConcurrentLinkedQueue[binstaller.config.ToolName]()
      val failedDownloads = java.util.concurrent.ConcurrentLinkedQueue[binstaller.config.ToolName]()
      val finishedDownloads =
        java.util.concurrent.ConcurrentLinkedQueue[binstaller.config.ToolName]()

      def mkArtifact(url: String, bytes: Array[Byte]): BinaryDownloadArtifact =
        val file = Files.createTempFile(tempRoot, "dl-", ".bin")
        Files.write(file, bytes)
        BinaryDownloadArtifact(
          file,
          UrlProvenance.direct(url),
          binstaller.config.Sha256Digest.trusted(sha256(bytes)),
          bytes.length.toLong
        )

      def mkTool(name: String): ResolvedTool = directTool(tempRoot.resolve(s"apps/$name")).copy(
        name = toolName(name),
        download = ResolvedDownload(s"https://example.invalid/$name", name, None, None),
        executables = Vector(ResolvedExecutable(s"bin/$name", None))
      )

      val alpha = mkTool("alpha")
      val beta  = mkTool("beta")
      val gamma = mkTool("gamma")
      val delta = mkTool("delta")

      val downloadClient = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          if url.endsWith("/alpha") then
            // Wait until beta finished downloading and gamma is actively downloading before failing.
            assert(betaFinishedDl.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assert(gammaInFlight.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Left(BinaryDownloadError(url, "alpha download failed"))
          else if url.endsWith("/beta") then
            val bytes = "beta-bin".getBytes(StandardCharsets.UTF_8)
            progressObserver.onProgress(BinaryDownloadProgress.Started(
              url,
              Some(bytes.length.toLong)
            ))
            progressObserver.onProgress(BinaryDownloadProgress.Finished(
              url,
              bytes.length.toLong,
              Some(bytes.length.toLong)
            ))
            val artifact = mkArtifact(url, bytes)
            betaFinishedDl.countDown()
            Right(artifact)
          else if url.endsWith("/gamma") then
            progressObserver.onProgress(BinaryDownloadProgress.Started(url, None))
            gammaInFlight.countDown()
            Thread.sleep(30_000L)
            Right(mkArtifact(url, "gamma-bin".getBytes(StandardCharsets.UTF_8)))
          else
            deltaStarted.set(true)
            Right(mkArtifact(url, "delta-bin".getBytes(StandardCharsets.UTF_8)))

      val observer = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit = event match
          case InstallerEvent.DownloadProgress(
                name,
                _,
                _,
                _,
                DownloadProgressStatus.Finished,
                _,
                _
              ) => val _ = finishedDownloads.add(name)
          case _ => ()
        override def onDownloadFailed(
            name: binstaller.config.ToolName,
            url: String,
            reason: String
        ): Unit =
          val _ = failedDownloads.add(name)
        override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
          val _ = cancelledTools.add(name)

      val policy = ResolvedPolicy(
        appsDir = tempRoot.resolve("apps").toString,
        stateFile = None,
        allowSudoSymlinks = binstaller.config.PolicyOverride.Disabled,
        continueOnError = binstaller.config.PolicyOverride.Disabled,
        mode = binstaller.config.PolicyMode.Developer,
        allowDynamicLatestUrls = PolicyAllowance.Allowed,
        allowMissingChecksums = PolicyAllowance.Allowed
      )
      val installer = DirectBinaryInstaller(downloadClient, InstallFileSystem.nio)
      val plan      = ResolvedPlan(policy, Vector(alpha, beta, gamma, delta))
      val result    = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = policy,
          redactions = plan.redactions,
          eventContext = InstallerEventContext.start(observer),
          applyParallelism = parallelism(3)
        )
      )
      assert(result.status == InstallerRunStatus.Failed)
      assert(!deltaStarted.get())
      assert(failedDownloads.asScala.toVector == Vector(toolName("alpha")))
      assert(finishedDownloads.asScala.toVector == Vector(toolName("beta")))
      // Only gamma was genuinely in-flight; alpha failed, beta finished, delta never started.
      assert(cancelledTools.asScala.toVector == Vector(toolName("gamma")))

    test(
      "SerializedInstallerEventSink delivers onDownloadCancelled and isolates throwing observers"
    ):
      val delivered = java.util.concurrent.ConcurrentLinkedQueue[String]()
      val failures  = java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
      val alpha     = toolName("alpha")
      val beta      = toolName("beta")

      val observer = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit = event match
          case InstallerEvent.LogLine(_, line, _) => val _ = delivered.add(s"log:$line")
          case _                                  => ()
        override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
          val _ = delivered.add(s"cancel:${name.value}")
          if name == alpha then throw new RuntimeException("observer onDownloadCancelled crashed")

      ox.supervised:
        given ox.channels.BufferCapacity = ox.channels.BufferCapacity(8)
        val ctx                          = InstallerEventContext
          .start(observer)
          .copy(onObserverFailure = err => { val _ = failures.add(err) })
          .serialized
        ctx.emitDownloadCancelled(alpha)
        ctx.emitDownloadCancelled(beta)
        ctx.emit(InstallerEvent.LogLine(None, "after-cancel", _))

      assert(delivered.asScala.toVector ==
        Vector("cancel:alpha", "cancel:beta", "log:after-cancel"))
      assert(failures.asScala.toVector.map(_.getMessage) == Vector(
        "observer onDownloadCancelled crashed"
      ))

    test(
      "VerboseOutput.Enabled emits redacted, scrubbed download/archive lines and LogLine events"
    ):
      val tempRoot   = tempDirectory("core-verbose-output")
      val secret     = "ghp_verboseSecretToken99"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val directDir  = tempRoot.resolve("apps/direct")
      val archiveDir = tempRoot.resolve("apps/archived")

      val direct = directTool(directDir).copy(
        name = toolName("direct"),
        download = ResolvedDownload(
          url = s"https://example.invalid/$secret/\u001b[31m\u202edirect.bin",
          filename = "direct.bin",
          checksum = None,
          archive = None
        ),
        executables = Vector(ResolvedExecutable("bin/direct", None))
      )
      val archived = archiveTool(
        archiveDir,
        binstaller.config.ArchiveType.TarGz,
        files = Vector("pkg/archived" -> "bin/archived"),
        executable = "bin/archived"
      ).copy(
        name = toolName("archived"),
        download = archiveTool(
          archiveDir,
          binstaller.config.ArchiveType.TarGz,
          files = Vector("pkg/archived" -> "bin/archived"),
          executable = "bin/archived"
        ).download.copy(
          url = s"https://example.invalid/$secret/archived.tar.gz",
          filename = s"archived-$secret-\u001b[31m.tar.gz"
        )
      )

      val tarBytes = tarGzArchive(Vector("pkg/archived" -> "archived-bin"))
      val client   = RoutingBinaryDownloadClient(Map(
        direct.download.url   -> Right("direct-bin".getBytes(StandardCharsets.UTF_8)),
        archived.download.url -> Right(tarBytes)
      ))
      val installer = DirectBinaryInstaller(client, InstallFileSystem.nio)
      val policy    = ResolvedPolicy.restricted(tempRoot.resolve("apps").toString)
      val plan      = ResolvedPlan(policy, Vector(direct, archived), redactions)

      // 1) VerboseOutput.Enabled emits download + archive extraction lines and LogLine events.
      val verboseObserver = RecordingInstallerEventObserver()
      val verboseResult   = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = policy,
          redactions = redactions,
          verboseOutput = VerboseOutput.Enabled,
          eventContext = InstallerEventContext.start(verboseObserver)
        )
      )
      assert(verboseResult.status == InstallerRunStatus.Succeeded)
      val verboseLines = verboseResult.lines.filter(_.startsWith("verbose "))
      assert(verboseLines.size == 3)
      assert(verboseLines.exists(l =>
        l.startsWith("verbose direct: download https://example.invalid/<redacted>/") &&
          l.endsWith("direct.bin")
      ))
      assert(!verboseLines.exists(_.startsWith("verbose direct: extract")))
      assert(verboseLines.contains(
        "verbose archived: download https://example.invalid/<redacted>/archived.tar.gz"
      ))
      assert(verboseLines.contains(
        "verbose archived: extract tar.gz archived-<redacted>-?[31m.tar.gz"
      ))
      assert(verboseLines.forall(l =>
        !l.contains(secret) && !l.contains("\u001b") && !l.contains("\u202e")
      ))

      val logEvents = verboseObserver.events.collect:
        case InstallerEvent.LogLine(tool, line, _) => (tool, line)
      assert(logEvents.map(_._2).toSet == verboseLines.toSet)
      assert(logEvents.size == verboseLines.size)
      val directLogs = logEvents.collect:
        case (Some(name), line) if name == toolName("direct") => line
      val archivedLogs = logEvents.collect:
        case (Some(name), line) if name == toolName("archived") => line
      assert(directLogs == Vector(
        "verbose direct: download https://example.invalid/<redacted>/?[31m?direct.bin"
      ))
      assert(archivedLogs == Vector(
        "verbose archived: download https://example.invalid/<redacted>/archived.tar.gz",
        "verbose archived: extract tar.gz archived-<redacted>-?[31m.tar.gz"
      ))

      // 2) VerboseOutput.Disabled emits no verbose lines or verbose LogLine events.
      val quietObserver = RecordingInstallerEventObserver()
      val quietResult   = installer.installPlanWithContext(
        plan,
        ApplyRunContext(
          policy = policy,
          redactions = redactions,
          verboseOutput = VerboseOutput.Disabled,
          eventContext = InstallerEventContext.start(quietObserver)
        )
      )
      assert(quietResult.status == InstallerRunStatus.Succeeded)
      assert(!quietResult.lines.exists(_.startsWith("verbose ")))
      assert(!quietObserver.events.exists(_.isInstanceOf[InstallerEvent.LogLine]))

    test(
      "failed sibling download interrupted during emitDownloadFailed does not emit onDownloadCancelled"
    ):
      val tempRoot = tempDirectory("core-fail-not-cancelled")
      val appsDir  = tempRoot.resolve("apps")
      val alpha    = directTool(appsDir.resolve("alpha"))
      val beta     = directTool(appsDir.resolve("beta")).copy(
        name = toolName("beta"),
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val gamma = directTool(appsDir.resolve("gamma")).copy(
        name = toolName("gamma"),
        download = alpha.download.copy(url = "https://example.invalid/gamma", filename = "gamma"),
        executables = Vector(ResolvedExecutable("bin/gamma", None))
      )

      val betaInEmitFailed = java.util.concurrent.CountDownLatch(1)
      val gammaInFlight    = java.util.concurrent.CountDownLatch(1)
      val failedTools    = java.util.concurrent.ConcurrentLinkedQueue[binstaller.config.ToolName]()
      val cancelledTools = java.util.concurrent.ConcurrentLinkedQueue[binstaller.config.ToolName]()

      val downloadClient = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          if url == beta.download.url then
            Left(BinaryDownloadError(url, "beta download failed"))
          else if url == gamma.download.url then
            gammaInFlight.countDown()
            Thread.sleep(30_000L)
            Left(BinaryDownloadError(url, "expected cancellation"))
          else
            // Wait until beta is blocked inside emitDownloadFailed and gamma is in-flight,
            // then fail alpha to trigger fail-fast cancellation of both siblings.
            assert(betaInEmitFailed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assert(gammaInFlight.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Left(BinaryDownloadError(url, "alpha download failed"))

      val observer = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit = ()
        override def onDownloadFailed(
            name: binstaller.config.ToolName,
            url: String,
            reason: String
        ): Unit =
          val _ = failedTools.add(name)
          if name == beta.name then
            betaInEmitFailed.countDown()
            Thread.sleep(30_000L)
        override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
          val _ = cancelledTools.add(name)

      val policy = ResolvedPolicy.restricted(appsDir.toString).copy(
        continueOnError = binstaller.config.PolicyOverride.Disabled
      )
      val preparer  = ToolArtifactPreparer(downloadClient, InstallFileSystem.nio)
      val resources = PreparationResources()
      val context   = ApplyRunContext(
        policy = policy,
        redactions = SensitiveValueRedactions.empty,
        eventContext = InstallerEventContext.start(observer),
        applyParallelism = parallelism(3)
      )

      val prepared = OrderedToolPreparer.runInOrder(
        Vector(alpha, beta, gamma),
        preparer,
        context,
        resources,
        Vector.empty[PreparedToolResult]
      ): (acc, item) =>
        val step = item match
          case _: PreparedToolResult.Failed => OrderedToolPreparer.BatchStep.Stop
          case _                            => OrderedToolPreparer.BatchStep.Continue
        (acc :+ item) -> step

      assert(prepared.map(_.tool.name) == Vector(toolName("alpha")))
      assert(failedTools.asScala.toSet == Set(toolName("alpha"), toolName("beta")))
      // Beta already finished downloading (with Left) before being interrupted in emitDownloadFailed;
      // only genuinely in-flight gamma may receive onDownloadCancelled.
      assert(cancelledTools.asScala.toVector == Vector(toolName("gamma")))

    test(
      "external interruption of parallel applyWithEvents emits onDownloadCancelled for every in-flight download after worker forks join"
    ):
      val tempRoot = tempDirectory("core-external-cancel-events")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "cancel.state.json"))
      val started  = java.util.concurrent.CountDownLatch(2)
      val exited   = java.util.concurrent.atomic.AtomicInteger(0)
      val prematureCancelCallbacks = java.util.concurrent.atomic.AtomicInteger(0)
      val cancelledTools = java.util.concurrent.ConcurrentLinkedQueue[binstaller.config.ToolName]()

      val blockingClient = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          started.countDown()
          try
            Thread.sleep(30_000L)
            Left(BinaryDownloadError(url, "expected cancellation"))
          finally
            val _ = exited.incrementAndGet()

      val observer = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit                                 = ()
        override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
          if exited.get() < 2 then
            val _ = prematureCancelCallbacks.incrementAndGet()
          val _ = cancelledTools.add(name)

      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(blockingClient, InstallFileSystem.nio),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val cancelled = ox.unsupervised:
        val running = ox.forkCancellable(
          service.applyWithEvents(
            applyOptions(config).copy(applyParallelism = parallelism(2)),
            observer
          )
        )
        assert(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        running.cancel()

      assert(cancelled.left.exists(_.isInstanceOf[InterruptedException]))
      assert(exited.get() == 2)
      assert(prematureCancelCallbacks.get() == 0)
      assert(cancelledTools.asScala.toVector == Vector(toolName("alpha"), toolName("beta")))

    test(
      "NioApplyStateStore.save returns Left(WriteFailed) instead of throwing on malformed null-field ApplyState"
    ):
      val tempRoot  = tempDirectory("core-state-save-malformed")
      val store     = ApplyStateStore.nio(tempRoot)
      val statePath = tempRoot.resolve("malformed.state.json")
      val malformed = Vector(
        ApplyState(ApplyState.schemaVersion, "profile", "fp", null),
        ApplyState(ApplyState.schemaVersion, "profile", "fp", Vector(null)),
        ApplyState(
          ApplyState.schemaVersion,
          "profile",
          "fp",
          Vector(ApplyStateTool(null, ApplyStateToolStatus.Completed, None, None))
        ),
        ApplyState(
          ApplyState.schemaVersion,
          "profile",
          "fp",
          Vector(ApplyStateTool(toolName("alpha"), null, None, None))
        )
      )

      malformed.foreach: badState =>
        store.save(statePath, badState) match
          case Left(ApplyStateError.WriteFailed(path, message)) =>
            assert(path == statePath)
            assert(message.nonEmpty && message != "null")
          case other => abort(s"expected WriteFailed, got $other")

      assert(!Files.exists(statePath))
      assert(!hasTempStateFile(tempRoot, "malformed.state.json"))

    test(
      "null or throwing ApplyStateStore.cwd is isolated as InvalidPath and emits Summary while InterruptedException propagates"
    ):
      val tempRoot = tempDirectory("core-state-cwd-guards")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "cwd.state.json"))
      val opts     = applyOptions(config)

      StatePathResolver.resolve("cwd.state.json", null) match
        case Left(ApplyStateError.InvalidPath("cwd.state.json", message)) =>
          assert(message == "state store working directory must not be null")
        case other => abort(s"expected InvalidPath for null cwd, got $other")

      def serviceWithCwd(getCwd: () => Path): BinaryInstaller = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("must not download"),
          InstallFileSystem.nio
        ),
        stateStore = new ApplyStateStore:
          def cwd: Path                                                          = getCwd()
          def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = Right(None)
          def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = Right(())
      )

      val nullCwdService  = serviceWithCwd(() => null)
      val nullPlanObs     = RecordingInstallerEventObserver()
      val nullApplyObs    = RecordingInstallerEventObserver()
      val nullPlanResult  = nullCwdService.planWithEvents(opts, nullPlanObs)
      val nullApplyResult = nullCwdService.applyWithEvents(opts, nullApplyObs)
      assert(nullPlanResult.status == InstallerRunStatus.Failed)
      assert(
        nullPlanResult.lines.exists(_.contains("state store working directory must not be null"))
      )
      assert(nullPlanObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)
      assert(nullApplyResult.status == InstallerRunStatus.Failed)
      assert(nullApplyResult.lines == nullPlanResult.lines)
      assert(nullApplyObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)

      val throwingCwdService = serviceWithCwd(() => throw new IllegalStateException("cwd boom"))
      val throwPlanObs       = RecordingInstallerEventObserver()
      val throwApplyObs      = RecordingInstallerEventObserver()
      val throwPlanResult    = throwingCwdService.planWithEvents(opts, throwPlanObs)
      val throwApplyResult   = throwingCwdService.applyWithEvents(opts, throwApplyObs)
      assert(throwPlanResult.status == InstallerRunStatus.Failed)
      assert(throwPlanResult.lines.exists(_.contains("cwd boom")))
      assert(throwPlanObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)
      assert(throwApplyResult.status == InstallerRunStatus.Failed)
      assert(throwApplyResult.lines == throwPlanResult.lines)
      assert(throwApplyObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)

      val interruptCwdService =
        serviceWithCwd(() => throw new InterruptedException("cwd interrupted"))
      val planInt = assertThrows[InterruptedException]:
        val _ = interruptCwdService.planWithEvents(opts, InstallerEventObserver.none)
      assert(planInt.getMessage == "cwd interrupted")
      val applyInt = assertThrows[InterruptedException]:
        val _ = interruptCwdService.applyWithEvents(opts, InstallerEventObserver.none)
      assert(applyInt.getMessage == "cwd interrupted")
      assert(!Files.exists(tempRoot.resolve("apps")))

    test(
      "ApplyStateStoreOps isolates NonFatal load and save throws while propagating InterruptedException"
    ):
      val tempRoot  = tempDirectory("core-state-store-ops")
      val statePath = tempRoot.resolve("ops.state.json")
      val state     = ApplyState.empty("profile", "fp")

      val throwingStore = new ApplyStateStore:
        def cwd: Path                                                     = tempRoot
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]] =
          throw new IllegalStateException("state load boom")
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          throw new IllegalStateException("state save boom")

      ApplyStateStoreOps.load(throwingStore, statePath) match
        case Left(ApplyStateError.ReadFailed(path, msg)) =>
          assert(path == statePath)
          assert(msg == "state load boom")
        case other => abort(s"expected ReadFailed, got $other")

      ApplyStateStoreOps.save(throwingStore, statePath, state) match
        case Left(ApplyStateError.WriteFailed(path, msg)) =>
          assert(path == statePath)
          assert(msg == "state save boom")
        case other => abort(s"expected WriteFailed, got $other")

      val interruptStore = new ApplyStateStore:
        def cwd: Path                                                     = tempRoot
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]] =
          throw new InterruptedException("state load interrupted")
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          throw new InterruptedException("state save interrupted")

      val loadInt = assertThrows[InterruptedException]:
        val _ = ApplyStateStoreOps.load(interruptStore, statePath)
      assert(loadInt.getMessage == "state load interrupted")

      val saveInt = assertThrows[InterruptedException]:
        val _ = ApplyStateStoreOps.save(interruptStore, statePath, state)
      assert(saveInt.getMessage == "state save interrupted")

    test("intermediate symlink under appsDir refuses stateful resume skip"):
      val tempRoot = tempDirectory("core-state-intermediate-symlink")
      val appsDir  = tempRoot.resolve("apps")
      val yaml     = s"""apiVersion: binstaller.io/v1alpha1
                        |kind: BinaryDistributionProfile
                        |metadata:
                        |  name: nested-symlink-state
                        |spec:
                        |  policy:
                        |    appsDir: "$appsDir"
                        |    stateFile: "nested.state.json"
                        |  vars: {}
                        |  versions:
                        |    alpha: "1.0.0"
                        |  plan:
                        |    - name: alpha
                        |      kind: binary-tool
                        |      spec:
                        |        versionRef: alpha
                        |        installDir: "$appsDir/group/alpha"
                        |        download:
                        |          url: https://example.invalid/alpha
                        |          filename: alpha
                        |        executables:
                        |          - path: bin/alpha
                        |""".stripMargin
      val config    = writeConfig(tempRoot, yaml)
      var downloads = 0
      val client    = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          downloads += 1
          Right(BinaryDownloadResult(
            "alpha-bin".getBytes(StandardCharsets.UTF_8),
            UrlProvenance.direct(url)
          ))
      val service = statefulService(tempRoot, client)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads == 1)

      // Strip installed metadata to simulate a legacy install where stateful resume uses IfPresent,
      // then confirm normal resume skips before introducing an intermediate symlink under appsDir.
      val installDir = appsDir.resolve("group/alpha")
      Files.delete(installDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(installDir.resolve(InstalledMetadata.checksumFileName))
      val cleanResume = service.apply(applyOptions(config))
      assert(cleanResume.status == InstallerRunStatus.Succeeded)
      assert(cleanResume.skippedTools == 1)
      assert(downloads == 1)

      // Replace apps/group with a symlink to an external directory holding the identical install tree.
      val externalGroup = tempRoot.resolve("external-group")
      val _             = Files.move(appsDir.resolve("group"), externalGroup)
      val _             = Files.createSymbolicLink(appsDir.resolve("group"), externalGroup)

      val symlinkResult = service.apply(applyOptions(config))
      assert(symlinkResult.status == InstallerRunStatus.Failed)
      assert(symlinkResult.skippedTools == 0)
      assert(downloads == 2)
      assert(symlinkResult.lines.exists(_.contains(
        "install directory parent traverses a symbolic link inside appsDir"
      )))

    test(
      "throwing ApplyStateStore load and save return typed errors and emit Summary while InterruptedException propagates"
    ):
      val tempRoot = tempDirectory("core-state-store-throwing")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "throw.state.json"))
      val opts     = applyOptions(config)

      def serviceWithStore(store: ApplyStateStore): BinaryInstaller = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        stateStore = store
      )

      // 1) Throwing load returns ReadFailed and emits Summary without installing any tools.
      val throwingLoadStore = new ApplyStateStore:
        def cwd: Path                                                     = tempRoot
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]] =
          throw new IllegalStateException("load exploded")
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = Right(())
      val loadObs    = RecordingInstallerEventObserver()
      val loadResult = serviceWithStore(throwingLoadStore).applyWithEvents(opts, loadObs)
      assert(loadResult.status == InstallerRunStatus.Failed)
      assert(loadResult.lines.exists(l =>
        l.contains("state read failed") && l.contains("load exploded")
      ))
      assert(loadObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, Some(_), _, _) => true
        case _                                                                         => false)
      assert(!Files.exists(tempRoot.resolve("apps")))

      // 2) Throwing save in onTerminal returns WriteFailed, discards remaining stages, and emits Summary.
      val delegate          = ApplyStateStore.nio(tempRoot)
      val throwingSaveStore = new ApplyStateStore:
        def cwd: Path                                                          = delegate.cwd
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = delegate.load(path)
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          throw new IllegalStateException("save exploded")
      val saveObs    = RecordingInstallerEventObserver()
      val saveResult = serviceWithStore(throwingSaveStore).applyWithEvents(opts, saveObs)
      assert(saveResult.status == InstallerRunStatus.Failed)
      assert(saveResult.lines.exists(l =>
        l.startsWith("state write failed:") && l.contains("save exploded")
      ))
      assert(saveObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 1, 0, 0, Some(_), _, _) => true
        case _                                                                         => false)
      assert(Files.isRegularFile(tempRoot.resolve("apps/alpha/bin/alpha")))
      assert(!Files.exists(tempRoot.resolve("apps/beta")))
      assert(!hasStagedInstall(tempRoot, "beta"))

      // 3) Throwing save in finish() (--reset-state when all tools are already installed) returns WriteFailed and emits Summary.
      val cleanService = serviceWithStore(delegate)
      assert(cleanService.apply(opts).status == InstallerRunStatus.Succeeded)
      val finishSaveStore = new ApplyStateStore:
        def cwd: Path                                                          = delegate.cwd
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = delegate.load(path)
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          throw new IllegalStateException("finish save exploded")
      val finishObs    = RecordingInstallerEventObserver()
      val finishResult = serviceWithStore(finishSaveStore).applyWithEvents(
        opts.copy(resetState = ResetState.Enabled),
        finishObs
      )
      assert(finishResult.status == InstallerRunStatus.Failed)
      assert(finishResult.lines.exists(l =>
        l.startsWith("state write failed:") && l.contains("finish save exploded")
      ))
      assert(finishObs.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 2, Some(_), _, _) => true
        case _                                                                         => false)

      // 4) InterruptedException from load or save propagates instead of being swallowed.
      val interruptLoadService = serviceWithStore(new ApplyStateStore:
        def cwd: Path                                                     = tempRoot
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]] =
          throw new InterruptedException("load interrupted")
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = Right(()))
      val loadInt = assertThrows[InterruptedException]:
        val _ = interruptLoadService.applyWithEvents(opts, InstallerEventObserver.none)
      assert(loadInt.getMessage == "load interrupted")

      val interruptSaveService = serviceWithStore(new ApplyStateStore:
        def cwd: Path                                                          = delegate.cwd
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = delegate.load(path)
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          throw new InterruptedException("save interrupted"))
      val resetOpts = opts.copy(resetState = ResetState.Enabled)
      val saveInt   = assertThrows[InterruptedException]:
        val _ = interruptSaveService.applyWithEvents(resetOpts, InstallerEventObserver.none)
      assert(saveInt.getMessage == "save interrupted")

    test(
      "stateful runner preserves LinkedHashMap move-to-end ordering and duplicate-entry fallback"
    ):
      val tempRoot  = tempDirectory("core-state-ordering-and-dups")
      val stateFile = "ordering.state.json"
      val yaml      = s"""apiVersion: binstaller.io/v1alpha1
                         |kind: BinaryDistributionProfile
                         |metadata:
                         |  name: ordering-profile
                         |spec:
                         |  policy:
                         |    appsDir: "$tempRoot/apps"
                         |    stateFile: "$stateFile"
                         |  vars: {}
                         |  versions:
                         |    alpha: "1.0.0"
                         |    beta: "1.0.0"
                         |    gamma: "1.0.0"
                         |  plan:
                         |    - name: alpha
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: alpha
                         |        installDir: "$tempRoot/apps/alpha"
                         |        download:
                         |          url: https://example.invalid/alpha
                         |          filename: alpha
                         |        executables:
                         |          - path: bin/alpha
                         |    - name: beta
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: beta
                         |        installDir: "$tempRoot/apps/beta"
                         |        download:
                         |          url: https://example.invalid/beta
                         |          filename: beta
                         |        executables:
                         |          - path: bin/beta
                         |    - name: gamma
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: gamma
                         |        installDir: "$tempRoot/apps/gamma"
                         |        download:
                         |          url: https://example.invalid/gamma
                         |          filename: gamma
                         |        executables:
                         |          - path: bin/gamma
                         |""".stripMargin
      val config  = writeConfig(tempRoot, yaml)
      val service = statefulService(
        tempRoot,
        FakeBinaryDownloadClient.success("tool-binary".getBytes(StandardCharsets.UTF_8))
      )
      val store = ApplyStateStore.nio(tempRoot)

      // 1) Initial install creates distinct state entries [alpha, beta, gamma].
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      val seeded = loadState(tempRoot, stateFile)
      assert(seeded.tools.map(_.name.value) == Vector("alpha", "beta", "gamma"))

      // 2) Distinct-name LinkedHashMap fast path: mark alpha failed, rerun -> alpha moves to end.
      val alphaFailed = seeded.copy(tools =
        Vector(
          ApplyStateTool(toolName("alpha"), ApplyStateToolStatus.Failed, None, Some("retry")),
          seeded.tools(1),
          seeded.tools(2)
        )
      )
      assert(store.save(tempRoot.resolve(stateFile), alphaFailed).isRight)
      val retryAlpha = service.apply(
        applyOptions(config).copy(forceInstalled = ForceInstalled.Disabled)
      )
      assert(retryAlpha.status == InstallerRunStatus.Succeeded)
      assert(retryAlpha.skippedTools ==
        3) // beta & gamma skipped from state, alpha verified on disk
      val afterMoveToEnd = loadState(tempRoot, stateFile)
      assert(afterMoveToEnd.tools.map(_.name.value) == Vector("beta", "gamma", "alpha"))

      // 3) Hand-edited duplicate tool rows: first-occurrence wins for skip, and Vector fallback
      //    preserves untouched duplicates until that tool itself is updated.
      val completedAlpha = seeded.tools(0)
      val completedGamma = seeded.tools(2)
      val duplicateState = seeded.copy(tools =
        Vector(
          completedAlpha,
          ApplyStateTool(toolName("beta"), ApplyStateToolStatus.Failed, None, Some("retry beta")),
          ApplyStateTool(toolName("alpha"), ApplyStateToolStatus.Failed, None, Some("stale dup")),
          completedGamma
        )
      )
      assert(store.save(tempRoot.resolve(stateFile), duplicateState).isRight)
      Files.delete(tempRoot.resolve("apps/beta/bin/beta"))

      val afterDupRetry = service.apply(applyOptions(config))
      assert(afterDupRetry.status == InstallerRunStatus.Succeeded)
      assert(afterDupRetry.lines.contains("skipped alpha: already completed in state"))
      assert(afterDupRetry.lines.contains("skipped gamma: already completed in state"))
      assert(afterDupRetry.lines.exists(_.contains("installed beta")))
      val afterBetaUpdate = loadState(tempRoot, stateFile)
      assert(afterBetaUpdate.tools.map(t => t.name.value -> t.status) == Vector(
        "alpha" -> ApplyStateToolStatus.Completed,
        "alpha" -> ApplyStateToolStatus.Failed,
        "gamma" -> ApplyStateToolStatus.Completed,
        "beta"  -> ApplyStateToolStatus.Completed
      ))

      // 4) Updating alpha itself removes all duplicate alpha rows and appends the updated row at the end.
      val forceAlpha = service.apply(
        applyOptions(config).copy(
          selection = ToolSelection(Vector("alpha"), Vector.empty),
          forceInstalled = ForceInstalled.Enabled
        )
      )
      assert(forceAlpha.status == InstallerRunStatus.Succeeded)
      val afterAlphaDedupe = loadState(tempRoot, stateFile)
      assert(afterAlphaDedupe.tools.map(t => t.name.value -> t.status) == Vector(
        "gamma" -> ApplyStateToolStatus.Completed,
        "beta"  -> ApplyStateToolStatus.Completed,
        "alpha" -> ApplyStateToolStatus.Completed
      ))

    test(
      "ApplyStateStore rejects [null] JSON and programmatic Some(null) for optional ApplyStateTool fields"
    ):
      val tempRoot  = tempDirectory("core-state-option-nulls")
      val store     = ApplyStateStore.nio(tempRoot)
      val statePath = tempRoot.resolve("some-null.state.json")

      val tamperedPayloads = Vector(
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":[null],"message":null,"download":null}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":null,"message":[null],"download":null}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","status":"completed","installDir":null,"message":null,"download":[null]}]}"""
      )
      tamperedPayloads.zipWithIndex.foreach: (json, idx) =>
        val path = tempRoot.resolve(s"bad-opt-$idx.state.json")
        Files.writeString(path, json)
        assert(store.load(path) match
          case Left(_: ApplyStateError.DecodeFailed) => true
          case other => abort(s"expected DecodeFailed for payload $idx ($json), got $other"))

      val baseTool = ApplyStateTool(
        name = toolName("alpha"),
        status = ApplyStateToolStatus.Completed,
        installDir = Some("/tmp/apps/alpha"),
        message = None,
        download = None
      )
      val someNullCases = Vector(
        "installDir" -> baseTool.copy(installDir = Some(null)),
        "message"    -> baseTool.copy(message = Some(null)),
        "download"   -> baseTool.copy(download = Some(null))
      )
      someNullCases.foreach: (fieldName, badTool) =>
        val badState = ApplyState(ApplyState.schemaVersion, "profile", "fp", Vector(badTool))
        store.save(statePath, badState) match
          case Left(ApplyStateError.WriteFailed(path, message)) =>
            assert(path == statePath)
            assert(message.contains(s"field '$fieldName' must not contain null"))
          case other => abort(s"expected WriteFailed for $fieldName, got $other")

      val nullOptionState = ApplyState(
        ApplyState.schemaVersion,
        "profile",
        "fp",
        Vector(baseTool.copy(installDir = null))
      )
      store.save(statePath, nullOptionState) match
        case Left(ApplyStateError.WriteFailed(path, message)) =>
          assert(path == statePath)
          assert(message.contains("field 'installDir' must not be null"))
        case other => abort(s"expected WriteFailed for null installDir, got $other")

      assert(!Files.exists(statePath))
      assert(!hasTempStateFile(tempRoot, "some-null.state.json"))

      val validState = ApplyState(ApplyState.schemaVersion, "profile", "fp", Vector(baseTool))
      assert(store.save(statePath, validState) == Right(()))
      assert(store.load(statePath) == Right(Some(validState)))

    test(
      "applyWithEvents queries ApplyStateStore.cwd only once and preserves state-path rendering"
    ):
      val tempRoot      = tempDirectory("core-state-cwd-once")
      val stateFile     = "single-cwd.state.json"
      val config        = writeConfig(tempRoot, twoToolYaml(tempRoot, stateFile))
      val delegate      = ApplyStateStore.nio(tempRoot)
      val cwdCalls      = java.util.concurrent.atomic.AtomicInteger(0)
      val countingStore = new ApplyStateStore:
        def cwd: Path =
          val _ = cwdCalls.incrementAndGet()
          delegate.cwd
        def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = delegate.load(path)
        def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
          delegate.save(path, state)
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        stateStore = countingStore
      )

      val firstObserver = RecordingInstallerEventObserver()
      val firstResult   = service.applyWithEvents(applyOptions(config), firstObserver)
      assert(firstResult.status == InstallerRunStatus.Succeeded)
      assert(cwdCalls.get() == 1)
      assert(Files.isRegularFile(tempRoot.resolve(stateFile)))
      assert(firstObserver.events.exists:
        case InstallerEvent.PlanReady(_, Some(path), _) => path == stateFile
        case _                                          => false)
      assert(firstObserver.events.exists:
        case InstallerEvent.LogLine(None, line, _) => line == s"state file: $stateFile"
        case _                                     => false)
      assert(firstObserver.events.exists:
        case InstallerEvent.StateLoading(path, _) => path == stateFile
        case _                                    => false)
      assert(firstObserver.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Succeeded, 2, 0, 0, Some(path), _, _) =>
          path == stateFile
        case _ => false)

      val secondObserver = RecordingInstallerEventObserver()
      val secondResult   = service.applyWithEvents(applyOptions(config), secondObserver)
      val resolvedString = tempRoot.resolve(stateFile).toAbsolutePath.normalize().toString
      assert(secondResult.status == InstallerRunStatus.Succeeded)
      assert(secondResult.skippedTools == 2)
      assert(cwdCalls.get() == 2)
      assert(secondObserver.events.exists:
        case InstallerEvent.ToolSkipped(_, "already completed in state", Some(path), _) => path ==
            resolvedString
        case _ => false)
      assert(secondObserver.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Succeeded, 0, 0, 2, Some(path), _, _) =>
          path == stateFile
        case _ => false)

    test("PersistedJson.strictReadWriter write0 rejects null with Abort instead of NPE"):
      import ApplyState.given
      import LockFile.given

      def assertNullAborts[A <: AnyRef](label: String)(using
          rw: upickle.default.ReadWriter[A]
      ): Unit =
        val renderer0 = ujson.StringRenderer()
        val abort0    = assertThrows[upickle.core.Abort]:
          val _ = rw.write0(renderer0, null.asInstanceOf[A])
        assert(abort0.getMessage.contains(s"expected $label, found null"))

        val renderer = ujson.StringRenderer()
        val abort1   = assertThrows[upickle.core.Abort]:
          val _ = rw.write(renderer, null.asInstanceOf[A])
        assert(abort1.getMessage.contains(s"expected $label, found null"))

      assertNullAborts[ApplyState]("apply state")
      assertNullAborts[ApplyStateTool]("apply state tool")
      assertNullAborts[ApplyStateToolStatus]("apply state tool status")
      assertNullAborts[LockFile]("lock file")
      assertNullAborts[LockFileTool]("lock tool")
      assertNullAborts[LockFileChecksum]("lock checksum")
      assertNullAborts[LockedChecksumSource]("checksum source")

    test(
      "NioApplyStateStore.save and PersistedJson.writeAtomically reject non-file paths without creating temp files"
    ):
      val tempRoot   = tempDirectory("core-state-nonfile-paths")
      val subDir     = Files.createDirectory(tempRoot.resolve("sub"))
      val store      = ApplyStateStore.nio(tempRoot)
      val validState = ApplyState.empty("profile", "fp")

      def listEntries(dir: Path): java.util.Set[Path] =
        scala.util.Using.resource(Files.list(dir))(_.collect(java.util.stream.Collectors.toSet()))

      def tempFiles(dir: Path): Set[Path] = scala.util.Using.resource(Files.list(dir)): stream =>
        stream
          .iterator()
          .asScala
          .filter: entry =>
            val name = entry.getFileName.toString
            name.startsWith(".") && name.contains(".tmp-")
          .toSet

      val cwd            = Path.of("").toAbsolutePath.normalize()
      val cwdParent      = Option(cwd.getParent)
      val beforeCwdTemps = tempFiles(cwd)
      val beforeParent   = cwdParent.map(parent => parent -> tempFiles(parent))

      val nonFilePaths = Vector(
        Path.of("."),
        Path.of(".."),
        Path.of("sub/."),
        Path.of(""),
        Path.of("/"),
        subDir.resolve("."),
        subDir.resolve("..")
      )

      var tempPathInvocations = 0
      nonFilePaths.foreach: badPath =>
        store.save(badPath, validState) match
          case Left(ApplyStateError.WriteFailed(path, message)) =>
            assert(path == badPath)
            assert(message == "path must name a file")
          case other =>
            abort(s"expected WriteFailed for NioApplyStateStore.save '$badPath', got $other")

        val jsonResult = PersistedJson.writeJsonAtomically(badPath, validState)
        assert(jsonResult == Left("path must name a file"))

        val atomicResult = PersistedJson.writeAtomically(
          badPath,
          "{}",
          (parent, target) =>
            tempPathInvocations += 1
            parent.resolve(s".unexpected-${target.getFileName}")
        )
        assert(atomicResult == Left("path must name a file"))

      assert(PersistedJson.writeAtomically(null, "{}") == Left("path must name a file"))
      assert(PersistedJson.writeJsonAtomically(null, validState) == Left("path must name a file"))
      assert(tempPathInvocations == 0)
      assert((tempFiles(cwd) -- beforeCwdTemps).isEmpty)
      beforeParent.foreach((parent, before) => assert((tempFiles(parent) -- before).isEmpty))
      assert(listEntries(subDir).isEmpty)
      assert(listEntries(tempRoot) == java.util.Set.of(subDir))

    test(
      "ApplyStateStoreOps normalizes null, Left(null), Right(null), and Right(Some(null)) returns into typed errors"
    ):
      val tempRoot  = tempDirectory("core-state-store-null-returns")
      val statePath = tempRoot.resolve("nulls.state.json")
      val state     = ApplyState.empty("profile", "fp")

      val loadCases: Vector[(String, Either[ApplyStateError, Option[ApplyState]], String)] = Vector(
        ("null", null, "apply state store returned null"),
        ("left-null", Left(null), "apply state store returned null error"),
        ("right-null", Right(null), "apply state store returned null state option"),
        (
          "right-some-null",
          Right(Some(null.asInstanceOf[ApplyState])),
          "apply state store returned null state"
        )
      )

      loadCases.foreach: (label, returned, expectedMessage) =>
        val store = new ApplyStateStore:
          def cwd: Path                                                          = tempRoot
          def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = returned
          def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = Right(())
        ApplyStateStoreOps.load(store, statePath) match
          case Left(ApplyStateError.ReadFailed(path, message)) =>
            assert(path == statePath)
            assert(message == expectedMessage)
          case other => abort(s"expected ReadFailed for load case '$label', got $other")

      val saveCases: Vector[(String, Either[ApplyStateError, Unit], String)] = Vector(
        ("null", null, "apply state store returned null"),
        ("left-null", Left(null), "apply state store returned null error"),
        (
          "right-null",
          Right(null).asInstanceOf[Either[ApplyStateError, Unit]],
          "apply state store returned null result"
        )
      )

      saveCases.foreach: (label, returned, expectedMessage) =>
        val store = new ApplyStateStore:
          def cwd: Path                                                          = tempRoot
          def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = Right(None)
          def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = returned
        ApplyStateStoreOps.save(store, statePath, state) match
          case Left(ApplyStateError.WriteFailed(path, message)) =>
            assert(path == statePath)
            assert(message == expectedMessage)
          case other => abort(s"expected WriteFailed for save case '$label', got $other")

    test("StatePathResolver.resolveSelected handles absent, valid, and invalid state paths"):
      val tempRoot = tempDirectory("core-state-resolve-selected")
      val config   = writeConfig(tempRoot, twoToolYaml(tempRoot, "from-profile.state.json"))
      val profile  = binstaller.config.ConfigModule.load(config) match
        case Right(value) => value
        case Left(error)  => abort(s"unexpected load failure: $error")
      val plan = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64")),
        FakeHttpTextClient("")
      ) match
        case Right(value) => value
        case Left(error)  => abort(s"unexpected plan failure: $error")
      val store = ApplyStateStore.nio(tempRoot)

      val statelessPlan = plan.copy(policy = plan.policy.copy(stateFile = None))
      assert(StatePathResolver.resolveSelected(applyOptions(config), statelessPlan, store) ==
        Right(None))

      val fromProfile = StatePathResolver.resolveSelected(applyOptions(config), plan, store)
      assert(fromProfile == Right(Some(ResolvedStateFile(
        "from-profile.state.json",
        tempRoot.resolve("from-profile.state.json").toAbsolutePath.normalize()
      ))))

      val overridden = StatePathResolver.resolveSelected(
        applyOptions(config).copy(statePath = Some("override.state.json")),
        plan,
        store
      )
      assert(overridden == Right(Some(ResolvedStateFile(
        "override.state.json",
        tempRoot.resolve("override.state.json").toAbsolutePath.normalize()
      ))))

      val invalid = StatePathResolver.resolveSelected(
        applyOptions(config).copy(statePath = Some("../escape.state.json")),
        plan,
        store
      )
      assert(invalid.left.exists(_.isInstanceOf[ApplyStateError.InvalidPath]))

    test(
      "PreparationResources.emitCancelledDownloads isolates interrupt flags, NonFatal observers, and InterruptedException"
    ):
      val tempRoot = tempDirectory("core-prep-cancelled-downloads")
      val policy   = ResolvedPolicy.restricted(tempRoot.toString)
      val alpha    = directTool(tempRoot.resolve("alpha"))
      val beta     = directTool(tempRoot.resolve("beta")).copy(
        name = toolName("beta"),
        download = alpha.download.copy(url = "https://example.invalid/beta", filename = "beta"),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val gamma = directTool(tempRoot.resolve("gamma")).copy(
        name = toolName("gamma"),
        download = alpha.download.copy(url = "https://example.invalid/gamma", filename = "gamma"),
        executables = Vector(ResolvedExecutable("bin/gamma", None))
      )
      val manifestTools = Vector(alpha, beta, gamma)

      def runContext(
          observer: InstallerEventObserver,
          onObserverFailure: Throwable => Unit = _ => ()
      ): ApplyRunContext = ApplyRunContext(
        policy = policy,
        redactions = SensitiveValueRedactions.empty,
        eventContext = InstallerEventContext(observer, 0L, () => 0L, onObserverFailure)
      )

      // (a) Pre-interrupted thread clears interrupt flag during emission, emits only tracked
      // active tools in manifest order, and restores the interrupt flag in finally.
      val preIntResources = PreparationResources()
      preIntResources.onDownloadStarted(gamma.name)
      preIntResources.onDownloadStarted(beta.name)
      preIntResources.onDownloadStarted(alpha.name)
      preIntResources.onDownloadFinished(beta.name)
      val preIntObserved = Vector.newBuilder[(binstaller.config.ToolName, Boolean)]
      val preIntObserver = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit                                 = ()
        override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
          val _ = preIntObserved += (name -> Thread.currentThread().isInterrupted)
      val preIntContext = runContext(preIntObserver)
      try
        Thread.currentThread().interrupt()
        preIntResources.emitCancelledDownloads(manifestTools, preIntContext)
        assert(Thread.currentThread().isInterrupted)
      finally
        val _ = Thread.interrupted()
      assert(!Thread.currentThread().isInterrupted)
      assert(preIntObserved.result() == Vector(alpha.name -> false, gamma.name -> false))

      // Re-invoking after drain emits nothing further.
      preIntResources.emitCancelledDownloads(manifestTools, preIntContext)
      assert(preIntObserved.result() == Vector(alpha.name -> false, gamma.name -> false))

      // (b) NonFatal exception from an observer (and even from onObserverFailure) on alpha is
      // isolated so beta still receives onDownloadCancelled.
      Vector(false, true).foreach: throwInFailureHandler =>
        val nonFatalResources = PreparationResources()
        nonFatalResources.onDownloadStarted(alpha.name)
        nonFatalResources.onDownloadStarted(beta.name)
        val delivered = Vector.newBuilder[binstaller.config.ToolName]
        val observer  = new InstallerEventObserver:
          def onEvent(event: InstallerEvent): Unit                                 = ()
          override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
            val _ = delivered += name
            if name == alpha.name then throw new IllegalStateException("alpha observer boom")
        val failureHandler: Throwable => Unit =
          if throwInFailureHandler then _ => throw new RuntimeException("failure sink boom")
          else _ => ()
        nonFatalResources.emitCancelledDownloads(
          Vector(alpha, beta),
          runContext(observer, failureHandler)
        )
        assert(delivered.result() == Vector(alpha.name, beta.name))
        assert(!Thread.currentThread().isInterrupted)

      // (c) InterruptedException from emitDownloadCancelled stops emission immediately for
      // remaining tools and restores the thread interrupt flag in finally.
      val interruptResources = PreparationResources()
      interruptResources.onDownloadStarted(alpha.name)
      interruptResources.onDownloadStarted(beta.name)
      interruptResources.onDownloadStarted(gamma.name)
      val interruptedObserved = Vector.newBuilder[binstaller.config.ToolName]
      val interruptObserver   = new InstallerEventObserver:
        def onEvent(event: InstallerEvent): Unit                                 = ()
        override def onDownloadCancelled(name: binstaller.config.ToolName): Unit =
          val _ = interruptedObserved += name
          if name == alpha.name then throw new InterruptedException("observer interrupted")
      try
        assert(!Thread.currentThread().isInterrupted)
        interruptResources.emitCancelledDownloads(manifestTools, runContext(interruptObserver))
        assert(Thread.currentThread().isInterrupted)
      finally
        val _ = Thread.interrupted()
      assert(!Thread.currentThread().isInterrupted)
      assert(interruptedObserved.result() == Vector(alpha.name))

    test(
      "StatefulApplyRunner preserves duplicate state rows for untouched tools and collapses updated tools"
    ):
      val tempRoot  = tempDirectory("core-state-duplicate-preserving")
      val stateFile = "dup.state.json"
      val config    = writeConfig(
        tempRoot,
        multiToolStateYaml(tempRoot, stateFile, Vector("alpha", "beta", "gamma", "delta"))
      )
      val appsDir  = tempRoot.resolve("apps")
      val alphaDir = appsDir.resolve("alpha").toString
      val betaDir  = appsDir.resolve("beta").toString
      val gammaDir = appsDir.resolve("gamma").toString
      val deltaDir = appsDir.resolve("delta").toString

      // Install alpha and gamma cleanly first so both have valid on-disk executables and metadata.
      val bootstrap = statefulService(
        tempRoot,
        FakeBinaryDownloadClient.success("tool-binary".getBytes(StandardCharsets.UTF_8))
      ).apply(
        applyOptions(config).copy(selection = ToolSelection(Vector("alpha", "gamma"), Vector.empty))
      )
      assert(bootstrap.status == InstallerRunStatus.Succeeded)
      val baseState = loadState(tempRoot, stateFile)

      val alphaCompleted = ApplyStateTool(
        name = toolName("alpha"),
        status = ApplyStateToolStatus.Completed,
        installDir = Some(alphaDir),
        message = None,
        download = Some(UrlProvenance.direct("https://example.invalid/alpha"))
      )
      val alphaFailed = ApplyStateTool(
        name = toolName("alpha"),
        status = ApplyStateToolStatus.Failed,
        installDir = None,
        message = Some("stale alpha failure")
      )
      val betaFailed = ApplyStateTool(
        name = toolName("beta"),
        status = ApplyStateToolStatus.Failed,
        installDir = None,
        message = Some("initial beta failure")
      )
      val betaCompleted = ApplyStateTool(
        name = toolName("beta"),
        status = ApplyStateToolStatus.Completed,
        installDir = Some(betaDir),
        message = None,
        download = Some(UrlProvenance.direct("https://example.invalid/beta"))
      )
      val gammaFailed = ApplyStateTool(
        name = toolName("gamma"),
        status = ApplyStateToolStatus.Failed,
        installDir = None,
        message = Some("initial gamma failure")
      )
      val gammaCompleted = ApplyStateTool(
        name = toolName("gamma"),
        status = ApplyStateToolStatus.Completed,
        installDir = Some(gammaDir),
        message = None,
        download = Some(UrlProvenance.direct("https://example.invalid/gamma"))
      )
      val deltaFirst = ApplyStateTool(
        name = toolName("delta"),
        status = ApplyStateToolStatus.Failed,
        installDir = None,
        message = Some("delta first row")
      )
      val deltaSecond = ApplyStateTool(
        name = toolName("delta"),
        status = ApplyStateToolStatus.Completed,
        installDir = Some(deltaDir),
        message = None,
        download = Some(UrlProvenance.direct("https://example.invalid/delta"))
      )

      val seededState = baseState.copy(tools =
        Vector(
          alphaCompleted,
          alphaFailed,
          betaFailed,
          betaCompleted,
          gammaFailed,
          gammaCompleted,
          deltaFirst,
          deltaSecond
        )
      )
      val store = ApplyStateStore.nio(tempRoot)
      store.save(tempRoot.resolve(stateFile), seededState) match
        case Right(())   => ()
        case Left(error) => abort(s"failed to seed duplicate state: $error")

      // Pass 1: select alpha (Completed first -> pre-skip via first row) and gamma (Failed first
      // -> up-to-date on disk -> onVerifiedSkip updates DuplicatePreserving and finish() flushes).
      val noDownloadService = statefulService(
        tempRoot,
        FakeBinaryDownloadClient.failure("must not download verified or state-skipped tools")
      )
      val verifiedSkipResult = noDownloadService.apply(
        applyOptions(config).copy(selection = ToolSelection(Vector("alpha", "gamma"), Vector.empty))
      )
      assert(verifiedSkipResult.status == InstallerRunStatus.Succeeded)
      assert(verifiedSkipResult.skippedTools == 2)
      assert(
        verifiedSkipResult.lines.exists(_.contains("skipped alpha: already completed in state"))
      )
      assert(verifiedSkipResult.lines.exists(_.contains("skipped gamma: already installed")))
      assert(loadState(tempRoot, stateFile).tools == Vector(
        alphaCompleted,
        alphaFailed,
        betaFailed,
        betaCompleted,
        deltaFirst,
        deltaSecond,
        gammaCompleted
      ))

      // Pass 2: select alpha, beta, and gamma while leaving delta unselected. Beta has Failed
      // first and is absent on disk, so it retries and onTerminal collapses both beta rows into a
      // single trailing Completed entry while untouched alpha and unselected delta keep both rows.
      val betaOnlyService = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/beta" -> Right("beta-retried".getBytes(StandardCharsets.UTF_8))
        ))
      )
      val retryResult = betaOnlyService.apply(
        applyOptions(config).copy(selection =
          ToolSelection(Vector("alpha", "beta", "gamma"), Vector.empty)
        )
      )
      assert(retryResult.status == InstallerRunStatus.Succeeded)
      assert(retryResult.skippedTools == 2)
      assert(retryResult.lines.exists(_.contains("skipped alpha: already completed in state")))
      assert(retryResult.lines.exists(_.contains("installed beta")))
      assert(retryResult.lines.exists(_.contains("skipped gamma: already completed in state")))
      assert(Files.readString(appsDir.resolve("beta/bin/beta")) == "beta-retried")
      assert(loadState(tempRoot, stateFile).tools == Vector(
        alphaCompleted,
        alphaFailed,
        deltaFirst,
        deltaSecond,
        gammaCompleted,
        betaCompleted
      ))
