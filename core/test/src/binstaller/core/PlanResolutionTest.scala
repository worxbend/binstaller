package binstaller.core

import binstaller.config.ConfigModule
import binstaller.config.ArchiveType
import binstaller.config.ValidationError
import utest.*

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** Turning a manifest into a `ResolvedPlan`: variables, versions, policy and path validation. */
object PlanResolutionTest extends TestSuite with CoreTestSupport:

  /** A plan-only service over an in-memory manifest; version requests answer from `responses`. */
  private def selectionService(
      yaml: String,
      responses: Map[String, Either[HttpTextError, HttpTextResponse]]
  ): BinaryInstallerService = testResolvingService(
    httpTextClient = RoutingHttpTextClient(responses),
    installer = DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
    resolutionOptions = testResolutionOptions,
    profileSource = ProfileSource.yamlText(yaml)
  )

  private def selectingOnly(names: String*): InstallerOptions =
    applyOptions(Path.of("/nonexistent/never-read.yaml"))
      .copy(selection = ToolSelection(names.toVector, Vector.empty))

  private def selectingSkip(names: String*): InstallerOptions =
    applyOptions(Path.of("/nonexistent/never-read.yaml"))
      .copy(selection = ToolSelection(Vector.empty, names.toVector))

  /** Apply options for the manifest at `config`, narrowed to the `--only` names. */
  private def onlyIn(config: Path, names: String*): InstallerOptions =
    applyOptions(config).copy(selection = ToolSelection(names.toVector, Vector.empty))

  /** An HTTP client that answers nothing and records every URL asked of it. */
  private final class RecordingHttpTextClient extends HttpTextClient:
    val requestedUrls: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue[String]()

    def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
      requestedUrls.add(url)
      Left(HttpTextError(url, "no request is expected in this test"))

  private val linuxVersionUrl = "https://example.invalid/linux-version"

  private val linuxVersionResponse: Map[String, Either[HttpTextError, HttpTextResponse]] =
    Map(linuxVersionUrl -> Right(HttpTextResponse("1.0.0", UrlProvenance.direct(linuxVersionUrl))))

  /** A plan entry no test host matches, to push the entries after it down the manifest. */
  private val darwinOnlyEntry: String = """    - name: darwin-only
                                          |      kind: binary-tool
                                          |      when:
                                          |        os:
                                          |          family: darwin
                                          |      spec:
                                          |        versionRef: alpha
                                          |        installDir: "${appsDir}/darwin-only"
                                          |        download:
                                          |          url: https://example.invalid/darwin-only
                                          |          filename: darwin-only
                                          |        executables:
                                          |          - path: bin/darwin-only
                                          |""".stripMargin

  val tests: Tests = Tests:
    test("pinned versions interpolate into URLs and paths"):
      val plan = resolve(validPinnedYaml)

      val tool = onlyTool(plan)
      assert(tool.installDir == "/home/test/.apps/alpha-1.2.3")
      assert(tool.download.url == "https://example.invalid/alpha-1.2.3-x86_64.tar.gz")
      assert(tool.download.archive.exists(_.files.head.from == "alpha-1.2.3/alpha"))
      assert(tool.symlinks.head.target == "/home/test/.apps/alpha-1.2.3/bin/alpha")

    test("kubectl stable text resolves through a fake HTTP client"):
      val plan = resolve(kubectlResolverYaml, FakeHttpTextClient("v1.33.0"))

      val tool = onlyTool(plan)
      assert(ResolvedVersion.render(tool.version) == "v1.33.0")
      assert(tool.download.url == "https://dl.k8s.io/release/v1.33.0/bin/linux/amd64/kubectl")

    test("host selectors exclude non-matching tools before version resolution"):
      val requestedUrls = ConcurrentLinkedQueue[String]()
      val client        = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          requestedUrls.add(url)
          Right(HttpTextResponse("1.0.0", UrlProvenance.direct(url)))

      val profile = ConfigModule.loadString(hostSelectedYaml) match
        case Right(value) => value
        case Left(error)  => abort(s"expected valid config, got $error")
      val options = ResolutionOptions(
        Map("HOME" -> "/home/test"),
        SensitiveValueRedactions.empty,
        HostPlatform("linux", "amd64")
      )
      val plan = PlanResolver.resolve(profile, options, client) match
        case Right(value) => value
        case Left(error)  => abort(s"expected resolved plan, got $error")

      assert(plan.tools.map(_.name.value) == Vector("linux-tool"))
      assert(requestedUrls.asScala.toVector == Vector("https://example.invalid/linux-version"))

    test("--only does not resolve the version source of a deselected tool"):
      val service = selectionService(lockYaml(tempDirectory("core-only-first")), Map.empty)

      val result = service.plan(selectingOnly("alpha"))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.contains("tools: 1"))

    test("--skip does not resolve the version source of the skipped tool"):
      val service = selectionService(lockYaml(tempDirectory("core-skip-first")), Map.empty)

      val result = service.plan(selectingSkip("beta"))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.contains("tools: 2"))

    test("--skip accepts a spec.plan name that its host selector already excludes"):
      val result = selectionService(hostSelectedYaml, linuxVersionResponse)
        .plan(selectingSkip("darwin-tool"))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.contains("tools: 1"))

    test("--only reports a host-excluded tool as excluded for this host, not as unknown"):
      val result = selectionService(hostSelectedYaml, linuxVersionResponse)
        .plan(selectingOnly("darwin-tool"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines == Vector(
        "selection: tool 'darwin-tool' is excluded for this host (linux/amd64) by its when selector"
      ))

    test("an unknown --only name fails before any tool is resolved"):
      val service = selectionService(lockYaml(tempDirectory("core-unknown-first")), Map.empty)

      val result = service.plan(selectingOnly("alpha", "nope"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines == Vector("selection: unknown tool 'nope'"))

    test("manifest fingerprint includes every supported host selector field"):
      val original  = ConfigModule.loadString(hostSelectedYaml).toOption.get
      val osChanged = ConfigModule.loadString(
        hostSelectedYaml.replace("family: linux", "family: darwin")
      ).toOption.get
      val architectureChanged = ConfigModule.loadString(
        hostSelectedYaml.replace("architecture: x86_64", "architecture: arm64")
      ).toOption.get

      assert(ManifestFingerprint.profile(original) != ManifestFingerprint.profile(osChanged))
      assert(ManifestFingerprint.profile(original) !=
        ManifestFingerprint.profile(architectureChanged))

    test("dynamic latest-url remains dynamic without a concrete version"):
      val plan = resolve(dynamicLatestUrlYaml)

      val tool = onlyTool(plan)
      assert(tool.version == ResolvedVersion.DynamicLatestUrl(Some("upstream latest endpoint")))
      assert(ResolvedVersion.render(tool.version) == "dynamic latest-url")
      assert(tool.download.url == "https://example.invalid/latest/download/beta")

    test("strict policy rejects dynamic versions and missing checksums"):
      val errors = resolveErrors(strictPolicyYaml())

      assert(errors.exists(error =>
        error.path == "spec.versions.alpha.dynamic.type" &&
          error.message.contains("strict-policy[dynamic-latest-url]") &&
          error.message.contains("suggestion[dynamic-latest-url]")
      ))
      assert(errors.exists(error =>
        error.path == "spec.plan[0].spec.download.checksum" &&
          error.message.contains("strict-policy[missing-checksum]") &&
          error.message.contains("suggestion[missing-checksum]")
      ))

    test("a dynamic-version rejection names the policy setting that caused it"):
      val strictDefault     = resolveErrors(strictPolicyYaml())
      val developerOverride = resolveErrors(
        strictPolicyYaml("allowDynamicLatestUrls: false").replace("mode: strict", "mode: developer")
      )

      assert(strictDefault.exists(error =>
        error.path == "spec.versions.alpha.dynamic.type" &&
          error.message.contains("are rejected by policy.mode=strict;")
      ))
      assert(developerOverride.exists(error =>
        error.path == "spec.versions.alpha.dynamic.type" &&
          error.message.contains("are rejected by spec.policy.allowDynamicLatestUrls: false;")
      ))
      assert(!developerOverride.exists(_.message.contains("policy.mode=strict")))

    test("strict policy permits risky behavior only through explicit overrides"):
      val plan = resolve(strictPolicyYaml(
        """allowDynamicLatestUrls: true
          |    allowMissingChecksums: true""".stripMargin
      ))

      val tool = onlyTool(plan)
      assert(plan.policy.mode == binstaller.config.PolicyMode.Strict)
      assert(plan.policy.allowDynamicLatestUrls == PolicyAllowance.Allowed)
      assert(plan.policy.allowMissingChecksums == PolicyAllowance.Allowed)
      assert(tool.download.archive.exists(_.original.archiveType == ArchiveType.TarXz))

    test("strict policy rejects latest download URLs with a query or fragment"):
      val queryErrors = resolveErrors(strictPolicyYaml().replace(
        "https://example.invalid/latest/download/alpha.tar.xz",
        "https://example.invalid/latest?file=alpha.tar.xz"
      ))
      val fragmentErrors = resolveErrors(strictPolicyYaml().replace(
        "https://example.invalid/latest/download/alpha.tar.xz",
        "https://example.invalid/latest#alpha"
      ))

      assert(queryErrors.exists(error =>
        error.path == "spec.plan[0].spec.download.url" &&
          error.message.contains("strict-policy[dynamic-latest-url]")
      ))
      assert(fragmentErrors.exists(error =>
        error.path == "spec.plan[0].spec.download.url" &&
          error.message.contains("strict-policy[dynamic-latest-url]")
      ))

    test("unresolved variables and missing version values produce validation-style errors"):
      val errors = resolveErrors(invalidVariablesYaml)

      assert(errors.exists(errorAt("spec.plan[0].spec.installDir")))
      assert(errors.exists(errorAt("spec.plan[1].spec.download.url")))
      assert(errors.exists(_.message.contains("unresolved variable 'MISSING'")))
      assert(errors.exists(_.message.contains("no concrete version is available")))

    test(
      "a version endpoint that answers with nothing is reported once, not per field that uses it"
    ):
      // FakeHttpTextClient("") answers the version request with an empty body.
      val errors = resolveErrors(kubectlResolverYaml)

      assert(errors.map(_.path) == Vector("spec.versions.kubectl.resolver.url"))

    test("a failed version request is reported once, without an echo that the version is empty"):
      val unreachable = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          Left(HttpTextError(url, "connection refused"))
      val profile = ConfigModule.loadString(kubectlResolverYaml) match
        case Right(value) => value
        case Left(error)  => abort(s"expected valid config, got $error")

      val errors = PlanResolver.resolve(profile, testResolutionOptions, unreachable) match
        case Left(ResolvePlanError.ValidationFailed(found)) => found
        case Right(plan) => abort(s"expected resolution errors, got $plan")

      assert(errors.map(_.message) == Vector("http-text resolver failed: connection refused"))

    test("a failing download.filename is reported once, not once per resolver"):
      // `filename` is resolved inside the download block; nothing above it may resolve it a
      // second time, or every filename problem reaches the user twice.
      val errors = resolveErrors(invalidVariablesYaml.replace(
        "          filename: alpha",
        """          filename: "${MISSING}""""
      ))

      assert(errors.count(errorAt("spec.plan[0].spec.download.filename")) == 1)

    test("a spec.vars value that expands to another template is rejected, not left literal"):
      val errors = resolveErrors(
        validPinnedYaml
          .replace(
            "    linuxArch: x86_64",
            "    linuxArch: x86_64\n    root: \"${HOME}/opt\"\n    apps: \"${root}/apps\""
          )
          .replace("appsDir: \"${HOME}/.apps\"", "appsDir: \"${apps}\"")
      )

      assert(errors.exists(errorAt("spec.vars.apps")))

    test("a placeholder whose name the interpolator cannot match is rejected, not left literal"):
      val errors = resolveErrors(
        validPinnedYaml.replace("${appsDir}/alpha-${version}", "${appsDir}/alpha-${linux-arch}")
      )

      assert(errors.exists: error =>
        error.path == "spec.plan[0].spec.installDir" && error.message.contains("${linux-arch}"))

    test("a tilde-prefixed appsDir is rejected instead of resolving under the working directory"):
      val errors = resolveErrors(
        validPinnedYaml.replace("appsDir: \"${HOME}/.apps\"", "appsDir: \"~/.apps\"")
      )

      assert(errors.exists: error =>
        error.path == "spec.policy.appsDir" && error.message.contains("must not start with '~'"))

    test("a relative sudo symlink path is rejected at plan time"):
      val errors = resolveErrors(
        validPinnedYaml.replace(
          "          - path: bin/a\n",
          "          - path: bin/a\n            sudo: true\n"
        )
      )

      assert(errors.exists: error =>
        error.path == "spec.plan[0].spec.symlinks[0].path" &&
          error.message == "sudo symlink path must be absolute")

    test("a symlink whose path is its own target is rejected at plan time"):
      val errors = resolveErrors(
        validPinnedYaml.replace("          - path: bin/a\n", "          - path: bin/alpha\n")
      )

      assert(errors == Vector(ValidationError(
        "spec.plan[0].spec.symlinks[0].path",
        "symlink path must not equal its target"
      )))

    test("a resolved version carrying a line break is rejected before it reaches plan output"):
      val profile = ConfigModule.loadString(kubectlResolverYaml) match
        case Right(value) => value
        case Left(error)  => abort(s"expected valid config, got $error")
      val forgedVersion = "v1.33.0\n   checksum: sha256 forged (configured in manifest)"

      val result =
        PlanResolver.resolve(profile, testResolutionOptions, FakeHttpTextClient(forgedVersion))

      result match
        case Left(ResolvePlanError.ValidationFailed(errors)) => assert(errors.exists: error =>
            error.path == "spec.versions.kubectl.resolver.url" &&
              error.message.contains("control characters"))
        case other => abort(s"expected resolution errors, got $other")

    test("display scrubs C1 control characters and lock inspection errors are scrubbed"):
      val hostile = "bad\u001b[2Jheader\u009b2K"

      val lockLines = LockCommandError.renderLines(
        LockCommandError.InspectionFailed(binstaller.config.ToolName.trusted("alpha"), hostile)
      )

      assert(RenderSafety.display(hostile) == "bad?[2Jheader?2K")
      assert(lockLines == Vector("lock inspection failed for tool 'alpha': bad?[2Jheader?2K"))

    test("a plan renders from an in-memory manifest, without touching the filesystem"):
      // The manifest source is a boundary like every other. A configPath that does not exist
      // proves the use case never reaches the disk to find one.
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        resolutionOptions = testResolutionOptions,
        profileSource = ProfileSource.yamlText(shellSyntaxYaml)
      )

      val result = service.plan(applyOptions(Path.of("/nonexistent/never-read.yaml")))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.exists(_.contains("alpha")))

    test("apply parallelism cannot be constructed below 1"):
      assert(ApplyParallelism.fromInt(0) == Left(ApplyParallelismError.NotPositive(0)))
      assert(ApplyParallelism.fromInt(-3) == Left(ApplyParallelismError.NotPositive(-3)))
      assert(ApplyParallelism.fromInt(1).map(_.value) == Right(1))

    test("shell command substitution is text and is never executed"):
      val plan = resolve(shellSyntaxYaml)

      val tool = onlyTool(plan)
      assert(tool.installDir == "/home/test/.apps/$(echo should-not-run)")
      assert(tool.download.url == "https://example.invalid/alpha")

    test("non-https version and download URLs fail resolution"):
      val errors = resolveErrors(insecureUrlYaml)

      assert(errors.exists(error =>
        error.path == "spec.versions.alpha.resolver.url" &&
          error.message.contains("URL must use https")
      ))
      assert(errors.exists(error =>
        error.path == "spec.plan[0].spec.download.url" &&
          error.message.contains("URL must use https")
      ))

    test("HTTPS URL validation is case-insensitive and blocks local network targets"):
      assert(HttpsUrl.fromString("HTTPS://example.com/tool").isRight)
      assert(HttpsUrl.fromString("https://localhost/tool").isLeft)
      assert(HttpsUrl.fromString("https://127.0.0.1/tool").isLeft)
      assert(HttpsUrl.fromString("https://169.254.169.254/latest/meta-data").isLeft)
      assert(HttpsUrl.fromString("https://[::1]/tool").isLeft)

    test("runtime interpolation exposes only a non-secret environment allowlist"):
      assert(RuntimeTemplateEnvironment.allowed.contains("HOME"))
      assert(!RuntimeTemplateEnvironment.allowed.contains("AWS_SECRET_ACCESS_KEY"))
      assert(!RuntimeTemplateEnvironment.allowed.contains("GITHUB_TOKEN"))

    test("install directories must stay inside appsDir and not overlap"):
      val errors = resolveErrors(unsafeInstallDirYaml)

      assert(errors.exists(error =>
        error.path == "spec.plan[0].spec.installDir" &&
          error.message.contains("inside spec.policy.appsDir")
      ))
      assert(errors.exists(error =>
        error.path == "spec.plan[2].spec.installDir" &&
          error.message.contains("nested inside tool 'beta'")
      ))

    test("install directory errors keep the manifest index after a host-excluded entry"):
      val errors =
        resolveErrors(unsafeInstallDirYaml.replace("  plan:\n", s"  plan:\n$darwinOnlyEntry"))

      assert(errors.exists(error =>
        error.path == "spec.plan[1].spec.installDir" &&
          error.message.contains("inside spec.policy.appsDir")
      ))
      assert(errors.exists(error =>
        error.path == "spec.plan[3].spec.installDir" &&
          error.message.contains("nested inside tool 'beta'")
      ))
      assert(!errors.exists(errorAt("spec.plan[0].spec.installDir")))
      assert(!errors.exists(errorAt("spec.plan[2].spec.installDir")))

    test("--only refuses to install into the installDir of a deselected tool"):
      val tempRoot = tempDirectory("core-only-same-install-dir")
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      val first    = writeConfig(tempRoot, twoToolYaml(tempRoot, "first.state.json"))
      assert(service.apply(onlyIn(first, "alpha")).status == InstallerRunStatus.Succeeded)
      val shared = writeConfig(
        tempRoot,
        twoToolYaml(tempRoot, "second.state.json").replace("/apps/beta\"", "/apps/alpha\"")
      )

      val result = service.apply(onlyIn(shared, "beta"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.contains(
        "spec.plan[1].spec.installDir: installDir must not be nested inside tool 'alpha' installDir"
      ))
      assert(Files.isRegularFile(tempRoot.resolve("apps/alpha/bin/alpha")))

    test("--only refuses an installDir that contains the installDir of a deselected tool"):
      val tempRoot = tempDirectory("core-only-parent-install-dir")
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)
      val nested   = twoToolYaml(tempRoot, "first.state.json")
        .replace("/apps/alpha\"", "/apps/suite/alpha\"")
      val first = writeConfig(tempRoot, nested)
      assert(service.apply(onlyIn(first, "alpha")).status == InstallerRunStatus.Succeeded)
      val parent = writeConfig(
        tempRoot,
        nested.replace("first.state.json", "second.state.json")
          .replace("/apps/beta\"", "/apps/suite\"")
      )

      val result = service.apply(onlyIn(parent, "beta"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.contains(
        "spec.plan[1].spec.installDir: installDir must not contain the installDir of tool 'alpha'"
      ))
      assert(Files.isRegularFile(tempRoot.resolve("apps/suite/alpha/bin/alpha")))

    test("a deselected tool's pinned version places its installDir for the overlap check"):
      val tempRoot = tempDirectory("core-only-pinned-install-dir")
      val config   = writeConfig(
        tempRoot,
        twoToolYaml(tempRoot, "pinned.state.json")
          .replace("/apps/alpha\"", "/apps/shared-1.0.0\"")
          .replace("/apps/beta\"", "/apps/shared-${version}\"")
      )
      val service = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.plan(onlyIn(config, "alpha"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.contains(
        "spec.plan[0].spec.installDir: installDir must not be nested inside tool 'beta' installDir"
      ))

    test("a deselected tool with a resolver version is compared without a request"):
      val tempRoot = tempDirectory("core-only-resolver-install-dir")
      val client   = RecordingHttpTextClient()
      val service  = testResolvingService(
        httpTextClient = client,
        installer =
          DirectBinaryInstaller(RoutingBinaryDownloadClient.success, InstallFileSystem.nio),
        resolutionOptions = testResolutionOptions,
        profileSource =
          ProfileSource.yamlText(lockYaml(tempRoot).replace("/apps/beta\"", "/apps/alpha\""))
      )

      val result = service.plan(selectingOnly("alpha"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.contains(
        "spec.plan[0].spec.installDir: installDir must not be nested inside tool 'beta' installDir"
      ))
      assert(client.requestedUrls.isEmpty)

    test("overlaps and errors among deselected tools do not fail the run"):
      val tempRoot                        = tempDirectory("core-only-bystanders")
      val yaml                            = lockYaml(tempRoot)
      def planOnlyAlpha(manifest: String) = selectionService(manifest, Map.empty)
        .plan(selectingOnly("alpha"))

      val sharedByBystanders = planOnlyAlpha(yaml.replace("/apps/gamma\"", "/apps/beta\""))
      val brokenBystander = planOnlyAlpha(yaml.replace("/apps/beta\"", "/apps/${MISSING}/beta\""))

      assert(sharedByBystanders.status == InstallerRunStatus.Succeeded)
      assert(brokenBystander.status == InstallerRunStatus.Succeeded)

    test("strict policy errors keep the manifest index after a host-excluded entry"):
      val errors =
        resolveErrors(strictPolicyYaml().replace("  plan:\n", s"  plan:\n$darwinOnlyEntry"))

      assert(errors.exists(error =>
        error.path == "spec.plan[1].spec.download.checksum" &&
          error.message.contains("strict-policy[missing-checksum]")
      ))
      assert(errors.exists(error =>
        error.path == "spec.plan[1].spec.download.url" &&
          error.message.contains("strict-policy[dynamic-latest-url]")
      ))
      assert(!errors.exists(_.path.startsWith("spec.plan[0]")))

    test("a direct binary tool with multiple executables is rejected at plan time"):
      val installDir    = tempDirectory("multi-exec").resolve("alpha")
      val multiExecYaml = directBinaryYaml(installDir).replace(
        "          - path: bin/alpha",
        "          - path: bin/alpha\n          - path: bin/beta"
      )
      val errors = resolveErrors(multiExecYaml)

      assert(errors.exists(error =>
        error.path == "spec.plan[0].spec.executables" &&
          error.message.contains("exactly one executable")
      ))

    test("interpolated path fields are revalidated after variables resolve"):
      val errors = resolveErrors(unsafeInterpolatedPathsYaml)

      assert(errors.exists(errorAt("spec.policy.stateFile")))
      assert(errors.exists(errorAt("spec.plan[0].spec.createDirectories[0]")))
      assert(errors.exists(errorAt("spec.plan[0].spec.download.filename")))
      assert(errors.exists(errorAt("spec.plan[0].spec.download.archive.extract.files[0].to")))
      assert(errors.exists(errorAt("spec.plan[0].spec.executables[0].path")))
      assert(errors.exists(errorAt("spec.plan[0].spec.symlinks[0].path")))
      assert(errors.exists(errorAt("spec.plan[0].spec.symlinks[0].target")))
      assert(errors.exists(errorAt("spec.plan[1].spec.installDir")))
      assert(errors.exists(errorAt("spec.plan[2].spec.installDir")))
      assert(errors.exists(_.message.contains("control")))
      assert(errors.exists(_.message.contains("traversal")))
      assert(errors.exists(_.message.contains("relative")))
      assert(errors.exists(_.message.contains("inside spec.policy.appsDir")))

    test("example config resolves expected install directories under appsDir"):
      val plan = resolveExampleConfig(FakeHttpTextClient("v1.33.0"))

      assert(plan.policy.appsDir == "/home/test/.apps")
      assert(plan.tools.map(tool => tool.name.value -> tool.installDir) ==
        exampleToolNames.map(name => name -> s"/home/test/.apps/$name"))
      assert(plan.tools.forall(_.installDir.startsWith(s"${plan.policy.appsDir}/")))

    test("invalid config reports every aggregated validation error concisely"):
      val tempRoot = tempDirectory("core-invalid-config")
      val config   = writeConfig(tempRoot, invalidConfigYaml(tempRoot))
      val service  = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.plan(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.startsWith("apiVersion: unsupported value")))
      assert(result.lines.exists(_.startsWith("kind: unsupported value")))
      assert(
        result.lines.exists(_.startsWith("spec.policy.continueOnError: value must be a boolean"))
      )
      assert(!result.lines.exists(_.contains("ValidationFailed")))
      assert(!result.lines.exists(_.contains("Exception")))

    test("plan renders strict policy failures with typed suggestions"):
      val tempRoot = tempDirectory("core-strict-policy-output")
      val config   = writeConfig(tempRoot, strictPolicyYaml())
      val service  = testResolvingService(httpTextClient = FakeHttpTextClient(""))

      val planResult = service.plan(InstallerOptions(
        configPath = config.toString,
        statePath = None,
        resetState = ResetState.Disabled,
        verboseOutput = VerboseOutput.Disabled
      ))

      assert(planResult.status == InstallerRunStatus.Failed)
      assert(planResult.lines.exists(_.contains("strict-policy[missing-checksum]")))
      assert(planResult.lines.exists(_.contains("suggestion[missing-checksum]")))

    test("error line rendering applies the supplied redactions"):
      val secret     = "super-secret-resolver-token"
      val redactions = SensitiveValueRedactions(Vector(secret))

      val resolveLines = ResolvePlanError.renderLines(
        ResolvePlanError.SelectionFailed(Vector(s"token $secret rejected")),
        redactions
      )
      val lockLines = LockCommandError.renderLines(
        LockCommandError.InvalidPath(s"/locks/$secret.lock.json", "bad path"),
        redactions
      )
      val applyLines = LockedApplyError.renderLines(
        LockedApplyError.Incompatible(Path.of(s"/locks/$secret.lock.json"), "mismatch"),
        redactions
      )

      assert(resolveLines == Vector("selection: token <redacted> rejected"))
      assert(lockLines == Vector("lock path '/locks/<redacted>.lock.json' is invalid: bad path"))
      assert(applyLines == Vector(
        "locked apply refused by /locks/<redacted>.lock.json: mismatch"
      ))

    test("shared checksum discovery URL is fetched once per plan resolution"):
      val hashA = "a" * 64
      val hashB = "b" * 64
      val sums  = s"$hashA  alpha-1.0.0.tar.gz\n$hashB  beta-1.0.0.tar.gz\n"
      var calls = 0
      val http  = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          calls += 1
          Right(HttpTextResponse(sums, UrlProvenance.direct(url)))
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: shared-sums
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |  vars: {}
                   |  versions:
                   |    v: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: v
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/alpha-${version}.tar.gz
                   |          filename: alpha-${version}.tar.gz
                   |          checksum:
                   |            algorithm: sha256
                   |            discover:
                   |              type: sha256sum
                   |              url: https://example.invalid/SHA256SUMS
                   |        executables:
                   |          - path: bin/alpha
                   |    - name: beta
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: v
                   |        installDir: /home/test/.apps/beta
                   |        download:
                   |          url: https://example.invalid/beta-${version}.tar.gz
                   |          filename: beta-${version}.tar.gz
                   |          checksum:
                   |            algorithm: sha256
                   |            discover:
                   |              type: sha256sum
                   |              url: https://example.invalid/SHA256SUMS
                   |        executables:
                   |          - path: bin/beta
                   |""".stripMargin
      val plan = resolve(yaml, http)
      assert(calls == 1)
      assert(plan.tools.flatMap(_.download.checksum.map(_.value.value)) == Vector(hashA, hashB))

    test(
      "repeated ${version} references on dynamic source emit one error without spurious URL error"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: dup-version-var
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowDynamicLatestUrls: true
                   |    allowMissingChecksums: true
                   |  vars: {}
                   |  versions:
                   |    dyn:
                   |      dynamic:
                   |        type: latest-url
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: dyn
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/${version}/alpha-${version}
                   |          filename: alpha
                   |        executables:
                   |          - path: bin/alpha
                   |""".stripMargin
      val errors    = resolveErrors(yaml)
      val urlErrors = errors.filter(_.path == "spec.plan[0].spec.download.url")
      assert(urlErrors.count(_.message.contains("no concrete version is available")) == 1)
      assert(!urlErrors.exists(_.message.toLowerCase(java.util.Locale.ROOT).contains("url")))

    test("failed interpolation on stateFile or Pinned version omits secondary validation errors"):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: interp-gating
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    stateFile: "${MISSING_DIR}/run.state.json"
                   |  vars: {}
                   |  versions:
                   |    alpha: "${MISSING_VER}/1.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/alpha-${version}
                   |          filename: alpha
                   |        executables:
                   |          - path: bin/alpha
                   |""".stripMargin
      val errors          = resolveErrors(yaml)
      val stateFileErrors = errors.filter(_.path == "spec.policy.stateFile")
      val versionErrors   = errors.filter(_.path == "spec.versions.alpha")
      assert(stateFileErrors.size == 1)
      assert(stateFileErrors.head.message.contains("MISSING_DIR"))
      assert(versionErrors.size == 1)
      assert(versionErrors.head.message.contains("MISSING_VER"))

    test("HostPlatform aliases match when selectors and render normalized host in errors"):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: host-aliases
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |  plan:
                   |    - name: linux-tool
                   |      kind: binary-tool
                   |      when:
                   |        os:
                   |          family: linux
                   |        architecture: x86_64
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/linux-tool
                   |        download:
                   |          url: https://example.invalid/linux-tool
                   |          filename: linux-tool
                   |        executables:
                   |          - path: bin/linux-tool
                   |    - name: mac-tool
                   |      kind: binary-tool
                   |      when:
                   |        os:
                   |          family: darwin
                   |        architecture: arm64
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/mac-tool
                   |        download:
                   |          url: https://example.invalid/mac-tool
                   |          filename: mac-tool
                   |        executables:
                   |          - path: bin/mac-tool
                   |""".stripMargin
      val profile = ConfigModule.loadString(yaml) match
        case Right(value) => value
        case Left(error)  => abort(s"unexpected config error: $error")

      val linuxPlan = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64")),
        FakeHttpTextClient("")
      )
      assert(linuxPlan.map(_.tools.map(_.name.value)) == Right(Vector("linux-tool")))

      val macPlan = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("macos", "aarch64")),
        FakeHttpTextClient("")
      )
      assert(macPlan.map(_.tools.map(_.name.value)) == Right(Vector("mac-tool")))

      val excluded = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64")),
        FakeHttpTextClient(""),
        ToolSelection(Vector("mac-tool"), Vector.empty)
      )
      assert(excluded == Left(ResolvePlanError.SelectionFailed(Vector(
        "tool 'mac-tool' is excluded for this host (linux/amd64) by its when selector"
      ))))

    test("plan validation reports vars and versions errors in deterministic key order"):
      val yaml =
        """apiVersion: binstaller.io/v1alpha1
          |kind: BinaryDistributionProfile
          |metadata:
          |  name: deterministic-order
          |spec:
          |  policy:
          |    mode: strict
          |    appsDir: /home/test/.apps
          |  vars:
          |    zVar: "${missingZ}"
          |    aVar: "${missingA}"
          |    mVar: "${missingM}"
          |    bVar: "${missingB}"
          |    yVar: "${missingY}"
          |    cVar: "${missingC}"
          |  versions:
          |    zVer:
          |      dynamic:
          |        type: latest-url
          |    aVer:
          |      dynamic:
          |        type: latest-url
          |    mVer:
          |      dynamic:
          |        type: latest-url
          |    bVer:
          |      dynamic:
          |        type: latest-url
          |    yVer:
          |      dynamic:
          |        type: latest-url
          |  plan:
          |    - name: t1
          |      kind: binary-tool
          |      spec:
          |        versionRef: zVer
          |        installDir: /home/test/.apps/t1
          |        download:
          |          url: https://example.invalid/t1
          |          filename: t1
          |          checksum:
          |            algorithm: sha256
          |            value: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
          |        executables:
          |          - path: bin/t1
          |    - name: t2
          |      kind: binary-tool
          |      spec:
          |        versionRef: aVer
          |        installDir: /home/test/.apps/t2
          |        download:
          |          url: https://example.invalid/t2
          |          filename: t2
          |          checksum:
          |            algorithm: sha256
          |            value: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
          |        executables:
          |          - path: bin/t2
          |    - name: t3
          |      kind: binary-tool
          |      spec:
          |        versionRef: mVer
          |        installDir: /home/test/.apps/t3
          |        download:
          |          url: https://example.invalid/t3
          |          filename: t3
          |          checksum:
          |            algorithm: sha256
          |            value: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
          |        executables:
          |          - path: bin/t3
          |    - name: t4
          |      kind: binary-tool
          |      spec:
          |        versionRef: bVer
          |        installDir: /home/test/.apps/t4
          |        download:
          |          url: https://example.invalid/t4
          |          filename: t4
          |          checksum:
          |            algorithm: sha256
          |            value: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
          |        executables:
          |          - path: bin/t4
          |    - name: t5
          |      kind: binary-tool
          |      spec:
          |        versionRef: yVer
          |        installDir: /home/test/.apps/t5
          |        download:
          |          url: https://example.invalid/t5
          |          filename: t5
          |          checksum:
          |            algorithm: sha256
          |            value: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
          |        executables:
          |          - path: bin/t5
          |""".stripMargin
      val profile = ConfigModule.loadString(yaml).toOption.get
      val errors  = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64")),
        FakeHttpTextClient("")
      ) match
        case Left(ResolvePlanError.ValidationFailed(errs)) => errs.map(_.path)
        case Right(_)                                      => abort("expected validation errors")
      val varErrorPaths = errors.filter(_.startsWith("spec.vars."))
      val verErrorPaths = errors.filter(_.startsWith("spec.versions."))
      assert(varErrorPaths == Vector(
        "spec.vars.aVar",
        "spec.vars.bVar",
        "spec.vars.cVar",
        "spec.vars.mVar",
        "spec.vars.yVar",
        "spec.vars.zVar"
      ))
      assert(verErrorPaths == Vector(
        "spec.versions.aVer.dynamic.type",
        "spec.versions.bVer.dynamic.type",
        "spec.versions.mVer.dynamic.type",
        "spec.versions.yVer.dynamic.type",
        "spec.versions.zVer.dynamic.type"
      ))

    test("pinned versions reject whitespace-only and space-padded values at plan time"):
      val paddedYaml = """apiVersion: binstaller.io/v1alpha1
                         |kind: BinaryDistributionProfile
                         |metadata:
                         |  name: whitespace-version
                         |spec:
                         |  policy:
                         |    appsDir: /home/test/.apps
                         |  vars: {}
                         |  versions:
                         |    padded: " 1.0.0 "
                         |    blank: "   "
                         |  plan:
                         |    - name: alpha
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: padded
                         |        installDir: /home/test/.apps/alpha
                         |        download:
                         |          url: https://example.invalid/alpha
                         |          filename: alpha
                         |        executables:
                         |          - path: bin/alpha
                         |    - name: beta
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: blank
                         |        installDir: /home/test/.apps/beta
                         |        download:
                         |          url: https://example.invalid/beta
                         |          filename: beta
                         |        executables:
                         |          - path: bin/beta
                         |""".stripMargin
      val errors = resolveErrors(paddedYaml)
      assert(errors.exists(e =>
        e.path == "spec.versions.padded" && e.message.contains("leading or trailing whitespace")
      ))
      assert(errors.exists(e =>
        e.path == "spec.versions.blank" && e.message.contains("did not resolve to a concrete value")
      ))

    test(
      "failed download.filename interpolation skips live checksum-discovery fetch when discover.file is omitted"
    ):
      var httpCalls = 0
      val client    = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          httpCalls += 1
          Right(HttpTextResponse("", UrlProvenance.direct(url)))
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: bad-filename-discover
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/alpha-1.0.0.tar.gz
                   |          filename: alpha-${typo}.tar.gz
                   |          checksum:
                   |            algorithm: sha256
                   |            discover:
                   |              type: sha256sum
                   |              url: https://example.invalid/SHA256SUMS
                   |        executables:
                   |          - path: bin/alpha
                   |""".stripMargin
      val profile = ConfigModule.loadString(yaml).toOption.get
      val errors  = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
        client
      ) match
        case Left(ResolvePlanError.ValidationFailed(errs)) => errs
        case Right(_)                                      => abort("expected validation errors")
      assert(httpCalls == 0)
      assert(errors.exists(_.path == "spec.plan[0].spec.download.filename"))
      assert(!errors.exists(_.message.contains("checksum discovery missing sha256sum entry")))

    test(
      "plan resolution rejects reserved .binstaller-* metadata paths and symlinks overwriting declared executables"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: reserved-and-collision
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowSudoSymlinks: true
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        createDirectories:
                   |          - .binstaller-version
                   |        download:
                   |          url: https://example.invalid/alpha.tar.gz
                   |          filename: alpha.tar.gz
                   |          archive:
                   |            type: tar.gz
                   |            extract:
                   |              files:
                   |                - from: pkg/alpha
                   |                  to: .binstaller-checksum
                   |              directories:
                   |                - from: pkg/share
                   |                  to: .binstaller-version/sub
                   |        executables:
                   |          - path: bin/alpha
                   |          - path: bin/beta
                   |        symlinks:
                   |          - path: .binstaller-version
                   |            target: bin/alpha
                   |          - path: /home/test/.apps/alpha/.binstaller-checksum
                   |            target: bin/alpha
                   |            sudo: true
                   |          - path: bin/beta
                   |            target: bin/alpha
                   |""".stripMargin
      val errors = resolveErrors(yaml)
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.createDirectories[0]" && e.message.contains("reserved")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.files[0].to" &&
          e.message.contains("reserved")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.directories[0].to" &&
          e.message.contains("reserved")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[0].path" && e.message.contains("reserved")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[1].path" && e.message.contains("reserved")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[2].path" &&
          e.message.contains("must not overwrite declared executable")
      ))

    test(
      "RemoteArtifactResolver isolates NonFatal HttpTextClient throws and memoizes failures across tools"
    ):
      val versionUrl     = "https://example.invalid/version.txt"
      val checksumUrl    = "https://example.invalid/SHA256SUMS"
      val calls          = scala.collection.mutable.HashMap.empty[String, Int]
      val throwingClient = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          val _ = calls.updateWith(url)(prev => Some(prev.getOrElse(0) + 1))
          throw new java.io.IOException(s"connection reset for $url")

      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: throwing-http
                    |spec:
                    |  policy:
                    |    appsDir: /home/test/.apps
                    |  vars: {}
                    |  versions:
                    |    v:
                    |      resolver:
                    |        type: http-text
                    |        url: $versionUrl
                    |  plan:
                    |    - name: alpha
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: v
                    |        installDir: /home/test/.apps/alpha
                    |        download:
                    |          url: https://example.invalid/alpha-$${version}
                    |          filename: alpha.bin
                    |          checksum:
                    |            algorithm: sha256
                    |            discover:
                    |              type: sha256sum
                    |              url: $checksumUrl
                    |        executables:
                    |          - path: bin/alpha
                    |    - name: beta
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: v
                    |        installDir: /home/test/.apps/beta
                    |        download:
                    |          url: https://example.invalid/beta-$${version}
                    |          filename: beta.bin
                    |          checksum:
                    |            algorithm: sha256
                    |            discover:
                    |              type: sha256sum
                    |              url: $checksumUrl
                    |        executables:
                    |          - path: bin/beta
                    |""".stripMargin
      val profile = ConfigModule.loadString(yaml) match
        case Right(p) => p
        case Left(e)  => abort(s"unexpected config error: $e")
      val result = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
        throwingClient
      )
      result match
        case Left(ResolvePlanError.ValidationFailed(errors)) =>
          assert(errors.exists(e =>
            e.path == "spec.versions.v.resolver.url" && e.message.contains("connection reset")
          ))
          assert(errors.exists(e =>
            e.path == "spec.plan[0].spec.download.checksum.discover.url" &&
              e.message.contains("connection reset")
          ))
          assert(errors.exists(e =>
            e.path == "spec.plan[1].spec.download.checksum.discover.url" &&
              e.message.contains("connection reset")
          ))
          assert(calls.get(versionUrl) == Some(1))
          assert(calls.get(checksumUrl) == Some(1))
        case other => abort(s"expected ValidationFailed, got $other")

    test(
      "PlanResolver rejects cross-tool symlink overwrite of sibling/bystander installDirs and duplicate or nested symlinks"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: cross-tool-symlinks
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowSudoSymlinks: true
                   |    allowMissingChecksums: true
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |    beta: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/alpha
                   |          filename: alpha
                   |        executables:
                   |          - path: bin/alpha
                   |        symlinks:
                   |          - path: /home/test/.apps/beta/bin/beta
                   |            target: bin/alpha
                   |            sudo: true
                   |          - path: /usr/local/bin/shared
                   |            target: bin/alpha
                   |            sudo: true
                   |          - path: alias
                   |            target: bin/alpha
                   |          - path: alias/sub
                   |            target: bin/alpha
                   |    - name: beta
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: beta
                   |        installDir: /home/test/.apps/beta
                   |        download:
                   |          url: https://example.invalid/beta
                   |          filename: beta
                   |        executables:
                   |          - path: bin/beta
                   |        symlinks:
                   |          - path: /usr/local/bin/shared
                   |            target: bin/beta
                   |            sudo: true
                   |          - path: /usr/local/bin/shared/nested
                   |            target: bin/beta
                   |            sudo: true
                   |""".stripMargin
      val errors = resolveErrors(yaml)
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[0].path" &&
          e.message.contains("must not target tool 'beta' installDir")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[3].path" &&
          e.message.contains("must not collide with symlink path 'alias'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[1].spec.symlinks[0].path" &&
          e.message.contains("collides with symlink from tool 'alpha'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[1].spec.symlinks[1].path" &&
          e.message.contains("collides with symlink from tool 'alpha'")
      ))

      // Bystander protection: even with --only alpha, targeting deselected beta's installDir is rejected.
      val profile   = ConfigModule.loadString(yaml).toOption.get
      val onlyAlpha = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
        FakeHttpTextClient(""),
        ToolSelection(only = Vector("alpha"), skip = Vector.empty)
      )
      assert(onlyAlpha match
        case Left(ResolvePlanError.ValidationFailed(errs)) => errs.exists(e =>
            e.path == "spec.plan[0].spec.symlinks[0].path" &&
              e.message.contains("must not target tool 'beta' installDir")
          )
        case other => abort(s"expected bystander conflict, got $other"))

    test(
      "PlanResolver rejects cross-tool ancestor-of-installDir symlinks (active and bystander) and reverse-order symlink nesting"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: cross-tool-ancestor-and-reverse-symlinks
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowSudoSymlinks: true
                   |    allowMissingChecksums: true
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |    beta: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/alpha
                   |          filename: alpha
                   |        executables:
                   |          - path: bin/alpha
                   |        symlinks:
                   |          - path: /home/test/.apps/suite
                   |            target: bin/alpha
                   |            sudo: true
                   |          - path: /usr/local/bin/shared/nested
                   |            target: bin/alpha
                   |            sudo: true
                   |    - name: beta
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: beta
                   |        installDir: /home/test/.apps/suite/beta
                   |        download:
                   |          url: https://example.invalid/beta
                   |          filename: beta
                   |        executables:
                   |          - path: bin/beta
                   |        symlinks:
                   |          - path: /usr/local/bin/shared
                   |            target: bin/beta
                   |            sudo: true
                   |""".stripMargin
      val errors = resolveErrors(yaml)
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[0].path" &&
          e.message.contains("must not collide with ancestor of tool 'beta' installDir")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[1].spec.symlinks[0].path" &&
          e.message.contains("collides with symlink from tool 'alpha'")
      ))

      // Bystander protection: with --only alpha, beta's installDir ancestor is still protected.
      val profile   = ConfigModule.loadString(yaml).toOption.get
      val onlyAlpha = PlanResolver.resolve(
        profile,
        ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
        FakeHttpTextClient(""),
        ToolSelection(only = Vector("alpha"), skip = Vector.empty)
      )
      assert(onlyAlpha match
        case Left(ResolvePlanError.ValidationFailed(errs)) => errs.exists(e =>
            e.path == "spec.plan[0].spec.symlinks[0].path" &&
              e.message.contains("must not collide with ancestor of tool 'beta' installDir")
          )
        case other => abort(s"expected bystander ancestor conflict, got $other"))

    test(
      "PlanResolver rejects duplicate archive sources, colliding archive targets, and createDirectories/file layout conflicts"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: archive-layout-conflicts
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowMissingChecksums: true
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        createDirectories:
                   |          - bin
                   |          - bin/alpha
                   |          - bin/alpha/sub
                   |          - share/readme.txt
                   |          - share/readme.txt/extra
                   |        download:
                   |          url: https://example.invalid/alpha.tar.gz
                   |          filename: alpha.tar.gz
                   |          archive:
                   |            type: tar.gz
                   |            extract:
                   |              files:
                   |                - from: ./pkg/alpha
                   |                  to: bin/alpha
                   |                - from: pkg/alpha
                   |                  to: ./bin/alpha
                   |                - from: pkg/nested
                   |                  to: bin/alpha/child
                   |                - from: pkg/rev-child
                   |                  to: lib/tool/child
                   |                - from: pkg/rev-parent
                   |                  to: lib/tool
                   |                - from: pkg/readme
                   |                  to: share/readme.txt
                   |              directories:
                   |                - from: pkg/alpha/
                   |                  to: share/dup-from
                   |                - from: pkg/share
                   |                  to: share/a
                   |                - from: ./pkg/share/
                   |                  to: share/b
                   |        executables:
                   |          - path: bin/alpha
                   |          - path: share/readme.txt/exec
                   |          - path: opt/exec/child
                   |          - path: opt/exec
                   |""".stripMargin
      val errors = resolveErrors(yaml)
      assert(!errors.exists(errorAt("spec.plan[0].spec.createDirectories[0]")))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.createDirectories[1]" &&
          e.message.contains("must not collide with declared file")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.createDirectories[2]" &&
          e.message.contains("must not be nested under declared file")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.createDirectories[3]" &&
          e.message.contains("must not collide with declared file")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.createDirectories[4]" &&
          e.message.contains("must not be nested under declared file")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.files[1].from" &&
          e.message.contains("duplicate archive source 'pkg/alpha'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.directories[0].from" &&
          e.message.contains("duplicate archive source 'pkg/alpha'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.directories[2].from" &&
          e.message.contains("duplicate archive source 'pkg/share'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.files[1].to" &&
          e.message.contains("duplicate archive target './bin/alpha'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.files[2].to" &&
          e.message.contains("must not collide with archive target 'bin/alpha'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.download.archive.extract.files[4].to" &&
          e.message.contains("must not collide with archive target 'lib/tool/child'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.executables[1].path" &&
          e.message.contains("must not collide with declared file 'share/readme.txt'")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.executables[3].path" &&
          e.message.contains("must not collide with declared file 'opt/exec/child'")
      ))

    test(
      "PlanResolver allows createDirectories as strict ancestors of declared files and matching executable/archive file paths"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: valid-layout
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowMissingChecksums: true
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        createDirectories:
                   |          - bin
                   |          - share/doc
                   |        download:
                   |          url: https://example.invalid/alpha.tar.gz
                   |          filename: alpha.tar.gz
                   |          archive:
                   |            type: tar.gz
                   |            extract:
                   |              files:
                   |                - from: pkg/alpha
                   |                  to: bin/alpha
                   |                - from: pkg/readme
                   |                  to: share/doc/README.md
                   |        executables:
                   |          - path: bin/alpha
                   |""".stripMargin
      val plan = resolve(yaml)
      assert(plan.tools.size == 1)
      assert(plan.tools.head.createDirectories == Vector("bin", "share/doc"))

    test(
      "PlanResolver rejects duplicate normalized executable paths including exact and ./-aliased entries with conflicting modes"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: duplicate-executables
                   |spec:
                   |  policy:
                   |    appsDir: /home/test/.apps
                   |    allowMissingChecksums: true
                   |  vars: {}
                   |  versions:
                   |    alpha: "1.0.0"
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: alpha
                   |        installDir: /home/test/.apps/alpha
                   |        download:
                   |          url: https://example.invalid/alpha.tar.gz
                   |          filename: alpha.tar.gz
                   |          archive:
                   |            type: tar.gz
                   |            extract:
                   |              files:
                   |                - from: pkg/alpha
                   |                  to: bin/alpha
                   |                - from: pkg/beta
                   |                  to: bin/beta
                   |        executables:
                   |          - path: bin/alpha
                   |            mode: "0755"
                   |          - path: bin/alpha
                   |            mode: "0755"
                   |          - path: bin/beta
                   |            mode: "0755"
                   |          - path: ./bin/beta
                   |            mode: "0700"
                   |""".stripMargin
      val errors = resolveErrors(yaml)
      assert(errors == Vector(
        ValidationError(
          "spec.plan[0].spec.executables[1].path",
          "duplicate executable path 'bin/alpha'"
        ),
        ValidationError(
          "spec.plan[0].spec.executables[3].path",
          "duplicate executable path './bin/beta'"
        )
      ))

    test(
      "TemplateInterpolator preserves literal fast path, first-seen unresolved order, replacement escaping, and leftover precedence"
    ):
      val literal       = "/home/test/.apps/$(echo literal)/$HOME/bin"
      val literalResult =
        TemplateInterpolator.interpolate(literal, "spec.test", Map("HOME" -> "/x"))
      assert(literalResult.value eq literal)
      assert(literalResult.errors.isEmpty)

      val emptyResult = TemplateInterpolator.interpolate("", "spec.test", Map.empty)
      assert(emptyResult.value eq "")
      assert(emptyResult.errors.isEmpty)

      // Repeated unresolved variables report in first-seen deduplicated order and leave text intact.
      val allMissing       = "${BETA}/${ALPHA}/${BETA}/${GAMMA}/${ALPHA}"
      val allMissingResult = TemplateInterpolator.interpolate(allMissing, "spec.test", Map.empty)
      assert(allMissingResult.value eq allMissing)
      assert(allMissingResult.errors == Vector(
        ValidationError("spec.test", "unresolved variable 'BETA'"),
        ValidationError("spec.test", "unresolved variable 'ALPHA'"),
        ValidationError("spec.test", "unresolved variable 'GAMMA'")
      ))

      // Mixed resolved, unresolved, and malformed placeholders: resolved ones substitute,
      // unresolved ones stay literal, and unresolved errors take precedence over leftover errors.
      val mixedResult = TemplateInterpolator.interpolate(
        "${MISSING_FIRST}/${OK}/${MISSING_SECOND}/${MISSING_FIRST}/${bad-name}/${OK}",
        "spec.test",
        Map("OK" -> "resolved")
      )
      assert(
        mixedResult.value ==
          "${MISSING_FIRST}/resolved/${MISSING_SECOND}/${MISSING_FIRST}/${bad-name}/resolved"
      )
      assert(mixedResult.errors == Vector(
        ValidationError("spec.test", "unresolved variable 'MISSING_FIRST'"),
        ValidationError("spec.test", "unresolved variable 'MISSING_SECOND'")
      ))

      // Replacement values with regex special chars ($ and \) are interpolated literally.
      val escapedResult = TemplateInterpolator.interpolate(
        "prefix/${DOLLAR}/${SLASH}/suffix",
        "spec.test",
        Map("DOLLAR" -> "$0$1$$", "SLASH" -> """a\b\\c\$1""")
      )
      assert(escapedResult == ResolvedValue.valid("""prefix/$0$1$$/a\b\\c\$1/suffix"""))

      // Leftover placeholder detection triggers when all named variables resolve.
      val unclosedResult =
        TemplateInterpolator.interpolate("${OK}/${unclosed", "spec.test", Map("OK" -> "ok"))
      assert(unclosedResult.value == "ok/${unclosed")
      assert(unclosedResult.errors.size == 1)
      assert(unclosedResult.errors.head.message.contains("${unclosed"))

      val joinedLeftover = TemplateInterpolator.interpolate(
        "${A}${B}",
        "spec.test",
        Map("A" -> "$", "B" -> "{nested}")
      )
      assert(joinedLeftover.value == "${nested}")
      assert(joinedLeftover.errors.size == 1)
      assert(joinedLeftover.errors.head.message.contains("${nested}"))

      // PlanTemplates.versionTemplateErrors matches exact ${version} placeholders only.
      val dynamic = ResolvedVersion.DynamicLatestUrl(None)
      assert(PlanTemplates.versionTemplateErrors("${version}", "p", dynamic).size == 1)
      assert(PlanTemplates.versionTemplateErrors("a-${version}-b-${version}", "p", dynamic).size ==
        1)
      assert(PlanTemplates.versionTemplateErrors("${version2}", "p", dynamic).isEmpty)
      assert(PlanTemplates.versionTemplateErrors("${my_version}", "p", dynamic).isEmpty)
      assert(PlanTemplates.versionTemplateErrors("plain", "p", dynamic).isEmpty)
      assert(PlanTemplates.versionTemplateErrors(
        "${version}",
        "p",
        ResolvedVersion.Concrete("1.0.0")
      ).isEmpty)
      assert(PlanTemplates.versionTemplateErrors(
        "${version}",
        "p",
        ResolvedVersion.Concrete("")
      ).size == 1)

    test(
      "http-text version resolution trims ASCII whitespace and rejects leading or trailing C0 control characters"
    ):
      assert(PlanTemplates.trimHttpWhitespace("") == "")
      assert(PlanTemplates.trimHttpWhitespace(" \t\r\n ") == "")
      val clean = "v1.33.0"
      assert(PlanTemplates.trimHttpWhitespace(clean) eq clean)
      assert(PlanTemplates.trimHttpWhitespace(" \tv1.33.0\r\n ") == "v1.33.0")
      assert(PlanTemplates.trimHttpWhitespace("\u001bv1.33.0") == "\u001bv1.33.0")
      assert(PlanTemplates.trimHttpWhitespace("v1.33.0\u0000") == "v1.33.0\u0000")
      assert(PlanTemplates.trimHttpWhitespace(" \t\u0007v1.33.0\u0008\r\n") ==
        "\u0007v1.33.0\u0008")
      assert(PlanTemplates.trimHttpWhitespace("\u000bv1.33.0\u000c") == "\u000bv1.33.0\u000c")

      val profile = ConfigModule.loadString(kubectlResolverYaml) match
        case Right(value) => value
        case Left(error)  => abort(s"expected valid config, got $error")

      Vector("v1.33.0", "  v1.33.0\n", "\tv1.33.0\r\n", " \t v1.33.0 \r\n ").foreach: validBody =>
        val plan = PlanResolver.resolve(
          profile,
          testResolutionOptions,
          FakeHttpTextClient(validBody)
        ) match
          case Right(value) => value
          case Left(error)  => abort(s"expected resolved plan for valid body, got $error")
        assert(ResolvedVersion.render(onlyTool(plan).version) == "v1.33.0")

      val emptyErrors = PlanResolver.resolve(
        profile,
        testResolutionOptions,
        FakeHttpTextClient(" \t\r\n ")
      ) match
        case Left(ResolvePlanError.ValidationFailed(errors)) => errors
        case other => abort(s"expected empty-version error, got $other")
      assert(emptyErrors.exists: error =>
        error.path == "spec.versions.kubectl.resolver.url" &&
          error.message.contains("did not resolve to a concrete value"))

      Vector(
        "\u001bv1.33.0",
        "v1.33.0\u001b",
        "\u0000v1.33.0",
        "v1.33.0\u0000",
        "\u0007v1.33.0",
        "v1.33.0\u0008",
        "\u000bv1.33.0",
        "v1.33.0\u000c",
        "  \u001bv1.33.0\r\n"
      ).foreach: hostileBody =>
        PlanResolver.resolve(
          profile,
          testResolutionOptions,
          FakeHttpTextClient(hostileBody)
        ) match
          case Left(ResolvePlanError.ValidationFailed(errors)) => assert(errors.exists: error =>
              error.path == "spec.versions.kubectl.resolver.url" &&
                error.message.contains("control characters"))
          case other => abort(s"expected control-character rejection, got $other")

    test(
      "PlanResolver rejects archive directory targets colliding with or nested under declared files while allowing ancestors, siblings, and '.'"
    ):
      val conflictYaml = """apiVersion: binstaller.io/v1alpha1
                           |kind: BinaryDistributionProfile
                           |metadata:
                           |  name: archive-dir-file-conflicts
                           |spec:
                           |  policy:
                           |    appsDir: /home/test/.apps
                           |    allowMissingChecksums: true
                           |  vars: {}
                           |  versions:
                           |    alpha: "1.0.0"
                           |  plan:
                           |    - name: alpha
                           |      kind: binary-tool
                           |      spec:
                           |        versionRef: alpha
                           |        installDir: /home/test/.apps/alpha
                           |        download:
                           |          url: https://example.invalid/alpha.tar.gz
                           |          filename: alpha.tar.gz
                           |          archive:
                           |            type: tar.gz
                           |            extract:
                           |              files:
                           |                - from: pkg/alpha
                           |                  to: bin/alpha
                           |                - from: pkg/readme
                           |                  to: share/readme.txt
                           |              directories:
                           |                - from: pkg/d0
                           |                  to: bin/alpha
                           |                - from: pkg/d1
                           |                  to: ./bin/alpha/sub
                           |                - from: pkg/d2
                           |                  to: share/readme.txt
                           |                - from: pkg/d3
                           |                  to: share/readme.txt/extra
                           |                - from: pkg/d4
                           |                  to: opt/tool
                           |                - from: pkg/d5
                           |                  to: opt/tool/nested
                           |                - from: pkg/d6
                           |                  to: bin
                           |                - from: pkg/d7
                           |                  to: .
                           |        executables:
                           |          - path: bin/alpha
                           |          - path: opt/tool
                           |""".stripMargin
      val errors = resolveErrors(conflictYaml)
      assert(errors == Vector(
        ValidationError(
          "spec.plan[0].spec.download.archive.extract.directories[0].to",
          "archive target 'bin/alpha' must not collide with declared file 'bin/alpha'"
        ),
        ValidationError(
          "spec.plan[0].spec.download.archive.extract.directories[1].to",
          "archive target './bin/alpha/sub' must not be nested under declared file 'bin/alpha'"
        ),
        ValidationError(
          "spec.plan[0].spec.download.archive.extract.directories[2].to",
          "archive target 'share/readme.txt' must not collide with declared file 'share/readme.txt'"
        ),
        ValidationError(
          "spec.plan[0].spec.download.archive.extract.directories[3].to",
          "archive target 'share/readme.txt/extra' must not be nested under declared file 'share/readme.txt'"
        ),
        ValidationError(
          "spec.plan[0].spec.download.archive.extract.directories[4].to",
          "archive target 'opt/tool' must not collide with declared file 'opt/tool'"
        ),
        ValidationError(
          "spec.plan[0].spec.download.archive.extract.directories[5].to",
          "archive target 'opt/tool/nested' must not be nested under declared file 'opt/tool'"
        )
      ))

      val validYaml = """apiVersion: binstaller.io/v1alpha1
                        |kind: BinaryDistributionProfile
                        |metadata:
                        |  name: archive-dir-valid-layout
                        |spec:
                        |  policy:
                        |    appsDir: /home/test/.apps
                        |    allowMissingChecksums: true
                        |  vars: {}
                        |  versions:
                        |    alpha: "1.0.0"
                        |  plan:
                        |    - name: alpha
                        |      kind: binary-tool
                        |      spec:
                        |        versionRef: alpha
                        |        installDir: /home/test/.apps/alpha
                        |        download:
                        |          url: https://example.invalid/alpha.tar.gz
                        |          filename: alpha.tar.gz
                        |          archive:
                        |            type: tar.gz
                        |            extract:
                        |              files:
                        |                - from: pkg/alpha
                        |                  to: bin/alpha
                        |              directories:
                        |                - from: pkg/root
                        |                  to: .
                        |                - from: pkg/bin-extra
                        |                  to: bin
                        |                - from: pkg/share
                        |                  to: share
                        |        executables:
                        |          - path: bin/alpha
                        |""".stripMargin
      val plan = resolve(validYaml)
      assert(plan.tools.size == 1)
      assert(
        plan.tools.head.download.archive.map(_.directories.map(_.to)) ==
          Some(Vector(".", "bin", "share"))
      )

    test(
      "RemoteArtifactResolver converts null, Left(null), and Right(null) HttpTextClient returns into typed errors and memoizes them"
    ):
      val versionUrl  = "https://example.invalid/null-version.txt"
      val checksumUrl = "https://example.invalid/NULL-SHA256SUMS"
      val yaml        = s"""apiVersion: binstaller.io/v1alpha1
                           |kind: BinaryDistributionProfile
                           |metadata:
                           |  name: null-http-returns
                           |spec:
                           |  policy:
                           |    appsDir: /home/test/.apps
                           |  vars: {}
                           |  versions:
                           |    v:
                           |      resolver:
                           |        type: http-text
                           |        url: $versionUrl
                           |  plan:
                           |    - name: alpha
                           |      kind: binary-tool
                           |      spec:
                           |        versionRef: v
                           |        installDir: /home/test/.apps/alpha
                           |        download:
                           |          url: https://example.invalid/alpha-$${version}
                           |          filename: alpha.bin
                           |          checksum:
                           |            algorithm: sha256
                           |            discover:
                           |              type: sha256sum
                           |              url: $checksumUrl
                           |        executables:
                           |          - path: bin/alpha
                           |    - name: beta
                           |      kind: binary-tool
                           |      spec:
                           |        versionRef: v
                           |        installDir: /home/test/.apps/beta
                           |        download:
                           |          url: https://example.invalid/beta-$${version}
                           |          filename: beta.bin
                           |          checksum:
                           |            algorithm: sha256
                           |            discover:
                           |              type: sha256sum
                           |              url: $checksumUrl
                           |        executables:
                           |          - path: bin/beta
                           |""".stripMargin
      val profile = ConfigModule.loadString(yaml) match
        case Right(p) => p
        case Left(e)  => abort(s"unexpected config error: $e")

      val cases: Vector[(Either[HttpTextError, HttpTextResponse], String)] = Vector(
        (null, "HTTP text client returned null"),
        (Left(null), "HTTP text client returned null error"),
        (Right(null), "HTTP text client returned null response")
      )

      cases.foreach: (returned, expectedMessage) =>
        val calls  = scala.collection.mutable.HashMap.empty[String, Int]
        val client = new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            val _ = calls.updateWith(url)(prev => Some(prev.getOrElse(0) + 1))
            returned
        val result = PlanResolver.resolve(
          profile,
          ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
          client
        )
        result match
          case Left(ResolvePlanError.ValidationFailed(errors)) =>
            assert(errors.exists(e =>
              e.path == "spec.versions.v.resolver.url" &&
                e.message == s"http-text resolver failed: $expectedMessage"
            ))
            assert(errors.exists(e =>
              e.path == "spec.plan[0].spec.download.checksum.discover.url" &&
                e.message == s"checksum discovery failed: $expectedMessage"
            ))
            assert(errors.exists(e =>
              e.path == "spec.plan[1].spec.download.checksum.discover.url" &&
                e.message == s"checksum discovery failed: $expectedMessage"
            ))
            assert(calls.get(versionUrl) == Some(1))
            assert(calls.get(checksumUrl) == Some(1))
          case other => abort(s"expected ValidationFailed for '$expectedMessage', got $other")
