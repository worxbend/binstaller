package binstaller.core

import binstaller.config.SymlinkPrivilege
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import scala.collection.mutable.ListBuffer

/** Version-to-version transition tracking and DownloadProgress version reporting. */
object VersionTransitionTest extends TestSuite with CoreTestSupport:

  private def fourToolMixedYaml(
      tempRoot: Path,
      stateFile: String,
      alphaVersion: String = "1.0.0",
      deltaVersion: String = "1.0.0"
  ): String =
    val appsDir = tempRoot.resolve("apps")
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: mixed-order-profile
       |spec:
       |  policy:
       |    appsDir: "$appsDir"
       |    stateFile: "$stateFile"
       |    continueOnError: true
       |  vars: {}
       |  versions:
       |    alpha: "$alphaVersion"
       |    beta: "1.0.0"
       |    gamma: "1.0.0"
       |    delta: "$deltaVersion"
       |  plan:
       |    - name: alpha
       |      kind: binary-tool
       |      spec:
       |        versionRef: alpha
       |        installDir: "$appsDir/alpha"
       |        createDirectories:
       |          - bin
       |        download:
       |          url: https://example.invalid/alpha-$${version}
       |          filename: alpha
       |        executables:
       |          - path: bin/alpha
       |    - name: beta
       |      kind: binary-tool
       |      spec:
       |        versionRef: beta
       |        installDir: "$appsDir/beta"
       |        createDirectories:
       |          - bin
       |        download:
       |          url: https://example.invalid/beta-$${version}
       |          filename: beta
       |        executables:
       |          - path: bin/beta
       |    - name: gamma
       |      kind: binary-tool
       |      spec:
       |        versionRef: gamma
       |        installDir: "$appsDir/gamma"
       |        createDirectories:
       |          - bin
       |        download:
       |          url: https://example.invalid/gamma-$${version}
       |          filename: gamma
       |        executables:
       |          - path: bin/gamma
       |    - name: delta
       |      kind: binary-tool
       |      spec:
       |        versionRef: delta
       |        installDir: "$appsDir/delta"
       |        createDirectories:
       |          - bin
       |        download:
       |          url: https://example.invalid/delta-$${version}
       |          filename: delta
       |        executables:
       |          - path: bin/delta
       |""".stripMargin

  private def summaryTransitions(observer: RecordingInstallerEventObserver)
      : Vector[VersionTransition] = observer.events.collectFirst:
    case summary: InstallerEvent.Summary => summary.versionTransitions
  .getOrElse(abort(s"expected Summary event in ${observer.events}"))

  val tests: Tests = Tests:
    test("VersionTransition classifies completed outcomes and renders stable labels"):
      val alpha = toolName("alpha")

      val installed   = VersionTransition.forCompleted(alpha, None, "1.0.0")
      val updated     = VersionTransition.forCompleted(alpha, Some("1.0.0"), "2.0.0")
      val reinstalled = VersionTransition.forCompleted(alpha, Some("1.0.0"), "1.0.0")
      val skipped     =
        VersionTransition(alpha, Some("1.0.0"), "1.0.0", VersionTransitionOutcome.Skipped)
      val failed = VersionTransition(alpha, Some("1.0.0"), "2.0.0", VersionTransitionOutcome.Failed)

      assert(installed.outcome == VersionTransitionOutcome.Installed)
      assert(updated.outcome == VersionTransitionOutcome.Updated)
      assert(reinstalled.outcome == VersionTransitionOutcome.Reinstalled)

      assert(VersionTransition.outcomeLabel(VersionTransitionOutcome.Installed) == "installed")
      assert(VersionTransition.outcomeLabel(VersionTransitionOutcome.Updated) == "updated")
      assert(VersionTransition.outcomeLabel(VersionTransitionOutcome.Reinstalled) == "reinstalled")
      assert(VersionTransition.outcomeLabel(VersionTransitionOutcome.Skipped) == "skipped")
      assert(VersionTransition.outcomeLabel(VersionTransitionOutcome.Failed) == "failed")

      assert(VersionTransition.render(installed) == "alpha: none -> 1.0.0 (installed)")
      assert(VersionTransition.render(updated) == "alpha: 1.0.0 -> 2.0.0 (updated)")
      assert(VersionTransition.render(reinstalled) == "alpha: 1.0.0 -> 1.0.0 (reinstalled)")
      assert(VersionTransition.render(skipped) == "alpha: 1.0.0 -> 1.0.0 (skipped)")
      assert(VersionTransition.render(failed) == "alpha: 1.0.0 -> 2.0.0 (failed)")

    test("6-arg DownloadProgress and Summary constructors remain source-compatible with defaults"):
      val progress = InstallerEvent.DownloadProgress(
        toolName("alpha"),
        "https://example.invalid/alpha",
        5L,
        Some(10L),
        DownloadProgressStatus.Advanced,
        Duration.ZERO
      )
      val summary = InstallerEvent.Summary(
        InstallerRunStatus.Succeeded,
        1,
        0,
        0,
        None,
        Duration.ZERO
      )
      val recorded = ListBuffer.empty[BinaryDownloadProgress]
      val adapter  = InstallerEventObserver.fromDownloadProgress(recorded += _)

      adapter.onEvent(InstallerEvent.DownloadProgress(
        toolName("alpha"),
        "https://example.invalid/alpha",
        0L,
        Some(10L),
        DownloadProgressStatus.Started,
        Duration.ZERO,
        Some("1.0.0")
      ))
      adapter.onEvent(progress)
      adapter.onEvent(InstallerEvent.DownloadProgress(
        toolName("alpha"),
        "https://example.invalid/alpha",
        10L,
        Some(10L),
        DownloadProgressStatus.Finished,
        Duration.ZERO,
        Some("1.0.0")
      ))

      assert(progress match
        case event: InstallerEvent.DownloadProgress => event.version.isEmpty
        case _                                      => false)
      assert(summary match
        case event: InstallerEvent.Summary => event.versionTransitions.isEmpty
        case _                             => false)
      assert(recorded.toVector == Vector(
        BinaryDownloadProgress.Started("https://example.invalid/alpha", Some(10L)),
        BinaryDownloadProgress.Advanced("https://example.invalid/alpha", 5L, Some(10L)),
        BinaryDownloadProgress.Finished("https://example.invalid/alpha", 10L, Some(10L))
      ))

    test("DownloadProgress carries concrete, dynamic, and redacted versions"):
      val tempRoot = tempDirectory("transition-progress-versions")

      val pinnedConfig   = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.2.3"))
      val pinnedObserver = RecordingInstallerEventObserver()
      val pinnedService  = statefulService(
        tempRoot,
        ProgressingBinaryDownloadClient("pinned-binary".getBytes(StandardCharsets.UTF_8))
      )
      val pinnedResult = pinnedService.applyWithEvents(applyOptions(pinnedConfig), pinnedObserver)
      val pinnedEvents = pinnedObserver.events.collect:
        case progress: InstallerEvent.DownloadProgress => progress

      assert(pinnedResult.status == InstallerRunStatus.Succeeded)
      assert(pinnedEvents.size == 3)
      assert(pinnedEvents.forall(_.version.contains("1.2.3")))

      val dynamicConfig   = tempRoot.resolve("dynamic.yaml")
      val _               = Files.writeString(dynamicConfig, dynamicLatestYaml(tempRoot))
      val dynamicObserver = RecordingInstallerEventObserver()
      val dynamicService  = statefulService(
        tempRoot,
        ProgressingBinaryDownloadClient("dynamic-binary".getBytes(StandardCharsets.UTF_8))
      )
      val dynamicResult =
        dynamicService.applyWithEvents(applyOptions(dynamicConfig), dynamicObserver)
      val dynamicEvents = dynamicObserver.events.collect:
        case progress: InstallerEvent.DownloadProgress => progress

      assert(dynamicResult.status == InstallerRunStatus.Succeeded)
      assert(dynamicEvents.size == 3)
      assert(dynamicEvents.forall(_.version.contains("dynamic latest-url")))

      val secret     = "super-secret-token"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val installDir = tempRoot.resolve("apps/secret-tool")
      val secretTool = directTool(installDir).copy(
        version = ResolvedVersion.Concrete(s"v1.0-$secret")
      )
      val secretPlan = ResolvedPlan(
        ResolvedPolicy.restricted(tempRoot.resolve("apps").toString),
        Vector(secretTool),
        redactions
      )
      val secretObserver  = RecordingInstallerEventObserver()
      val secretInstaller = DirectBinaryInstaller(
        ProgressingBinaryDownloadClient("secret-binary".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )
      val secretResult = secretInstaller.installPlanWithContext(
        secretPlan,
        ApplyRunContext(
          policy = secretPlan.policy,
          redactions = secretPlan.redactions,
          eventContext = InstallerEventContext.start(secretObserver)
        )
      )
      val secretEvents = secretObserver.events.collect:
        case progress: InstallerEvent.DownloadProgress => progress

      assert(secretResult.status == InstallerRunStatus.Succeeded)
      assert(secretEvents.nonEmpty)
      assert(secretEvents.forall(_.version.contains("v1.0-<redacted>")))
      assert(secretResult.versionTransitions == Vector(
        VersionTransition(
          toolName("alpha"),
          None,
          "v1.0-<redacted>",
          VersionTransitionOutcome.Installed
        )
      ))

    test(
      "transitions track fresh install, upgrade, skip, forced reinstall, corruption reinstall, and failed update"
    ):
      val tempRoot  = tempDirectory("transition-lifecycle")
      val v1Bytes   = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val v2Bytes   = "alpha-v2".getBytes(StandardCharsets.UTF_8)
      val v3Bytes   = "alpha-v3".getBytes(StandardCharsets.UTF_8)
      val downloads = RoutingBinaryDownloadClient(Map(
        "https://example.invalid/alpha-1.0.0" -> Right(v1Bytes),
        "https://example.invalid/alpha-2.0.0" -> Right(v2Bytes),
        "https://example.invalid/alpha-3.0.0" -> Left("network unavailable")
      ))
      val service = statefulService(tempRoot, downloads)

      val v1Config = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0", Some(sha256(v1Bytes))))
      val freshObs = RecordingInstallerEventObserver()
      val freshRes = service.applyWithEvents(applyOptions(v1Config), freshObs)
      val expectedFresh = Vector(
        VersionTransition(toolName("alpha"), None, "1.0.0", VersionTransitionOutcome.Installed)
      )
      assert(freshRes.status == InstallerRunStatus.Succeeded)
      assert(freshRes.versionTransitions == expectedFresh)
      assert(summaryTransitions(freshObs) == expectedFresh)

      val skipObs      = RecordingInstallerEventObserver()
      val skipRes      = service.applyWithEvents(applyOptions(v1Config), skipObs)
      val expectedSkip = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("1.0.0"),
          "1.0.0",
          VersionTransitionOutcome.Skipped
        )
      )
      assert(skipRes.status == InstallerRunStatus.Succeeded)
      assert(skipRes.versionTransitions == expectedSkip)
      assert(summaryTransitions(skipObs) == expectedSkip)

      val v2Config = tempRoot.resolve("v2.yaml")
      val _        = Files.writeString(
        v2Config,
        pinnedToolYaml(tempRoot, "2.0.0", Some(sha256(v2Bytes)))
      )
      val upgradeObs      = RecordingInstallerEventObserver()
      val upgradeRes      = service.applyWithEvents(applyOptions(v2Config), upgradeObs)
      val expectedUpgrade = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("1.0.0"),
          "2.0.0",
          VersionTransitionOutcome.Updated
        )
      )
      assert(upgradeRes.status == InstallerRunStatus.Succeeded)
      assert(upgradeRes.versionTransitions == expectedUpgrade)
      assert(summaryTransitions(upgradeObs) == expectedUpgrade)

      val forcedObs = RecordingInstallerEventObserver()
      val forcedRes = service.applyWithEvents(
        applyOptions(v2Config).copy(forceInstalled = ForceInstalled.Enabled),
        forcedObs
      )
      val expectedReinstalled = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("2.0.0"),
          "2.0.0",
          VersionTransitionOutcome.Reinstalled
        )
      )
      assert(forcedRes.status == InstallerRunStatus.Succeeded)
      assert(forcedRes.versionTransitions == expectedReinstalled)
      assert(summaryTransitions(forcedObs) == expectedReinstalled)

      val _          = Files.writeString(tempRoot.resolve("apps/alpha/bin/alpha"), "corrupted")
      val corruptObs = RecordingInstallerEventObserver()
      val corruptRes = service.applyWithEvents(applyOptions(v2Config), corruptObs)
      assert(corruptRes.status == InstallerRunStatus.Succeeded)
      assert(corruptRes.versionTransitions == expectedReinstalled)
      assert(summaryTransitions(corruptObs) == expectedReinstalled)

      val v3Config = tempRoot.resolve("v3.yaml")
      val _        = Files.writeString(
        v3Config,
        pinnedToolYaml(tempRoot, "3.0.0", Some(sha256(v3Bytes)))
      )
      val failObs      = RecordingInstallerEventObserver()
      val failRes      = service.applyWithEvents(applyOptions(v3Config), failObs)
      val expectedFail = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("2.0.0"),
          "3.0.0",
          VersionTransitionOutcome.Failed
        )
      )
      assert(failRes.status == InstallerRunStatus.Failed)
      assert(failRes.versionTransitions == expectedFail)
      assert(summaryTransitions(failObs) == expectedFail)

    test("post-download dynamic skip records Skipped transition with dynamic version"):
      val tempRoot = tempDirectory("transition-dynamic-skip")
      val bytes    = "dynamic-v1".getBytes(StandardCharsets.UTF_8)
      val config   = writeConfig(tempRoot, dynamicLatestYaml(tempRoot))
      val service  = statefulService(tempRoot, FakeBinaryDownloadClient.success(bytes))

      val firstObs = RecordingInstallerEventObserver()
      val firstRes = service.applyWithEvents(applyOptions(config), firstObs)
      assert(firstRes.versionTransitions == Vector(
        VersionTransition(
          toolName("beta"),
          None,
          "dynamic latest-url",
          VersionTransitionOutcome.Installed
        )
      ))

      val secondObs = RecordingInstallerEventObserver()
      val secondRes = service.applyWithEvents(applyOptions(config), secondObs)
      val expected  = Vector(
        VersionTransition(
          toolName("beta"),
          Some("dynamic latest-url"),
          "dynamic latest-url",
          VersionTransitionOutcome.Skipped
        )
      )
      assert(secondRes.status == InstallerRunStatus.Succeeded)
      assert(secondRes.versionTransitions == expected)
      assert(summaryTransitions(secondObs) == expected)

    test("previousVersion is captured before replacing even when post-replace symlinks fail"):
      val tempRoot   = tempDirectory("transition-post-replace-fail")
      val appsDir    = tempRoot.resolve("apps")
      val installDir = appsDir.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-bin".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )
      val policy = ResolvedPolicy.restricted(appsDir.toString)

      val v1Plan   = ResolvedPlan(policy, Vector(directTool(installDir)))
      val v1Result = installer.installPlanWithContext(
        v1Plan,
        ApplyRunContext(policy = v1Plan.policy, redactions = v1Plan.redactions)
      )
      assert(v1Result.status == InstallerRunStatus.Succeeded)

      // Stage a relative symlink path colliding with an existing directory inside installDir so
      // replacement succeeds first and SymlinkInstaller fails at the post-replace filesystem step.
      val v2Tool = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink("blocker", "bin/alpha", SymlinkPrivilege.User))
      ).copy(
        version = ResolvedVersion.Concrete("2.0.0"),
        createDirectories = Vector("bin", "blocker")
      )

      val v2Plan   = ResolvedPlan(policy, Vector(v2Tool))
      val v2Result = installer.installPlanWithContext(
        v2Plan,
        ApplyRunContext(policy = v2Plan.policy, redactions = v2Plan.redactions)
      )

      assert(v2Result.status == InstallerRunStatus.Failed)
      assert(
        v2Result.lines.exists(_.contains("symlink path must not overwrite declared directory"))
      )
      assert(NioInstalledMetadataStore.readVersion(installDir).contains("2.0.0"))
      assert(v2Result.versionTransitions == Vector(
        VersionTransition(
          toolName("alpha"),
          Some("1.0.0"),
          "2.0.0",
          VersionTransitionOutcome.Failed
        )
      ))

    test(
      "manifest ordering is preserved when mixing state-skipped, metadata-skipped, installed, and failed tools"
    ):
      val tempRoot  = tempDirectory("transition-manifest-order")
      val stateFile = "mixed.state.json"
      val initial   = writeConfig(tempRoot, fourToolMixedYaml(tempRoot, stateFile))
      val service   = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha-1.0.0" -> Right("alpha".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta-1.0.0"  -> Right("beta".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/gamma-1.0.0" -> Right("gamma".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/delta-1.0.0" -> Right("delta".getBytes(StandardCharsets.UTF_8))
        ))
      )

      val firstRes = service.apply(applyOptions(initial))
      assert(firstRes.status == InstallerRunStatus.Succeeded)
      assert(firstRes.versionTransitions.map(_.toolName.value) ==
        Vector("alpha", "beta", "gamma", "delta"))

      // Keep beta completed in state; remove gamma from state so DirectBinaryInstaller skips it
      // via on-disk metadata; corrupt alpha so it reinstalls; remove delta's binary and fail its
      // download so it fails.
      val stateStore = ApplyStateStore.nio(tempRoot)
      val savedState = loadState(tempRoot, stateFile)
      val trimmed    = savedState.copy(tools = savedState.tools.filterNot(_.name.value == "gamma"))
      stateStore.save(tempRoot.resolve(stateFile), trimmed) match
        case Left(error) => abort(s"failed to update state: $error")
        case Right(())   => ()
      val _ = Files.writeString(tempRoot.resolve("apps/alpha/bin/alpha"), "corrupted-alpha")
      Files.delete(tempRoot.resolve("apps/delta/bin/delta"))

      val mixedService = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha-1.0.0" ->
            Right("alpha-fresh".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/beta-1.0.0"  -> Right("beta".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/gamma-1.0.0" -> Right("gamma".getBytes(StandardCharsets.UTF_8)),
          "https://example.invalid/delta-1.0.0" -> Left("delta download failed")
        ))
      )
      val observer = RecordingInstallerEventObserver()
      val mixedRes = mixedService.applyWithEvents(applyOptions(initial), observer)
      val expected = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("1.0.0"),
          "1.0.0",
          VersionTransitionOutcome.Reinstalled
        ),
        VersionTransition(
          toolName("beta"),
          Some("1.0.0"),
          "1.0.0",
          VersionTransitionOutcome.Skipped
        ),
        VersionTransition(
          toolName("gamma"),
          Some("1.0.0"),
          "1.0.0",
          VersionTransitionOutcome.Skipped
        ),
        VersionTransition(
          toolName("delta"),
          Some("1.0.0"),
          "1.0.0",
          VersionTransitionOutcome.Failed
        )
      )

      assert(mixedRes.status == InstallerRunStatus.Failed)
      assert(observer.events.exists:
        case InstallerEvent.ToolSkipped(named("beta"), "already completed in state", Some(_), _) =>
          true
        case _ => false)
      assert(observer.events.exists:
        case InstallerEvent.ToolSkipped(named("gamma"), reason, Some(_), _) =>
          reason.startsWith("already installed")
        case _ => false)
      assert(mixedRes.versionTransitions == expected)
      assert(summaryTransitions(observer) == expected)

    test("continueOnError false omits unexecuted tools from versionTransitions"):
      val tempRoot = tempDirectory("transition-stop-on-error")
      val config   = writeConfig(
        tempRoot,
        twoToolYaml(tempRoot, "stop-transitions.state.json", continueOnError = false)
      )
      val service = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha" -> Left("network unavailable"),
          "https://example.invalid/beta"  -> Right("beta".getBytes(StandardCharsets.UTF_8))
        ))
      )
      val observer = RecordingInstallerEventObserver()

      val result   = service.applyWithEvents(applyOptions(config), observer)
      val expected = Vector(
        VersionTransition(toolName("alpha"), None, "1.0.0", VersionTransitionOutcome.Failed)
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.versionTransitions == expected)
      assert(summaryTransitions(observer) == expected)

    test("previousVersion read from .binstaller-version redacts sensitive secrets"):
      val tempRoot   = tempDirectory("transition-redact-prev")
      val appsDir    = tempRoot.resolve("apps")
      val installDir = appsDir.resolve("alpha")
      val secret     = "prev-secret-token"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val policy     = ResolvedPolicy.restricted(appsDir.toString)
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("alpha-v2".getBytes(StandardCharsets.UTF_8)),
        InstallFileSystem.nio
      )

      // Seed an existing install whose .binstaller-version embeds a sensitive token.
      Files.createDirectories(installDir.resolve("bin"))
      Files.writeString(installDir.resolve("bin/alpha"), "alpha-v1")
      Files.writeString(
        installDir.resolve(InstalledMetadata.versionFileName),
        s"v0.9-$secret\n"
      )

      val upgradeTool = directTool(installDir).copy(version = ResolvedVersion.Concrete("2.0.0"))
      val observer    = RecordingInstallerEventObserver()
      val upgradePlan = ResolvedPlan(policy, Vector(upgradeTool), redactions)
      val result      = installer.installPlanWithContext(
        upgradePlan,
        ApplyRunContext(
          policy = upgradePlan.policy,
          redactions = upgradePlan.redactions,
          eventContext = InstallerEventContext.start(observer)
        )
      )
      val expected = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("v0.9-<redacted>"),
          "2.0.0",
          VersionTransitionOutcome.Updated
        )
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.versionTransitions == expected)
      assert(!result.lines.mkString("\n").contains(secret))

    test(
      "legacy state-skip without metadata, dynamic byte change, and version downgrade transitions"
    ):
      val tempRoot = tempDirectory("transition-edge-cases")
      val v1Bytes  = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val v2Bytes  = "alpha-v2".getBytes(StandardCharsets.UTF_8)
      val service  = statefulService(
        tempRoot,
        RoutingBinaryDownloadClient(Map(
          "https://example.invalid/alpha-1.0.0" -> Right(v1Bytes),
          "https://example.invalid/alpha-2.0.0" -> Right(v2Bytes)
        ))
      )

      // 1) Legacy state-skipped tool without .binstaller-version emits none -> version (skipped).
      val stateConfig = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("legacy-transition.state.json"))
      )
      assert(service.apply(applyOptions(stateConfig)).status == InstallerRunStatus.Succeeded)
      val alphaDir = tempRoot.resolve("apps/alpha")
      Files.delete(alphaDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(alphaDir.resolve(InstalledMetadata.checksumFileName))
      val legacyObs      = RecordingInstallerEventObserver()
      val legacyRes      = service.applyWithEvents(applyOptions(stateConfig), legacyObs)
      val expectedLegacy = Vector(
        VersionTransition(toolName("alpha"), None, "1.0.0", VersionTransitionOutcome.Skipped)
      )
      assert(legacyRes.status == InstallerRunStatus.Succeeded)
      assert(legacyRes.versionTransitions == expectedLegacy)
      assert(summaryTransitions(legacyObs) == expectedLegacy)
      assert(VersionTransition.render(expectedLegacy.head) == "alpha: none -> 1.0.0 (skipped)")

      // 2) Version downgrade (2.0.0 -> 1.0.0) classifies as Updated.
      val v2Config = tempRoot.resolve("v2-downgrade.yaml")
      Files.writeString(v2Config, pinnedToolYaml(tempRoot, "2.0.0"))
      assert(service.apply(applyOptions(v2Config)).status == InstallerRunStatus.Succeeded)
      val v1Config = tempRoot.resolve("v1-downgrade.yaml")
      Files.writeString(v1Config, pinnedToolYaml(tempRoot, "1.0.0"))
      val downgradeObs      = RecordingInstallerEventObserver()
      val downgradeRes      = service.applyWithEvents(applyOptions(v1Config), downgradeObs)
      val expectedDowngrade = Vector(
        VersionTransition(
          toolName("alpha"),
          Some("2.0.0"),
          "1.0.0",
          VersionTransitionOutcome.Updated
        )
      )
      assert(downgradeRes.status == InstallerRunStatus.Succeeded)
      assert(downgradeRes.versionTransitions == expectedDowngrade)
      assert(summaryTransitions(downgradeObs) == expectedDowngrade)
      assert(VersionTransition.render(expectedDowngrade.head) == "alpha: 2.0.0 -> 1.0.0 (updated)")

      // 3) Dynamic latest-url tool whose bytes change produces Reinstalled.
      var dynPayload = "dynamic-v1".getBytes(StandardCharsets.UTF_8)
      val dynService = statefulService(
        tempRoot,
        new BytesBinaryDownloadClient:
          protected def bytesFor(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadResult] =
            Right(BinaryDownloadResult(dynPayload, UrlProvenance.direct(url)))
      )
      val dynConfig = tempRoot.resolve("dyn-change.yaml")
      Files.writeString(dynConfig, dynamicLatestYaml(tempRoot))
      assert(dynService.apply(applyOptions(dynConfig)).status == InstallerRunStatus.Succeeded)
      dynPayload = "dynamic-v2".getBytes(StandardCharsets.UTF_8)
      val dynObs      = RecordingInstallerEventObserver()
      val dynRes      = dynService.applyWithEvents(applyOptions(dynConfig), dynObs)
      val expectedDyn = Vector(
        VersionTransition(
          toolName("beta"),
          Some("dynamic latest-url"),
          "dynamic latest-url",
          VersionTransitionOutcome.Reinstalled
        )
      )
      assert(dynRes.status == InstallerRunStatus.Succeeded)
      assert(dynRes.versionTransitions == expectedDyn)
      assert(summaryTransitions(dynObs) == expectedDyn)
      assert(
        VersionTransition.render(expectedDyn.head) ==
          "beta: dynamic latest-url -> dynamic latest-url (reinstalled)"
      )

    test("VersionTransition.render scrubs ANSI escape sequences and embedded newlines"):
      val dirty = VersionTransition(
        toolName("alpha"),
        Some("1.0\u001b[31m\nfake"),
        "2.0\u202e\tline2",
        VersionTransitionOutcome.Updated
      )
      val rendered = VersionTransition.render(dirty)
      assert(!rendered.contains("\u001b"))
      assert(!rendered.contains("\n"))
      assert(!rendered.contains("\u202e"))
      assert(rendered == "alpha: 1.0?[31m fake -> 2.0? line2 (updated)")
