package consumer

import binstaller.config.ApiVersion
import binstaller.config.ArchiveExtract
import binstaller.config.ArchiveSpec
import binstaller.config.ArchiveType
import binstaller.config.BinaryDistributionProfile
import binstaller.config.BinaryToolSpec
import binstaller.config.ChecksumAlgorithm
import binstaller.config.ChecksumSpec
import binstaller.config.ConfigLoadError
import binstaller.config.ConfigModule
import binstaller.config.DownloadSpec
import binstaller.config.ExecutableMode
import binstaller.config.ExecutableSpec
import binstaller.config.InstallPolicy
import binstaller.config.ManifestKind
import binstaller.config.ManifestMetadata
import binstaller.config.PlanEntry
import binstaller.config.PlanKind
import binstaller.config.PolicyMode
import binstaller.config.PolicyOverride
import binstaller.config.ProfileSpec
import binstaller.config.Sha256Digest
import binstaller.config.ToolName
import binstaller.config.VersionSource
import binstaller.core.*
import utest.*

import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration

/** Consumer-level coverage for the public embedded API, from outside `binstaller.core`. */
object BinaryInstallerApiTest extends TestSuite:

  private val checksum = "a" * 64

  private val testResolutionOptions: ResolutionOptions =
    ResolutionOptions(Map("HOME" -> "/home/test"), HostPlatform("linux", "x86_64"))

  val tests: Tests = Tests:
    test("inline YAML resolves a selected pinned plan without HTTP"):
      val http    = ThrowingHttpTextClient()
      val service = installer(http)

      val result = service.plan(PlanRequest(
        ProfileInput.Yaml(profileYaml),
        ToolSelection(Vector("beta"), Vector.empty)
      ))

      assert(http.calls == 0)
      result match
        case Right(plan) =>
          assert(plan.tools.map(_.name.value) == Vector("beta"))
          assert(plan.tools.head.version == ResolvedVersion.Concrete("2.0.0"))
        case Left(error) =>
          throw new java.lang.AssertionError(s"expected selected plan, got $error")

    test("a plan request never resolves the version source of a deselected tool"):
      val http         = ThrowingHttpTextClient()
      val resolverYaml = profileYaml.replace(
        "    beta: \"2.0.0\"\n",
        "    beta:\n      resolver:\n        type: http-text\n" +
          "        url: https://example.invalid/beta-version\n"
      )
      assert(resolverYaml != profileYaml)

      val result = installer(http).plan(PlanRequest(
        ProfileInput.Yaml(resolverYaml),
        ToolSelection(Vector.empty, Vector("beta"))
      ))

      assert(http.calls == 0)
      assert(result.map(_.tools.map(_.name.value)) == Right(Vector("alpha")))

    test("typed plan exposes the selection failure unchanged"):
      val result = installer(ThrowingHttpTextClient()).plan(PlanRequest(
        ProfileInput.Yaml(profileYaml),
        ToolSelection(Vector("missing"), Vector.empty)
      ))

      assert(result == Left(ResolvePlanError.SelectionFailed(Vector("unknown tool 'missing'"))))

    test("invalid inline YAML exposes the config-load error unchanged"):
      val yaml     = "metadata: ["
      val expected = ConfigModule.loadString(yaml).left.map(ResolvePlanError.ConfigLoadFailed.apply)
      val result   = installer(ThrowingHttpTextClient()).plan(PlanRequest(ProfileInput.Yaml(yaml)))

      assert(result == expected)

    test("typed lock returns the exact normalized path and stored lock file"):
      val store   = RecordingLockFileStore()
      val target  = Path.of("consumer-api.lock.json")
      val service = installer(ThrowingHttpTextClient(), lockFileStore = store)

      val result = service.lock(LockRequest(ProfileInput.Yaml(profileYaml), target))

      result match
        case Right(report) =>
          assert(report.path == target.toAbsolutePath.normalize())
          assert(store.saved.contains(report.path -> report.lockFile))
          assert(report.lockFile.tools.map(_.name.value) == Vector("alpha", "beta"))
        case Left(error) => throw new java.lang.AssertionError(s"expected lock report, got $error")

    test("malformed legacy state path fails without state writes or downloads"):
      val stateStore = RecordingStateStore()
      val result = installer(ThrowingHttpTextClient(), stateStore = stateStore).apply(legacyOptions(
        statePath = Some("bad\u0000state")
      ))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.startsWith("state path 'bad")))
      assert(stateStore.loadCalls == 0)
      assert(stateStore.saveCalls == 0)

    test("malformed legacy lock output fails before metadata lookup or writes"):
      val metadata = CountingMetadataClient()
      val store    = RecordingLockFileStore()
      val result   = installer(
        ThrowingHttpTextClient(),
        metadataClient = metadata,
        lockFileStore = store
      ).lock(legacyOptions(), LockOptions("bad\u0000lock"))

      assert(result.status == InstallerRunStatus.Failed)
      assert(!result.lines.mkString.contains('\u0000'))
      assert(!result.lines.mkString.contains('\u001b'))
      assert(metadata.calls == 0)
      assert(store.saved.isEmpty)

    test("malformed legacy locked plan and apply fail without lock reads or writes"):
      val store   = RecordingLockFileStore()
      val service = installer(ThrowingHttpTextClient(), lockFileStore = store)
      val options = legacyOptions(lockPath = "bad\u0000lock", lockedApply = LockedApplyMode.Enabled)

      val plan  = service.plan(options)
      val apply = service.apply(options)

      assert(plan.status == InstallerRunStatus.Failed)
      assert(apply.status == InstallerRunStatus.Failed)
      assert(store.loadCalls == 0)
      assert(store.saved.isEmpty)

    test("malformed legacy config path fails with typed results instead of throwing"):
      val service = installer(
        ThrowingHttpTextClient(),
        profileSource = ProfileSource.yamlFile
      )
      val options = legacyOptions().copy(configPath = "bad\u0000config")

      assert(service.plan(options).status == InstallerRunStatus.Failed)
      assert(service.apply(options).status == InstallerRunStatus.Failed)
      assert(service.versions(options).status == InstallerRunStatus.Failed)
      assert(
        service.lock(options, LockOptions(LockOptions.defaultOutputPath)).status ==
          InstallerRunStatus.Failed
      )
      assert(ProfileSource.yamlFile.load("bad\u0000config").isLeft)

    test("SensitiveValueRedactions ignores empty strings and hides secrets in toString"):
      val secret     = "ghp_superSecretTokenValue"
      val redactions = SensitiveValueRedactions(Vector("", secret, secret))

      assert(redactions.values == Vector(secret))
      assert(redactions.redact("ok") == "ok")
      assert(redactions.redact(s"token=$secret") == "token=<redacted>")
      assert(!redactions.toString.contains(secret))

      val options = ResolutionOptions(
        Map("GH_TOKEN" -> secret, "HOME" -> "/home/dev"),
        HostPlatform("linux", "x86_64")
      )
      assert(!options.toString.contains(secret))
      assert(options.toString.contains("/home/dev"))

    test("useDefault returns callback values and propagates callback failures"):
      assert(BinaryInstaller.useDefault(_ => "alive") == "alive")
      val failure =
        try
          BinaryInstaller.useDefault(_ => throw IllegalStateException("callback failed"))
          None
        catch case error: IllegalStateException => Some(error)
      assert(failure.exists(_.getMessage == "callback failed"))

    test(
      "additive ForceInstalled, VersionTransition, and InstalledMetadata APIs are accessible to consumers"
    ):
      assert(ForceInstalled.fromFlag(false) == ForceInstalled.Disabled)
      assert(ForceInstalled.fromFlag(true) == ForceInstalled.Enabled)
      val options = legacyOptions().copy(forceInstalled = ForceInstalled.Enabled)
      assert(options.forceInstalled == ForceInstalled.Enabled)

      val alpha = ToolName.fromString("alpha") match
        case Right(value) => value
        case Left(error)  =>
          throw new java.lang.AssertionError(s"unexpected tool name error: $error")
      val installed = VersionTransition.forCompleted(alpha, None, "1.0.0")
      val updated   = VersionTransition.forCompleted(alpha, Some("1.0.0"), "2.0.0")
      val reinstall = VersionTransition.forCompleted(alpha, Some("2.0.0"), "2.0.0")
      assert(installed.outcome == VersionTransitionOutcome.Installed)
      assert(updated.outcome == VersionTransitionOutcome.Updated)
      assert(reinstall.outcome == VersionTransitionOutcome.Reinstalled)
      assert(VersionTransition.render(installed) == "alpha: none -> 1.0.0 (installed)")
      assert(VersionTransition.render(updated) == "alpha: 1.0.0 -> 2.0.0 (updated)")
      assert(VersionTransition.outcomeLabel(VersionTransitionOutcome.Skipped) == "skipped")

      val summary = new InstallerEvent.Summary(
        status = InstallerRunStatus.Succeeded,
        installed = 1,
        failed = 0,
        skipped = 0,
        stateFilePath = None,
        elapsedTime = Duration.ZERO,
        versionTransitions = Vector(installed)
      )
      assert(summary.versionTransitions == Vector(installed))
      val result = InstallerResult(
        lines = Vector.empty,
        status = InstallerRunStatus.Succeeded,
        versionTransitions = Vector(installed)
      )
      assert(result.versionTransitions == Vector(installed))

      val digest = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val fileEntry       = InstalledFileChecksum("bin/alpha", digest)
      val metadata        = InstalledMetadata("1.0.0", digest, Vector(fileEntry))
      val renderedVersion = InstalledMetadata.renderVersionFile(metadata.version)
      val renderedSums    =
        InstalledMetadata.renderChecksumFile(metadata.artifactSha256, metadata.fileChecksums)
      assert(metadata.installSpecSha256 == None)
      assert(InstalledMetadata.parseVersionFile(renderedVersion) == Some("1.0.0"))
      assert(InstalledMetadata.parseChecksumFile(renderedSums) == Some(digest -> Vector(fileEntry)))
      assert(InstalledMetadata.parseMetadataFiles(renderedVersion, renderedSums) == Some(metadata))
      assert(InstalledMetadata.metadataFileNames ==
        Set(".binstaller-version", ".binstaller-checksum"))

      // The install-spec digest is deterministic per resolved tool and round-trips through the
      // public codec; parseChecksumFile keeps its two-value result.
      val installSpecs = installSpecsByTool(testResolutionOptions)
      assert(installSpecsByTool(testResolutionOptions) == installSpecs)
      assert(installSpecs.keySet == Set("alpha", "beta"))
      assert(installSpecs("alpha") != installSpecs("beta"))
      val alphaSpec     = installSpecs("alpha")
      val renderedSpecd = InstalledMetadata.renderChecksumFile(
        metadata.artifactSha256,
        metadata.fileChecksums,
        Some(alphaSpec)
      )
      assert(renderedSpecd.contains(s"# install-spec-sha256: ${alphaSpec.value}\n"))
      assert(InstalledMetadata.parseChecksumFile(renderedSpecd) ==
        Some(digest -> Vector(fileEntry)))
      assert(InstalledMetadata.parseMetadataFiles(renderedVersion, renderedSpecd) ==
        Some(metadata.copy(installSpecSha256 = Some(alphaSpec))))

    test("external CommandExecutor can write and redact CommandInput.SecretLine"):
      val secretValue = "sudo-secret-pass-42"
      val secret      = SecretText.fromString(secretValue)
      val input       = CommandInput.SecretLine(secret)
      var captured    = ""
      val executor    = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          val buffer = java.io.ByteArrayOutputStream()
          spec.input.writeTo(buffer)
          captured = buffer.toString(java.nio.charset.StandardCharsets.UTF_8)
          val redacted = spec.input.redact(CommandOutput(
            stdout = s"echo $secretValue ok",
            stderr = s"err $secretValue"
          ))
          Left(CommandExecutionError(
            spec,
            spec.input.redact(s"bad $secretValue"),
            Some(1),
            redacted
          ))

      val spec = CommandSpec(Vector("sudo", "-S", "true"), Path.of("."), Map.empty, input)
      executor.run(spec) match
        case Left(error) =>
          assert(captured == s"$secretValue\n")
          assert(error.message == "bad <redacted>")
          assert(error.output.stdout == "echo <redacted> ok")
          assert(error.output.stderr == "err <redacted>")
          assert(secret.toString == "<redacted>")
        case Right(()) => throw new java.lang.AssertionError("expected CommandExecutionError")

    test("PlanResolver.resolve accepts ToolSelection directly on a BinaryDistributionProfile"):
      val profile = ConfigModule.loadString(profileYaml) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected load error: $error")
      val options = ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64"))
      val result  = PlanResolver.resolve(
        profile,
        options,
        ThrowingHttpTextClient(),
        ToolSelection(Vector("alpha"), Vector.empty)
      )
      result match
        case Right(plan) => assert(plan.tools.map(_.name.value) == Vector("alpha"))
        case Left(error) =>
          throw new java.lang.AssertionError(s"expected resolved plan, got $error")

    test(
      "SudoPassword hides secret fields, ExecutableInstallMode validates octal, and resource scopes work"
    ):
      val password = SudoPassword.fromString("top-secret")
      assert(password.toString == "<redacted>")
      assert(!password.isInstanceOf[java.io.Serializable])
      assert(!password.isInstanceOf[Product])

      assert(ExecutableInstallMode.fromString("0755") == Right(ExecutableInstallMode.default))
      assert(ExecutableInstallMode.fromString("not-octal").isLeft)
      assert(VersionSummaryRow.header.packageName == "package")
      val sampleRows = Vector(
        VersionSummaryRow.header,
        VersionSummaryRow("kubectl", "v1.34.0", NewerVersionStatus.UpToDate),
        VersionSummaryRow("helm", "v3.18.0", NewerVersionStatus.Available("v3.19.0")),
        VersionSummaryRow("jq", "1.7", NewerVersionStatus.Unknown)
      )
      val layout = VersionSummaryRow.layoutFor(sampleRows)
      assert(
        VersionSummaryRow.renderPlainRow(VersionSummaryRow.header, layout) ==
          "package  version  newer version"
      )
      assert(
        VersionSummaryRow.renderPlainRow(sampleRows(1), layout) ==
          "kubectl  v1.34.0  -"
      )
      assert(
        VersionSummaryRow.renderPlainRow(sampleRows(2), layout) ==
          "helm     v3.18.0  v3.19.0"
      )
      assert(
        VersionSummaryRow.renderPlainRow(sampleRows(3), layout) ==
          "jq       1.7      ?"
      )

      assert(BinaryInstaller.useDefault(SudoCredentialProvider.unavailable)(_ => "ok") == "ok")
      assert(DirectBinaryInstaller.useDefault(_ => "ok") == "ok")
      assert(BinaryDownloadClient.useJdk(_ => "ok") == "ok")
      assert(BinaryDownloadClient.useJdk(BinaryDownloadLimits.default)(_ => "ok") == "ok")
      assert(HttpTextClient.useJdk(_ => "ok") == "ok")
      assert(BinaryMetadataClient.useJdk(_ => "ok") == "ok")
      assert(BinaryMetadataClient.useJdk(BinaryDownloadLimits.default)(_ => "ok") == "ok")
      assert(BinaryDownloadLimits.validated(1024L, Duration.ofSeconds(10)).isRight)
      assert(BinaryDownloadLimits.validated(0L, Duration.ofSeconds(10)).isLeft)

    test(
      "HostPlatform aliases, CommandSpec redaction, and VersionTransition scrubbing work via public API"
    ):
      val whenYaml = """apiVersion: binstaller.io/v1alpha1
                       |kind: BinaryDistributionProfile
                       |metadata:
                       |  name: alias-test
                       |spec:
                       |  policy:
                       |    appsDir: /tmp/apps
                       |  vars: {}
                       |  versions:
                       |    alpha: "1.0.0"
                       |  plan:
                       |    - name: alpha
                       |      kind: binary-tool
                       |      when:
                       |        os:
                       |          family: darwin
                       |        architecture: arm64
                       |      spec:
                       |        versionRef: alpha
                       |        installDir: /tmp/apps/alpha
                       |        download:
                       |          url: https://example.invalid/alpha
                       |          filename: alpha
                       |        executables:
                       |          - path: bin/alpha
                       |""".stripMargin
      assert(HostPlatform.normalized("macos", "aarch64") == HostPlatform("darwin", "arm64"))
      val resolved = BinaryInstaller.useWith(
        resolutionOptions = ResolutionOptions(Map.empty, HostPlatform("macos", "aarch64")),
        profileSource = ProfileSource.yamlText(whenYaml)
      )(_.plan(PlanRequest(ProfileInput.Yaml(whenYaml))))
      assert(resolved.map(_.tools.map(_.name.value)) == Right(Vector("alpha")))

      val secret = "consumer-secret-env"
      val spec   = CommandSpec(Vector("echo"), Path.of("/tmp"), Map("SECRET_KEY" -> secret))
      assert(!spec.toString.contains(secret))
      assert(!CommandExecutionError(spec, "failed", Some(1)).toString.contains(secret))

      val transition = VersionTransition(
        ToolName.fromString("alpha").toOption.get,
        Some("1.0\u001b[31m\nspoof"),
        "2.0",
        VersionTransitionOutcome.Updated
      )
      val rendered = VersionTransition.render(transition)
      assert(!rendered.contains("\u001b"))
      assert(!rendered.contains("\n"))

    test("BinaryInstaller.useWith supports customized boundaries with a shared managed HttpClient"):
      val store      = RecordingLockFileStore()
      val stateStore = RecordingStateStore()
      val options    = ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64"))
      val limits     =
        BinaryDownloadLimits(maxBytes = 1024L * 1024L, bodyTimeout = Duration.ofMinutes(5))

      val planned = BinaryInstaller.useWith(
        sudoCredentials = SudoCredentialProvider.unavailable,
        stateStore = stateStore,
        lockFileStore = store,
        resolutionOptions = options,
        profileSource = ProfileSource.yamlText(profileYaml),
        downloadLimits = limits
      ): installer =>
        installer.plan(PlanRequest(
          ProfileInput.Yaml(profileYaml),
          ToolSelection(Vector("alpha"), Vector.empty)
        ))

      planned match
        case Right(plan) => assert(plan.tools.map(_.name.value) == Vector("alpha"))
        case Left(error) =>
          throw new java.lang.AssertionError(s"expected resolved plan from useWith, got $error")

      val observer: InstallerEventObserver = _ => ()
      observer.onDownloadFailed(
        ToolName.fromString("alpha").toOption.get,
        "https://example.invalid/alpha",
        "timeout"
      )
      observer.onDownloadCancelled(ToolName.fromString("alpha").toOption.get)

    test("BinaryDownloadArtifact supports scala.util.Using.resource cleanup via AutoCloseable"):
      val tempFile = java.nio.file.Files.createTempFile("binstaller-consumer-artifact-", ".bin")
      try
        java.nio.file.Files.writeString(tempFile, "payload")
        val artifact = BinaryDownloadArtifact(
          path = tempFile,
          provenance = UrlProvenance.direct("https://example.invalid/alpha"),
          sha256 = Sha256Digest.fromString(checksum).toOption.get,
          sizeBytes = 7L
        )

        val observedSize = scala.util.Using.resource(artifact): managed =>
          assert(java.nio.file.Files.exists(managed.path))
          managed.sizeBytes

        assert(observedSize == 7L)
        assert(!java.nio.file.Files.exists(tempFile))
        // Repeated close/discard calls remain idempotent.
        artifact.close()
        artifact.discard()

        // Null-path artifacts never throw NullPointerException during close/discard cleanup.
        val nullPathArtifact = BinaryDownloadArtifact(
          path = null,
          provenance = UrlProvenance.direct("https://example.invalid/null-path"),
          sha256 = Sha256Digest.fromString(checksum).toOption.get,
          sizeBytes = 0L
        )
        scala.util.Using.resource(nullPathArtifact)(_ => ())
        nullPathArtifact.close()
        nullPathArtifact.discard()
      finally
        val _ = java.nio.file.Files.deleteIfExists(tempFile)

    test("InstallFileSystem.nio accepts an injectable warning sink for BinaryInstaller.useWith"):
      val warnings = scala.collection.mutable.ArrayBuffer.empty[String]
      val nioFs    = InstallFileSystem.nio(msg => { val _ = warnings += msg })
      val digest   = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val installSpecs  = installSpecsByTool(testResolutionOptions)
      var metadataReads = 0
      val spyFs         = new DelegatingInstallFileSystem(nioFs):
        override def isSymbolicLink(path: Path): Boolean                    = false
        override def isRegularFile(path: Path): Boolean                     = true
        override def readInstalledVersion(installDir: Path): Option[String] =
          metadataReads += 1
          val _ = super.readInstalledVersion(installDir)
          if installDir.toString.endsWith("/alpha") then Some("1.0.0") else Some("2.0.0")
        override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
          val (name, ver) =
            if installDir.toString.endsWith("/alpha") then ("alpha", "1.0.0") else ("beta", "2.0.0")
          Some(InstalledMetadata(
            ver,
            digest,
            Vector(InstalledFileChecksum(s"bin/$name", digest)),
            installSpecs.get(name)
          ))
        override def verifyInstalledChecksums(installDir: Path, meta: InstalledMetadata): Boolean =
          true

      BinaryInstaller.useWith(
        stateStore = RecordingStateStore(),
        lockFileStore = RecordingLockFileStore(),
        resolutionOptions = testResolutionOptions,
        fileSystem = spyFs,
        profileSource = ProfileSource.yamlText(profileYaml)
      ): service =>
        val planned = service.plan(PlanRequest(
          ProfileInput.Yaml(profileYaml),
          ToolSelection(Vector("alpha"), Vector.empty)
        ))
        assert(planned.isRight)

        val applied = service.apply(legacyOptions())
        assert(applied.status == InstallerRunStatus.Succeeded)
        assert(applied.skippedTools == 2)
      assert(metadataReads >= 2)
      assert(warnings.isEmpty)

    test(
      "relative lock path round-trips across lock and --locked plan with Map-backed LockFileStore"
    ):
      val backing  = scala.collection.mutable.HashMap.empty[Path, LockFile]
      val mapStore = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] =
          backing.get(path).toRight(LockFileError.Missing(path))
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
          val _ = backing.put(path, lockFile)
          Right(())

      val service = installer(ThrowingHttpTextClient(), lockFileStore = mapStore)
      val relPath = Path.of("relative-map-store.lock.json")
      val locked  = service.lock(LockRequest(ProfileInput.Yaml(profileYaml), relPath))
      assert(locked.isRight)
      assert(backing.contains(relPath.toAbsolutePath.normalize()))

      val planned = service.plan(legacyOptions(
        lockPath = relPath.toString,
        lockedApply = LockedApplyMode.Enabled
      ))
      assert(planned.status == InstallerRunStatus.Succeeded)

    test(
      "InstallerEventObserver.fromDownloadProgress preserves none fast path and public validators handle null"
    ):
      assert(
        InstallerEventObserver.fromDownloadProgress(BinaryDownloadProgressObserver.none) eq
          InstallerEventObserver.none
      )
      assert(Sha256Digest.fromString(null).isLeft)
      assert(ToolName.fromString(null).isLeft)
      assert(ExecutableInstallMode.fromString(null).isLeft)
      assert(RelativeInstallPath.fromString(null).isLeft)
      assert(ConfigModule.loadString(null).isLeft)

    test(
      "SecretText and SudoPassword support AutoCloseable, fail closed after destroy, and CommandExecutionError.toString redacts secrets"
    ):
      val secretValue = "super-secret-cmd-pass"
      val secret      = SecretText.fromString(secretValue)
      val spec        = CommandSpec(
        Vector("sudo", "-S", "ln"),
        Path.of("/tmp"),
        Map("PATH" -> "/usr/bin"),
        CommandInput.SecretLine(secret)
      )
      val error = CommandExecutionError(
        spec,
        s"err $secretValue\u001b[31m\nforged",
        Some(1),
        CommandOutput(s"out $secretValue", s"err $secretValue\u001b[32m")
      )
      val rendered = error.toString
      assert(!rendered.contains(secretValue))
      assert(!rendered.contains("\u001b"))
      assert(!rendered.contains("\n"))
      assert(rendered.contains("<redacted>"))

      val password = SudoPassword.fromString(secretValue)
      assert(password.isInstanceOf[AutoCloseable])
      assert(secret.isInstanceOf[AutoCloseable])
      scala.util.Using.resource(password)(_ => ())
      password.destroy() // idempotent

      scala.util.Using.resource(secret)(_ => ())
      secret.destroy() // idempotent
      val nulText = "\u0000" * secretValue.length
      assert(secret.redact(nulText) == nulText)
      val writeAfterDestroy =
        try
          secret.writeLineTo(java.io.ByteArrayOutputStream())
          false
        catch case _: IllegalStateException => true
      assert(writeAfterDestroy)

    test("unified error rendering and deterministic scrubbed ResolutionOptions.toString"):
      val tool = ToolName.fromString("alpha").toOption.get
      val err  = ToolInstallError.MissingExecutable(tool, "bin/alpha")
      assert(ToolInstallError.render(err).contains("bin/alpha"))

      val secret     = "version-secret-token"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val transition = VersionTransition(
        tool,
        Some(s"1.0-$secret"),
        s"2.0-$secret",
        VersionTransitionOutcome.Updated
      )
      val rendered = VersionTransition.render(transition, redactions)
      assert(!rendered.contains(secret))
      assert(rendered == "alpha: 1.0-<redacted> -> 2.0-<redacted> (updated)")

      val options = ResolutionOptions(
        Map("Z_VAR" -> "z", "A_VAR" -> "a\nline", "B_TOKEN" -> secret, "K\u001b[31m" -> "v"),
        HostPlatform("linux", "amd64")
      )
      val renderedOpts = options.toString
      assert(!renderedOpts.contains(secret))
      assert(!renderedOpts.contains("\u001b"))
      assert(!renderedOpts.contains("\n"))
      assert(renderedOpts.indexOf("A_VAR -> a line") <
        renderedOpts.indexOf("B_TOKEN -> <redacted>"))
      assert(renderedOpts.indexOf("B_TOKEN -> <redacted>") < renderedOpts.indexOf("Z_VAR -> z"))

    test("lock validates null and root output paths before any HTTP or metadata calls"):
      val http     = ThrowingHttpTextClient()
      val metadata = CountingMetadataClient()
      val store    = RecordingLockFileStore()
      val service  = installer(http, metadataClient = metadata, lockFileStore = store)

      val nullTyped = service.lock(LockRequest(ProfileInput.Yaml(profileYaml), null))
      assert(nullTyped match
        case Left(LockCommandError.InvalidPath("<null>", msg)) => msg.contains("must not be null")
        case other => throw new java.lang.AssertionError(s"unexpected: $other"))

      val rootTyped = service.lock(LockRequest(ProfileInput.Yaml(profileYaml), Path.of("/")))
      assert(rootTyped match
        case Left(LockCommandError.InvalidPath(_, msg)) => msg.contains("must name a file")
        case other => throw new java.lang.AssertionError(s"unexpected: $other"))

      val nullLegacy = service.lock(legacyOptions(), LockOptions(null))
      assert(nullLegacy.status == InstallerRunStatus.Failed)
      assert(nullLegacy.lines.exists(_.contains("must not be null")))

      val rootLegacy = service.lock(legacyOptions(), LockOptions("/"))
      assert(rootLegacy.status == InstallerRunStatus.Failed)
      assert(rootLegacy.lines.exists(_.contains("must name a file")))

      val nullLockedApply = service.plan(legacyOptions(
        lockPath = null,
        lockedApply = LockedApplyMode.Enabled
      ))
      assert(nullLockedApply.status == InstallerRunStatus.Failed)
      assert(nullLockedApply.lines.exists(_.contains("must not be null")))

      assert(http.calls == 0)
      assert(metadata.calls == 0)
      assert(store.loadCalls == 0)
      assert(store.saved.isEmpty)

    test("public parsers, normalizers, redaction, and error renderers handle null and scrubbing"):
      assert(binstaller.config.HostVocabulary.osFamily(null).isEmpty)
      assert(binstaller.config.HostVocabulary.hostOsFamily(null).isEmpty)
      assert(binstaller.config.HostVocabulary.architecture(null).isEmpty)
      assert(HostPlatform.normalizeOs(null) == "")
      assert(HostPlatform.normalizeArchitecture(null) == "")
      assert(InstalledMetadata.parseVersionFile(null).isEmpty)
      assert(InstalledMetadata.parseChecksumFile(null).isEmpty)

      val redactions = SensitiveValueRedactions(Vector(null, "", "top-secret"))
      assert(redactions.values == Vector("top-secret"))
      assert(SensitiveValueRedactions(null).values.isEmpty)

      val activeSecret = SecretText.fromString("top-secret")
      assert(activeSecret.redact(null) == null)
      activeSecret.destroy()
      assert(activeSecret.redact(null) == null)

      def expectNullArg(op: => Any): Unit =
        val caught =
          try
            val _ = op
            None
          catch case e: NullPointerException => Option(e.getMessage)
        assert(caught.exists(_.contains("must not be null")))

      expectNullArg(SecretText.fromString(null))
      expectNullArg(SecretText.fromChars(null))
      expectNullArg(SecretText.fromString("x").writeLineTo(null))
      expectNullArg(SudoPassword.fromString(null))
      expectNullArg(SudoPassword.fromChars(null))

      val stateErr = ApplyStateError.IncompatibleState(
        Path.of("state.json"),
        "expected",
        "actual-top-secret\u001b[31m\u202e",
        "fp1",
        "fp2-top-secret"
      )
      val renderedState1 = ApplyStateError.render(stateErr)
      assert(!renderedState1.contains("\u001b") && !renderedState1.contains("\u202e"))
      val renderedState2 = ApplyStateError.render(stateErr, redactions)
      assert(!renderedState2.contains("top-secret") && renderedState2.contains("<redacted>"))

      val lockErr = LockFileError.DecodeFailed(
        Path.of("binstaller.lock.json"),
        "bad token top-secret\u001b[31m\u202e"
      )
      val renderedLock1 = LockFileError.render(lockErr)
      assert(!renderedLock1.contains("\u001b") && !renderedLock1.contains("\u202e"))
      val renderedLock2 = LockFileError.render(lockErr, redactions)
      assert(!renderedLock2.contains("top-secret") && renderedLock2.contains("<redacted>"))

      // Public .jdk factories reject invalid/blocked URLs cleanly without throwing.
      assert(
        BinaryDownloadClient.jdk.downloadArtifactWithProvenance("http://example.invalid/a").isLeft
      )
      assert(BinaryMetadataClient.jdk.metadata("http://example.invalid/a").isLeft)
      assert(HttpTextClient.jdk.getTextWithProvenance("http://example.invalid/a").isLeft)

    test("BinaryInstallerConfig and BinaryInstaller.use reject null boundaries fail-fast"):
      val cfg                            = BinaryInstallerConfig.default
      def expectNpe(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(err.getMessage != null && err.getMessage.contains("must not be null"))

      expectNpe(cfg.withSudoCredentials(null))
      expectNpe(cfg.withStateStore(null))
      expectNpe(cfg.withLockFileStore(null))
      expectNpe(cfg.withResolutionOptions(null))
      expectNpe(cfg.withProfileSource(null))
      expectNpe(cfg.withFileSystem(null))
      expectNpe(cfg.withCommandExecutor(null))
      expectNpe(cfg.withDownloadLimits(null))
      expectNpe(BinaryInstaller.use(null)(_ => ()))
      expectNpe(BinaryInstaller.use(cfg)(null))
      expectNpe(BinaryInstaller.useWith(
        resolutionOptions = testResolutionOptions,
        fileSystem = null
      )(_ => ()))

    test("BinaryInstallerConfig.default.with* wires custom boundaries into BinaryInstaller.use"):
      val digest = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val stateStore = RecordingStateStore()
      val lockStore  = RecordingLockFileStore()
      val resOptions =
        ResolutionOptions(Map("APP_ROOT" -> "/opt/apps"), HostPlatform("linux", "x86_64"))
      val limits = BinaryDownloadLimits.validated(1024L * 1024L, Duration.ofSeconds(15)) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected limits error: $error")
      val commandExecutor = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] = Right(())
      val profileSource = ProfileSource.yamlText(profileYaml)
      val installSpecs  = installSpecsByTool(resOptions)
      var versionReads  = 0
      val skipFs        = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def isSymbolicLink(path: Path): Boolean                    = false
        override def isRegularFile(path: Path): Boolean                     = true
        override def readInstalledVersion(installDir: Path): Option[String] =
          versionReads += 1
          if installDir.toString.endsWith("/alpha") then Some("1.0.0") else Some("2.0.0")
        override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
          val (name, ver) =
            if installDir.toString.endsWith("/alpha") then ("alpha", "1.0.0") else ("beta", "2.0.0")
          Some(InstalledMetadata(
            ver,
            digest,
            Vector(InstalledFileChecksum(s"bin/$name", digest)),
            installSpecs.get(name)
          ))
        override def verifyInstalledChecksums(installDir: Path, meta: InstalledMetadata): Boolean =
          true

      val config = BinaryInstallerConfig.default
        .withSudoCredentials(SudoCredentialProvider.unavailable)
        .withStateStore(stateStore)
        .withLockFileStore(lockStore)
        .withResolutionOptions(resOptions)
        .withProfileSource(profileSource)
        .withFileSystem(skipFs)
        .withCommandExecutor(commandExecutor)
        .withDownloadLimits(limits)

      assert(config.sudoCredentials == SudoCredentialProvider.unavailable)
      assert(config.stateStore == stateStore)
      assert(config.lockFileStore == lockStore)
      assert(config.resolutionOptions == resOptions)
      assert(config.profileSource == profileSource)
      assert(config.fileSystem == skipFs)
      assert(config.commandExecutor == commandExecutor)
      assert(config.downloadLimits == limits)

      val equivalent = BinaryInstallerConfig.default
        .withSudoCredentials(SudoCredentialProvider.unavailable)
        .withStateStore(stateStore)
        .withLockFileStore(lockStore)
        .withResolutionOptions(resOptions)
        .withProfileSource(profileSource)
        .withFileSystem(skipFs)
        .withCommandExecutor(commandExecutor)
        .withDownloadLimits(limits)
      assert(config == equivalent)
      assert(config.hashCode() == equivalent.hashCode())

      BinaryInstaller.use(config): service =>
        val planned = service.plan(legacyOptions())
        assert(planned.status == InstallerRunStatus.Succeeded)
        assert(planned.lines.exists(_.contains("alpha")))
        assert(planned.lines.exists(_.contains("beta")))

        val typedPlan = service.plan(PlanRequest(
          ProfileInput.Yaml(profileYaml),
          ToolSelection(Vector("beta"), Vector.empty)
        ))
        assert(typedPlan.map(_.tools.map(_.name.value)) == Right(Vector("beta")))

        // Pre-installed skip proves the configured fileSystem + profileSource run without HTTP.
        val applied = service.apply(legacyOptions())
        assert(applied.status == InstallerRunStatus.Succeeded)
        assert(applied.skippedTools == 2)
        assert(versionReads >= 2)

    test(
      "consumer subclass of DelegatingInstallFileSystem forwards overridden and inherited methods"
    ):
      val calls       = scala.collection.mutable.ArrayBuffer.empty[String]
      val target      = Path.of("/virtual/consumer/install")
      val stage       = StagedInstall(Path.of("/virtual/consumer/stage"), target)
      val digestValue = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val meta    = InstalledMetadata("1.0.0", digestValue, Vector.empty)
      val archive = ResolvedArchive(
        ArchiveSpec(ArchiveType.TarGz, ArchiveExtract(Vector.empty, Vector.empty)),
        Vector.empty,
        Vector.empty
      )
      val inner = new InstallFileSystem:
        override def stageDirectBinaryFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            executablePath: String,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          val _ = calls += "stageDirectBinaryFromFile"
          Right(stage)
        override def stageArchiveFromFile(
            installDir: Path,
            createDirectories: Vector[String],
            archive: ResolvedArchive,
            artifact: Path
        ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
          val _ = calls += "stageArchiveFromFile"
          Right(stage)
        override def isRegularFile(path: Path): Boolean =
          val _ = calls += "isRegularFile"
          true
        override def isDirectory(path: Path): Boolean =
          val _ = calls += "isDirectory"
          true
        override def isSymbolicLink(path: Path): Boolean =
          val _ = calls += "isSymbolicLink"
          false
        override def existsNonSymlink(path: Path): Boolean =
          val _ = calls += "existsNonSymlink"
          true
        override def symlinkTarget(path: Path): Option[Path] =
          val _ = calls += "symlinkTarget"
          Some(target)
        override def posixPermissions(path: Path): Option[Set[PosixFilePermission]] =
          val _ = calls += "posixPermissions"
          Some(Set.empty)
        override def createLocalSymlink(
            installRoot: Path,
            path: Path,
            target: Path
        ): Either[String, Unit] =
          val _ = calls += "createLocalSymlink"
          Right(())
        override def applyExecutableModes(
            stagedInstall: StagedInstall,
            executables: Vector[ExecutableModeRequest]
        ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] =
          val _ = calls += "applyExecutableModes"
          Right(())
        override def replaceInstall(
            stagedInstall: StagedInstall
        ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
          val _ = calls += "replaceInstall"
          Right(())
        override def discardStaged(stagedInstall: StagedInstall): Unit =
          val _ = calls += "discardStaged"
        override def writeInstalledMetadata(
            stagedInstall: StagedInstall,
            version: String,
            artifactSha256: Sha256Digest,
            installSpecSha256: Sha256Digest
        ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] =
          val _ = calls += "writeInstalledMetadata"
          Right(meta.copy(installSpecSha256 = Some(installSpecSha256)))
        override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
          val _ = calls += "readInstalledMetadata"
          Some(meta)
        override def readInstalledVersion(installDir: Path): Option[String] =
          val _ = calls += "readInstalledVersion"
          Some("1.0.0")
        override def verifyInstalledChecksums(
            installDir: Path,
            metadata: InstalledMetadata
        ): Boolean =
          val _ = calls += "verifyInstalledChecksums"
          true
        override def hasInstalledMetadata(installDir: Path): Boolean =
          val _ = calls += "hasInstalledMetadata"
          true

      val decorator = ConsumerDecorator(inner)
      assert(decorator.stageDirectBinaryFromFile(target, Vector.empty, "bin/a", target) ==
        Right(stage))
      assert(decorator.stageArchiveFromFile(target, Vector.empty, archive, target) == Right(stage))
      assert(decorator.isRegularFile(target))
      assert(decorator.isDirectory(target))
      assert(!decorator.isSymbolicLink(target))
      assert(decorator.existsNonSymlink(target))
      assert(decorator.symlinkTarget(target) == Some(target))
      assert(decorator.posixPermissions(target) == Some(Set.empty))
      assert(decorator.createLocalSymlink(target, target.resolve("link"), target) == Right(()))
      assert(decorator.applyExecutableModes(stage, Vector.empty) == Right(()))
      assert(decorator.replaceInstall(stage) == Right(()))
      decorator.discardStaged(stage)
      // Echoing the spec digest back proves the decorator forwards all four arguments.
      val specValue = Sha256Digest.fromString("b" * 64).toOption.get
      assert(decorator.writeInstalledMetadata(stage, "1.0.0", digestValue, specValue) ==
        Right(meta.copy(installSpecSha256 = Some(specValue))))
      assert(decorator.readInstalledMetadata(target) == Some(meta))
      assert(decorator.readInstalledVersion(target) == Some("1.0.0"))
      assert(decorator.verifyInstalledChecksums(target, meta))
      assert(decorator.hasInstalledMetadata(target))
      assert(decorator.overriddenVersionCalls == 1)
      assert(calls.toVector == Vector(
        "stageDirectBinaryFromFile",
        "stageArchiveFromFile",
        "isRegularFile",
        "isDirectory",
        "isSymbolicLink",
        "existsNonSymlink",
        "symlinkTarget",
        "posixPermissions",
        "createLocalSymlink",
        "applyExecutableModes",
        "replaceInstall",
        "discardStaged",
        "writeInstalledMetadata",
        "readInstalledMetadata",
        "readInstalledVersion",
        "verifyInstalledChecksums",
        "hasInstalledMetadata"
      ))

    test(
      "BinaryDistributionProfile.validated constructs profiles consumable by PlanResolver.resolve"
    ):
      val digest = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val toolName = ToolName.fromString("gamma") match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected tool name: $error")
      val mode = ExecutableMode.fromString("0755") match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected mode: $error")
      val metadata = ManifestMetadata("programmatic-profile", Map.empty, Map.empty)
      val policy   = InstallPolicy(
        mode = PolicyMode.Strict,
        continueOnError = PolicyOverride.Disabled,
        appsDir = "/tmp/binstaller-consumer-api/apps",
        allowSudoSymlinks = PolicyOverride.Disabled,
        allowDynamicLatestUrls = None,
        allowMissingChecksums = None,
        stateFile = None
      )
      val entry = PlanEntry(
        name = toolName,
        kind = PlanKind.BinaryTool,
        description = Some("programmatic tool"),
        when = None,
        spec = BinaryToolSpec(
          versionRef = "gamma",
          installDir = "${appsDir}/gamma",
          createDirectories = Vector("var/cache"),
          download = DownloadSpec(
            url = "https://example.invalid/gamma-${version}",
            filename = "gamma-${version}",
            checksum = Some(ChecksumSpec(ChecksumAlgorithm.Sha256, digest)),
            archive = None
          ),
          executables = Vector(ExecutableSpec("bin/gamma", Some(mode))),
          symlinks = Vector.empty
        )
      )

      val validSpec = ProfileSpec(
        policy = policy,
        vars = Map.empty,
        versions = Map("gamma" -> VersionSource.Pinned("3.2.1")),
        plan = Vector(entry)
      )
      val validProfile = BinaryDistributionProfile.validated(
        apiVersion = ApiVersion.V1Alpha1,
        kind = ManifestKind.BinaryDistributionProfile,
        metadata = metadata,
        spec = validSpec
      )
      validProfile match
        case Left(errors) =>
          throw new java.lang.AssertionError(s"expected valid profile, got $errors")
        case Right(profile) =>
          val resolved = PlanResolver.resolve(
            profile,
            ResolutionOptions(Map.empty, HostPlatform("linux", "x86_64")),
            ThrowingHttpTextClient()
          )
          resolved match
            case Left(error) =>
              throw new java.lang.AssertionError(s"expected resolved plan, got $error")
            case Right(plan) =>
              assert(plan.tools.size == 1)
              val tool = plan.tools.head
              assert(tool.name == toolName)
              assert(tool.version == ResolvedVersion.Concrete("3.2.1"))
              assert(tool.installDir == "/tmp/binstaller-consumer-api/apps/gamma")
              assert(tool.download.url == "https://example.invalid/gamma-3.2.1")
              assert(tool.download.checksum.map(_.value) == Some(digest))
              assert(tool.createDirectories == Vector("var/cache"))

      // Cross-field invariant violation (missing versionRef) fails validation cleanly.
      val invalidProfile = BinaryDistributionProfile.validated(
        apiVersion = ApiVersion.V1Alpha1,
        kind = ManifestKind.BinaryDistributionProfile,
        metadata = metadata,
        spec = ProfileSpec(
          policy = policy,
          vars = Map.empty,
          versions = Map.empty,
          plan = Vector(entry)
        )
      )
      assert(invalidProfile.left.exists(_.exists(_.path.contains("versionRef"))))

      // Null fields and blank required strings fail cleanly as Left(Vector[ValidationError]).
      assert(BinaryDistributionProfile.validated(null, null, metadata, validSpec).isLeft)
      assert(BinaryDistributionProfile.validated(
        ApiVersion.V1Alpha1,
        ManifestKind.BinaryDistributionProfile,
        null,
        null
      ).isLeft)
      assert(BinaryDistributionProfile.validated(
        ApiVersion.V1Alpha1,
        ManifestKind.BinaryDistributionProfile,
        metadata,
        validSpec.copy(policy = policy.copy(appsDir = " "))
      ).left.exists(_.exists(_.path == "spec.policy.appsDir")))

    test(
      "ProfileSource, HttpsUrl, RenderSafety, stores, toString redaction, and wiring factories handle nulls safely"
    ):
      // ProfileSource & HttpsUrl null handling.
      assert(
        ProfileSource.yamlFile.load(null: ProfileInput) ==
          Left(binstaller.config.ConfigLoadError.ParseFailed("profile input must not be null"))
      )
      assert(
        ProfileSource.yamlText(profileYaml).load(null: ProfileInput) ==
          Left(binstaller.config.ConfigLoadError.ParseFailed("profile input must not be null"))
      )
      assert(
        ProfileSource.yamlFile.load(null: String) ==
          Left(binstaller.config.ConfigLoadError.ParseFailed("config path must not be null"))
      )
      assert(HttpsUrl.fromString(null) == Left("URL must not be null"))

      val svc = installer(ThrowingHttpTextClient())
      assert(svc.plan(PlanRequest(null)) ==
        Left(ResolvePlanError.ConfigLoadFailed(
          binstaller.config.ConfigLoadError.ParseFailed("profile input must not be null")
        )))
      assert(svc.lock(LockRequest(null, Path.of("/tmp/consumer-null.lock.json"))) ==
        Left(LockCommandError.ResolutionFailed(
          ResolvePlanError.ConfigLoadFailed(
            binstaller.config.ConfigLoadError.ParseFailed("profile input must not be null")
          )
        )))

      // RenderSafety & SensitiveValueRedactions null handling + plan/apply parity on configPath = null.
      val redactions = SensitiveValueRedactions(Vector("top-secret-val"))
      assert(redactions.redact(null) == null)
      assert(SensitiveValueRedactions.empty.redact(null) == null)
      assert(RenderSafety.display(null) == "")
      assert(RenderSafety.display("ok", null) == "ok")
      assert(RenderSafety.displayLines(null) == Vector.empty)
      assert(RenderSafety.terminalLine(null) == "")
      assert(RenderSafety.envValue("HOME", null) == "")
      assert(RenderSafety.envValue(null, "secret") == "<redacted>")

      val observedEvents = scala.collection.mutable.ArrayBuffer.empty[InstallerEvent]
      val nullPathOpts   = legacyOptions().copy(configPath = null)
      val fileService = installer(ThrowingHttpTextClient(), profileSource = ProfileSource.yamlFile)
      val planNullRes =
        fileService.planWithEvents(nullPathOpts, event => { val _ = observedEvents += event })
      val applyNullRes = fileService.apply(nullPathOpts)
      assert(planNullRes.status == InstallerRunStatus.Failed)
      assert(applyNullRes.status == InstallerRunStatus.Failed)
      assert(observedEvents.exists {
        case InstallerEvent.ResolvingStarted("<null>", _) => true
        case _                                            => false
      })
      assert(observedEvents.exists {
        case InstallerEvent.Summary(InstallerRunStatus.Failed, _, _, _, _, _, _) => true
        case _                                                                   => false
      })

      // LockFileStore.nio & ApplyStateStore.nio null boundaries.
      val tempDir = java.nio.file.Files.createTempDirectory("binstaller-consumer-null-stores")
      try
        assert(LockFileStore.nio.load(null) ==
          Left(LockFileError.ReadFailed(null, "lock path must not be null")))
        assert(LockFileStore.nio.save(null, null) ==
          Left(LockFileError.WriteFailed(null, "lock path must not be null")))
        val lockTarget = tempDir.resolve("a.lock.json").toAbsolutePath.normalize()
        assert(LockFileStore.nio.save(lockTarget, null) ==
          Left(LockFileError.WriteFailed(lockTarget, "lock file must not be null")))

        val stateNpe = assertThrows[NullPointerException] { val _ = ApplyStateStore.nio(null) }
        assert(stateNpe.getMessage.contains("state directory must not be null"))
        val stateStore = ApplyStateStore.nio(tempDir)
        assert(stateStore.load(null) ==
          Left(ApplyStateError.ReadFailed(null, "state path must not be null")))
        assert(stateStore.save(null, null) ==
          Left(ApplyStateError.WriteFailed(null, "state path must not be null")))
        val stateTarget = tempDir.resolve("a.state.json")
        assert(stateStore.save(stateTarget, null) ==
          Left(ApplyStateError.WriteFailed(stateTarget, "apply state must not be null")))
      finally deleteRecursivelyBestEffort(tempDir)

      // CommandSpec.toString, CommandExecutionError.toString, and ResolutionOptions.toString redaction + null safety.
      val secretToken = "super-secret-cmd-42"
      val secret      = SecretText.fromString(secretToken)
      try
        val spec = CommandSpec(
          argv = Vector("sudo", s"--arg=$secretToken"),
          cwd = Path.of(s"/tmp/$secretToken"),
          env = Map("HOME" -> s"/home/$secretToken", "SECRET_KEY" -> "hidden"),
          input = CommandInput.SecretLine(secret)
        )
        val specText = spec.toString
        assert(!specText.contains(secretToken))
        assert(!specText.contains("hidden"))
        assert(specText.contains("<redacted>"))

        val errText = CommandExecutionError(
          spec,
          s"failed $secretToken",
          Some(1),
          CommandOutput(s"out $secretToken", s"err $secretToken")
        ).toString
        assert(!errText.contains(secretToken))
        assert(errText.contains("<redacted>"))
      finally secret.destroy()

      // Null fields in toString never throw NPE.
      assert(CommandSpec(null, null, null, null).toString.contains("CommandSpec("))
      assert(CommandExecutionError(
        null,
        null,
        None,
        null
      ).toString.contains("CommandExecutionError("))

      val hostSecret = "host-secret-token-99"
      val optsStr    = ResolutionOptions(
        Map("API_TOKEN" -> hostSecret, "HOME" -> "/home/user"),
        HostPlatform(s"linux-\u001b[31m$hostSecret", "amd64\nforged")
      ).toString
      assert(!optsStr.contains(hostSecret))
      assert(!optsStr.contains("\u001b"))
      assert(!optsStr.contains("\n"))
      assert(ResolutionOptions(null, null, null).toString.contains("ResolutionOptions("))

      // Public wiring factories and event observers fail fast with descriptive NPEs.
      def assertNpeContains(fragment: String)(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains(fragment)))

      assertNpeContains("onWarning")(InstallFileSystem.nio(null))
      assertNpeContains("delegate")(new DelegatingInstallFileSystem(null) {})
      assertNpeContains("downloadClient")(DirectBinaryInstaller(null, InstallFileSystem.nio))
      assertNpeContains("sudoCredentials")(DirectBinaryInstaller.default(null))
      assertNpeContains("sudoCredentials")(DirectBinaryInstaller.useDefault(null)(_ => ()))
      assertNpeContains("httpTextClient")(BinaryInstallerService.resolving(null: HttpTextClient))
      assertNpeContains("use")(BinaryDownloadClient.useJdk(null))
      assertNpeContains("use")(BinaryMetadataClient.useJdk(null))
      assertNpeContains("use")(HttpTextClient.useJdk(null))
      assertNpeContains("profile")(PlanResolver.resolve(
        null,
        ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
        ThrowingHttpTextClient()
      ))
      assertNpeContains("progressObserver")(InstallerEventObserver.fromDownloadProgress(null))
      assertNpeContains("eventObserver")(svc.planWithEvents(legacyOptions(), null))
      assertNpeContains("eventObserver")(svc.applyWithEvents(legacyOptions(), null))
      val sampleDigest = Sha256Digest.fromString(checksum).toOption.get
      assertNpeContains("version must not be null")(InstalledMetadata.renderVersionFile(null))
      assertNpeContains("artifactSha256 must not be null")(
        InstalledMetadata.renderChecksumFile(null, Vector.empty)
      )
      assertNpeContains("fileChecksums must not be null")(
        InstalledMetadata.renderChecksumFile(sampleDigest, null)
      )
      assertNpeContains("tool must not be null")(InstalledMetadata.installSpecSha256For(null))
      val nullSpecStage = java.nio.file.Files.createTempDirectory("binstaller-consumer-null-spec")
      try
        assertNpeContains("installSpecSha256 must not be null")(
          InstallFileSystem.nio.writeInstalledMetadata(
            StagedInstall(nullSpecStage, nullSpecStage.resolveSibling("unused-install")),
            "1.0.0",
            sampleDigest,
            null
          )
        )
        // The guard runs before any file is written, so the stage is not left half-written.
        assert(!java.nio.file.Files.exists(
          nullSpecStage.resolve(InstalledMetadata.versionFileName),
          java.nio.file.LinkOption.NOFOLLOW_LINKS
        ))
      finally deleteRecursivelyBestEffort(nullSpecStage)

    test(
      "PlanResolver and BinaryInstaller reject null internal option fields fail-fast without emitting ResolvingStarted"
    ):
      val profile = ConfigModule.loadString(profileYaml) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected load error: $error")
      val validOpts = ResolutionOptions(Map.empty, HostPlatform("linux", "amd64"))
      val http      = ThrowingHttpTextClient()

      def assertNpe(fragment: String)(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains(fragment)))

      assertNpe("options.runtimeVariables")(PlanResolver.resolve(
        profile,
        validOpts.copy(runtimeVariables = null),
        http
      ))
      assertNpe("options.redactions")(PlanResolver.resolve(
        profile,
        validOpts.copy(redactions = null),
        http
      ))
      assertNpe("options.hostPlatform")(PlanResolver.resolve(
        profile,
        validOpts.copy(hostPlatform = null),
        http
      ))
      assertNpe("selection.only")(PlanResolver.resolve(
        profile,
        validOpts,
        http,
        ToolSelection(only = null, skip = Vector.empty)
      ))
      assertNpe("selection.skip")(PlanResolver.resolve(
        profile,
        validOpts,
        http,
        ToolSelection(only = Vector.empty, skip = null)
      ))

      val nullOnlyEntrySelection = ToolSelection(Vector(null), Vector.empty)
      val nullSkipEntrySelection = ToolSelection(Vector.empty, Vector(null))
      assertNpe("selection.only must not contain null entries")(PlanResolver.resolve(
        profile,
        validOpts,
        http,
        nullOnlyEntrySelection
      ))
      assertNpe("selection.skip must not contain null entries")(PlanResolver.resolve(
        profile,
        validOpts,
        http,
        nullSkipEntrySelection
      ))

      val svc                  = installer(http)
      val nullOnlyEntryPlanReq = PlanRequest(ProfileInput.Yaml(profileYaml), nullOnlyEntrySelection)
      val nullSkipEntryLockReq = LockRequest(
        ProfileInput.Yaml(profileYaml),
        Path.of("/tmp/consumer-null-sel.lock.json"),
        nullSkipEntrySelection
      )
      val nullOnlyEntryLegacyOpts = legacyOptions().copy(selection = nullOnlyEntrySelection)
      val nullSkipEntryLegacyOpts = legacyOptions().copy(selection = nullSkipEntrySelection)
      assertNpe("request.selection.only must not contain null entries")(
        svc.plan(nullOnlyEntryPlanReq)
      )
      assertNpe("request.selection.skip must not contain null entries")(
        svc.lock(nullSkipEntryLockReq)
      )
      assertNpe("options.selection.only must not contain null entries")(
        svc.versions(nullOnlyEntryLegacyOpts)
      )
      assertNpe("options.selection.skip must not contain null entries")(
        svc.versions(nullSkipEntryLegacyOpts)
      )
      assertNpe("request.selection")(svc.plan(PlanRequest(ProfileInput.Yaml(profileYaml), null)))
      assertNpe("request.selection.only")(svc.plan(PlanRequest(
        ProfileInput.Yaml(profileYaml),
        ToolSelection(null, Vector.empty)
      )))
      assertNpe("request.selection.skip")(svc.lock(LockRequest(
        ProfileInput.Yaml(profileYaml),
        Path.of("/tmp/consumer-null-sel.lock.json"),
        ToolSelection(Vector.empty, null)
      )))
      assertNpe("options.selection")(svc.versions(legacyOptions().copy(selection = null)))
      assertNpe("options.selection.only")(svc.lock(
        legacyOptions().copy(selection = ToolSelection(null, Vector.empty)),
        LockOptions(LockOptions.defaultOutputPath)
      ))

      val invalidEventedOptions: Vector[(String, InstallerOptions)] = Vector(
        "options.selection"      -> legacyOptions().copy(selection = null),
        "options.selection.only" ->
          legacyOptions().copy(selection = ToolSelection(null, Vector.empty)),
        "options.selection.skip" ->
          legacyOptions().copy(selection = ToolSelection(Vector.empty, null)),
        "options.statePath"        -> legacyOptions().copy(statePath = null),
        "options.lockedApply"      -> legacyOptions().copy(lockedApply = null),
        "options.resetState"       -> legacyOptions().copy(resetState = null),
        "options.verboseOutput"    -> legacyOptions().copy(verboseOutput = null),
        "options.applyParallelism" -> legacyOptions().copy(applyParallelism = null),
        "options.forceInstalled"   -> legacyOptions().copy(forceInstalled = null)
      )
      invalidEventedOptions.foreach: (expectedFragment, badOptions) =>
        val planEvents = scala.collection.mutable.ArrayBuffer.empty[InstallerEvent]
        assertNpe(expectedFragment)(
          svc.planWithEvents(badOptions, event => { val _ = planEvents += event })
        )
        assert(planEvents.isEmpty)

        val applyEvents = scala.collection.mutable.ArrayBuffer.empty[InstallerEvent]
        assertNpe(expectedFragment)(
          svc.applyWithEvents(badOptions, event => { val _ = applyEvents += event })
        )
        assert(applyEvents.isEmpty)

    test(
      "ResolvedPlan.toString and ResolutionOptions.toString redact secrets, fail closed on null keys, and stay null-safe"
    ):
      val secret     = "plan-secret-token-77"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val toolName   = ToolName.fromString("alpha").toOption.get
      val policy     = ResolvedPolicy.restricted(s"/tmp/$secret\u001b[31m\napps")
      val tool       = ResolvedTool(
        name = toolName,
        description = Some(s"desc $secret\u202e\nline"),
        version = ResolvedVersion.Concrete(s"1.0.0-$secret"),
        installDir = s"/tmp/$secret/alpha",
        createDirectories = Vector.empty,
        download = ResolvedDownload(
          url = s"https://example.invalid/$secret/alpha",
          filename = "alpha",
          checksum = None,
          archive = None
        ),
        executables = Vector(ResolvedExecutable("bin/alpha", None)),
        symlinks = Vector.empty
      )
      val planText = ResolvedPlan(policy, Vector(tool), redactions).toString
      assert(planText.startsWith("ResolvedPlan("))
      assert(!planText.contains(secret))
      assert(!planText.contains("\u001b"))
      assert(!planText.contains("\u202e"))
      assert(!planText.contains("\n"))
      assert(planText.contains("<redacted>"))
      assert(planText.contains("SensitiveValueRedactions(1 redacted)"))

      assert(
        ResolvedPlan(null, null, null).toString ==
          "ResolvedPlan(policy=null, tools=null, redactions=null)"
      )
      val nullRedactionsText = ResolvedPlan(policy, Vector.empty, null).toString
      assert(!nullRedactionsText.contains("\u001b"))
      assert(!nullRedactionsText.contains("\n"))

      val nullKeySecret = "null-key-secret-value"
      val nullKeyOpts   = ResolutionOptions(
        Map((null: String) -> nullKeySecret, "HOME" -> "/home/dev"),
        SensitiveValueRedactions.empty,
        HostPlatform("linux", "amd64")
      ).toString
      assert(!nullKeyOpts.contains(nullKeySecret))
      assert(nullKeyOpts.contains("<null> -> <redacted>"))
      assert(nullKeyOpts.contains("HOME -> /home/dev"))

    test(
      "RenderSafety fast path, VersionSummaryRow.renderPlainRow, and versions report enforce single-line scrubbing"
    ):
      val clean = "clean-value-1.2.3"
      assert(RenderSafety.display(clean) eq clean)
      assert(RenderSafety.terminalLine(clean) eq clean)
      val multiline = "line1\nline2"
      assert(RenderSafety.display(multiline) eq multiline)
      assert(RenderSafety.terminalLine(multiline) == "line1 line2")
      assert(RenderSafety.display("a\tb\u001b[31m\u202e\nc") == "a b?[31m?\nc")
      assert(RenderSafety.terminalLine("a\tb\u001b[31m\u202e\nc") == "a b?[31m? c")

      val secret     = "row-secret-99"
      val redactions = SensitiveValueRedactions(Vector(secret))
      val dirtyRow   = VersionSummaryRow(
        packageName = s"pkg\n$secret\u001b[31m",
        version = s"1.0\t$secret\u202e",
        newer = NewerVersionStatus.Available(s"2.0\n$secret\u001b[32m")
      )
      val layout = VersionSummaryRow.layoutFor(Vector(VersionSummaryRow.header, dirtyRow))
      assert(layout.packageWidth == RenderSafety.terminalLine(dirtyRow.packageName).length)
      assert(layout.versionWidth == RenderSafety.terminalLine(dirtyRow.version).length)

      val plainTwoArg = VersionSummaryRow.renderPlainRow(dirtyRow, layout)
      assert(!plainTwoArg.contains("\n"))
      assert(!plainTwoArg.contains("\t"))
      assert(!plainTwoArg.contains("\u001b"))
      assert(!plainTwoArg.contains("\u202e"))
      assert(plainTwoArg ==
        s"pkg $secret?[31m  1.0 $secret?  2.0 $secret?[32m")

      val plainThreeArg = VersionSummaryRow.renderPlainRow(dirtyRow, layout, redactions)
      assert(!plainThreeArg.contains(secret))
      assert(!plainThreeArg.contains("\n"))
      assert(!plainThreeArg.contains("\t"))
      assert(!plainThreeArg.contains("\u001b"))
      assert(!plainThreeArg.contains("\u202e"))
      assert(plainThreeArg.contains("pkg <redacted>?[31m"))
      assert(plainThreeArg.contains("1.0 <redacted>?"))
      assert(plainThreeArg.contains("2.0 <redacted>?[32m"))

      val versionSecret     = "versions-secret-token-88"
      val unsafeVersionYaml = s"""apiVersion: binstaller.io/v1alpha1
                                 |kind: BinaryDistributionProfile
                                 |metadata:
                                 |  name: versions-safety
                                 |spec:
                                 |  policy:
                                 |    appsDir: /tmp/binstaller-consumer-api/apps
                                 |  vars: {}
                                 |  versions:
                                 |    alpha: "1.0.0-$versionSecret\\u2028forged\\u202e"
                                 |    beta: "2.0.0"
                                 |  plan:
                                 |    - name: alpha
                                 |      kind: binary-tool
                                 |      spec:
                                 |        versionRef: alpha
                                 |        installDir: /tmp/binstaller-consumer-api/apps/alpha
                                 |        download:
                                 |          url: https://example.invalid/alpha
                                 |          filename: alpha
                                 |          checksum:
                                 |            algorithm: sha256
                                 |            value: $checksum
                                 |        executables:
                                 |          - path: bin/alpha
                                 |    - name: beta
                                 |      kind: binary-tool
                                 |      spec:
                                 |        versionRef: beta
                                 |        installDir: /tmp/binstaller-consumer-api/apps/beta
                                 |        download:
                                 |          url: https://example.invalid/beta
                                 |          filename: beta
                                 |          checksum:
                                 |            algorithm: sha256
                                 |            value: $checksum
                                 |        executables:
                                 |          - path: bin/beta
                                 |""".stripMargin
      val versionsService = BinaryInstallerService.resolving(
        ThrowingHttpTextClient(),
        DirectBinaryInstaller(NoDownloadClient(), InstallFileSystem.nio),
        RecordingStateStore(),
        CountingMetadataClient(),
        RecordingLockFileStore(),
        resolutionOptions = ResolutionOptions(
          Map("API_TOKEN" -> versionSecret),
          HostPlatform("linux", "x86_64")
        ),
        profileSource = ProfileSource.yamlText(unsafeVersionYaml)
      )
      val versionsResult = versionsService.versions(legacyOptions())
      assert(versionsResult.status == InstallerRunStatus.Succeeded)
      assert(versionsResult.lines.size == 4)
      assert(versionsResult.lines.forall(line =>
        !line.contains("\n") && !line.contains("\u2028") && !line.contains("\u202e") &&
          !line.contains(versionSecret)
      ))
      assert(versionsResult.versionRows.head ==
        VersionSummaryRow("alpha", "1.0.0-<redacted>?forged?", NewerVersionStatus.Unknown))
      val headerLine = versionsResult.lines(1)
      val alphaLine  = versionsResult.lines(2)
      val betaLine   = versionsResult.lines(3)
      assert(headerLine.indexOf("version") == alphaLine.indexOf("1.0.0-<redacted>?forged?"))
      assert(headerLine.indexOf("version") == betaLine.indexOf("2.0.0"))
      assert(headerLine.indexOf("newer version") == alphaLine.lastIndexOf("?"))
      assert(headerLine.indexOf("newer version") == betaLine.lastIndexOf("?"))

      // ApplyStateToolStatus.fromString handles valid, unknown, and null values cleanly.
      assert(ApplyStateToolStatus.fromString("completed").contains(ApplyStateToolStatus.Completed))
      assert(ApplyStateToolStatus.fromString("failed").contains(ApplyStateToolStatus.Failed))
      assert(ApplyStateToolStatus.fromString("unknown").isEmpty)
      assert(ApplyStateToolStatus.fromString(null).isEmpty)

      // UrlProvenance redirect detail lines match ToolInstallError.DownloadFailed redirect details.
      val provenance = UrlProvenance(
        initialUrl = "https://example.invalid/download",
        finalUrl = "https://cdn.example.invalid/file?sig=secret",
        redirects = Vector(UrlRedirectHop(
          "https://example.invalid/download",
          "https://cdn.example.invalid/file?sig=secret",
          302
        ))
      )
      val detailLines = UrlProvenance.redirectDetailLines("download", Some(provenance))
      assert(detailLines == Vector(
        "download initial url: https://example.invalid/download",
        "download final url: https://cdn.example.invalid/file",
        "download redirects: 302 https://example.invalid/download -> https://cdn.example.invalid/file"
      ))
      val renderedDownloadErr = ToolInstallError.render(ToolInstallError.DownloadFailed(
        ToolName.fromString("alpha").toOption.get,
        "https://example.invalid/download",
        "http 500",
        Some(provenance)
      ))
      assert(detailLines.forall(line => renderedDownloadErr.contains(s"  $line")))

    test("CommandExecutor, CommandInput, and CommandOutput handle null boundaries safely"):
      // CommandExecutor.process.run(null) returns a structured Left without throwing.
      assert(
        CommandExecutor.process.run(null) ==
          Left(CommandExecutionError(null, "command spec must not be null", None))
      )
      assert(
        CommandExecutor.processWithTimeout(null).run(null) ==
          Left(CommandExecutionError(null, "command spec must not be null", None))
      )

      // CommandSpec with input = null works across null/non-positive timeout and process execution.
      val nullInputOkSpec =
        CommandSpec(Vector("/bin/sh", "-c", "exit 0"), Path.of("."), Map.empty, input = null)
      assert(CommandExecutor.process.run(nullInputOkSpec) == Right(()))

      val nullInputFailSpec = CommandSpec(
        Vector("/bin/sh", "-c", "echo out; exit 2"),
        Path.of("."),
        Map.empty,
        input = null
      )
      val nullInputFailRes = CommandExecutor.process.run(nullInputFailSpec)
      assert(nullInputFailRes.left.exists(err =>
        err.exitCode.contains(2) && err.output.stdout.trim == "out"
      ))
      assert(
        CommandExecutor.processWithTimeout(null).run(nullInputOkSpec).left.exists(
          _.message == "command timeout must not be null"
        )
      )
      assert(
        CommandExecutor.processWithTimeout(Duration.ZERO).run(nullInputOkSpec).left.exists(
          _.message.contains("timed out")
        )
      )

      // CommandInput.SecretLine(null) guards redact and fails fast with descriptive NPE on writeTo.
      val nullSecretInput = CommandInput.SecretLine(null)
      val unchanged       = "keep-me-unchanged"
      assert(nullSecretInput.redact(unchanged) eq unchanged)
      assert(nullSecretInput.redact(null: String) == null)
      val sampleOutput = CommandOutput("out", "err")
      assert(nullSecretInput.redact(sampleOutput) eq sampleOutput)
      assert(nullSecretInput.redact(null: CommandOutput) == null)
      assert(CommandInput.Empty.redact(null: CommandOutput) == null)
      assert(CommandInput.Empty.redact(sampleOutput) eq sampleOutput)

      val sink      = java.io.ByteArrayOutputStream()
      val secretNpe = assertThrows[NullPointerException](nullSecretInput.writeTo(sink))
      assert(Option(secretNpe.getMessage).exists(_.contains("secret must not be null")))

      // CommandSpec and CommandExecutionError toString remain null-safe with SecretLine(null).
      val specWithNullSecret = CommandSpec(Vector("echo"), Path.of("."), Map.empty, nullSecretInput)
      assert(specWithNullSecret.toString.contains("CommandSpec("))
      assert(
        CommandExecutionError(specWithNullSecret, "boom", Some(1), null).toString.contains(
          "CommandExecutionError("
        )
      )

      // CommandOutput.hasOutput handles null stdout/stderr without throwing.
      assert(!CommandOutput(null, null).hasOutput)
      assert(!CommandOutput("", null).hasOutput)
      assert(!CommandOutput(null, "").hasOutput)
      assert(!CommandOutput("", "").hasOutput)
      assert(CommandOutput("out", null).hasOutput)
      assert(CommandOutput(null, "err").hasOutput)

    test(
      "custom non-NIO InstallPathProbe.existsNonSymlink stays consistent and ExecutableInstallMode rejects nulls"
    ):
      val virtualFile = Path.of("/nonexistent-virtual-probe/bin/alpha")
      val virtualDir  = Path.of("/nonexistent-virtual-probe/share")
      val virtualLink = Path.of("/nonexistent-virtual-probe/bin/current")
      val virtualBoth = Path.of("/nonexistent-virtual-probe/bin/link-and-file")
      val absentPath  = Path.of("/nonexistent-virtual-probe/missing")

      val probe = new InstallPathProbe:
        override def isRegularFile(path: Path): Boolean = path == virtualFile || path == virtualBoth
        override def isDirectory(path: Path): Boolean   = path == virtualDir
        override def symlinkTarget(path: Path): Option[Path] =
          if path == virtualLink || path == virtualBoth then Some(virtualFile)
          else None

      assert(probe.existsNonSymlink(virtualFile))
      assert(probe.existsNonSymlink(virtualDir))
      assert(!probe.existsNonSymlink(virtualLink))
      assert(!probe.existsNonSymlink(virtualBoth))
      assert(!probe.existsNonSymlink(absentPath))

      def assertNullRejected(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains("must not be null")))

      assertNullRejected(ExecutableInstallMode.fromOctal(null))
      assertNullRejected(ExecutableInstallMode.fromConfig(null))
      assertNullRejected(ExecutableInstallMode.fromConfig(Some(null)))

    test(
      "VersionSummaryRow.layoutFor(rows, redactions) preserves alignment and hides secret lengths"
    ):
      val shortSecret     = "s123"
      val longSecret      = "very-long-secret-token-value-12345"
      val shortRedactions = SensitiveValueRedactions(Vector(shortSecret))
      val longRedactions  = SensitiveValueRedactions(Vector(longSecret))
      val plainRow        = VersionSummaryRow("alpha", "2.0.0", NewerVersionStatus.UpToDate)

      val shortRows = Vector(
        VersionSummaryRow.header,
        VersionSummaryRow(
          packageName = s"pkg-$shortSecret",
          version = s"1-$shortSecret",
          newer = NewerVersionStatus.Available(s"2-$shortSecret")
        ),
        plainRow
      )
      val longRows = Vector(
        VersionSummaryRow.header,
        VersionSummaryRow(
          packageName = s"pkg-$longSecret",
          version = s"1-$longSecret",
          newer = NewerVersionStatus.Available(s"2-$longSecret")
        ),
        plainRow
      )

      val shortLayout = VersionSummaryRow.layoutFor(shortRows, shortRedactions)
      val longLayout  = VersionSummaryRow.layoutFor(longRows, longRedactions)
      assert(shortLayout ==
        VersionSummaryRow.Layout("pkg-<redacted>".length, "1-<redacted>".length))
      assert(longLayout == shortLayout)

      val shortRendered =
        shortRows.map(VersionSummaryRow.renderPlainRow(_, shortLayout, shortRedactions))
      val longRendered =
        longRows.map(VersionSummaryRow.renderPlainRow(_, longLayout, longRedactions))
      assert(shortRendered == longRendered)
      assert(shortRendered.forall(line =>
        !line.contains(shortSecret) && !line.contains(longSecret)
      ))

      val headerLine = shortRendered(0)
      val secretLine = shortRendered(1)
      val plainLine  = shortRendered(2)
      assert(headerLine.indexOf("version") == secretLine.indexOf("1-<redacted>"))
      assert(headerLine.indexOf("version") == plainLine.indexOf("2.0.0"))
      assert(headerLine.indexOf("newer version") == secretLine.indexOf("2-<redacted>"))
      assert(headerLine.indexOf("newer version") == plainLine.lastIndexOf("-"))

      assert(
        VersionSummaryRow.layoutFor(Vector.empty, shortRedactions) == VersionSummaryRow.Layout(0, 0)
      )
      assert(VersionSummaryRow.layoutFor(shortRows, null) == VersionSummaryRow.layoutFor(shortRows))

      val nullRows1 = assertThrows[NullPointerException]:
        val _ = VersionSummaryRow.layoutFor(null)
      assert(Option(nullRows1.getMessage).exists(_.contains("rows must not be null")))
      val nullRows2 = assertThrows[NullPointerException]:
        val _ = VersionSummaryRow.layoutFor(null, shortRedactions)
      assert(Option(nullRows2.getMessage).exists(_.contains("rows must not be null")))
      val nullEntryRows = Vector[VersionSummaryRow](null)
      val nullEntry     = assertThrows[NullPointerException]:
        val _ = VersionSummaryRow.layoutFor(nullEntryRows, shortRedactions)
      assert(Option(nullEntry.getMessage).exists(_.contains("rows must not contain null entries")))

    test(
      "ResolutionOptions validation fails fast across config, service factories, and PlanResolver"
    ):
      val profile = ConfigModule.loadString(profileYaml) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected load error: $error")
      val validOpts = ResolutionOptions(Map.empty, HostPlatform("linux", "amd64"))
      val http      = ThrowingHttpTextClient()
      val direct    = DirectBinaryInstaller(NoDownloadClient(), InstallFileSystem.nio)
      val cfg       = BinaryInstallerConfig.default

      val malformedCases: Vector[(String, ResolutionOptions)] = Vector(
        ".runtimeVariables must not be null"           -> validOpts.copy(runtimeVariables = null),
        ".redactions must not be null"                 -> validOpts.copy(redactions = null),
        ".hostPlatform must not be null"               -> validOpts.copy(hostPlatform = null),
        ".runtimeVariables must not contain null keys" ->
          validOpts.copy(runtimeVariables = Map((null: String) -> "val")),
        ".runtimeVariables must not contain null values" ->
          validOpts.copy(runtimeVariables = Map("KEY" -> (null: String)))
      )

      def assertNpeMessage(expectedMessage: String)(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains(expectedMessage)))

      malformedCases.foreach: (suffix, badOpts) =>
        val resMsg = s"resolutionOptions$suffix"
        val optMsg = s"options$suffix"

        assertNpeMessage(resMsg)(cfg.withResolutionOptions(badOpts))
        assertNpeMessage(resMsg)(BinaryInstaller.useWith(resolutionOptions = badOpts)(_ => ()))
        assertNpeMessage(resMsg)(BinaryInstallerService.resolving(http, badOpts))
        assertNpeMessage(resMsg)(
          BinaryInstallerService.resolving(http, direct, resolutionOptions = badOpts)
        )
        assertNpeMessage(optMsg)(PlanResolver.resolve(profile, badOpts, http))
        assertNpeMessage(optMsg)(PlanResolver.resolve(profile, badOpts, http, ToolSelection.all))

    test(
      "ResolvedChecksum, VersionSummaryRow, VersionTransition, and InstalledMetadata enforce null boundaries and checksum redaction"
    ):
      def assertNpeMessage(expectedMessage: String)(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains(expectedMessage)))

      val digest     = Sha256Digest.fromString(checksum).toOption.get
      val alpha      = ToolName.fromString("alpha").toOption.get
      val secret     = "checksum-secret-42"
      val redactions = SensitiveValueRedactions(Vector(secret))

      // ResolvedChecksum.sourceDescription: byte-identical clean output, redaction overload, control scrubbing, null guards.
      val configuredChecksum =
        ResolvedChecksum(ChecksumAlgorithm.Sha256, digest, ResolvedChecksumSource.Configured)
      assert(ResolvedChecksum.sourceDescription(configuredChecksum) == "configured in manifest")
      assert(
        ResolvedChecksum.sourceDescription(configuredChecksum, redactions) ==
          "configured in manifest"
      )
      assert(
        ResolvedChecksum.sourceDescription(configuredChecksum, null) == "configured in manifest"
      )

      val cleanLockPath  = Path.of("/tmp/clean.lock.json")
      val lockedChecksum = ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digest,
        ResolvedChecksumSource.Locked(cleanLockPath)
      )
      assert(
        ResolvedChecksum.sourceDescription(lockedChecksum) == s"pinned by lock file $cleanLockPath"
      )

      val secretLockPath = Path.of(s"/tmp/lock-$secret.json")
      val secretLocked   = ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digest,
        ResolvedChecksumSource.Locked(secretLockPath)
      )
      assert(
        ResolvedChecksum.sourceDescription(secretLocked, redactions) ==
          "pinned by lock file /tmp/lock-<redacted>.json"
      )

      val dirtyProvenance = UrlProvenance(
        initialUrl = s"https://example.invalid/$secret/SHA256SUMS",
        finalUrl = s"https://cdn.example.invalid/$secret/SHA256SUMS?sig=ephemeral",
        redirects = Vector(UrlRedirectHop(
          s"https://example.invalid/$secret/SHA256SUMS",
          s"https://cdn.example.invalid/$secret/SHA256SUMS?sig=ephemeral",
          302
        ))
      )
      val dirtyDiscovered = ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digest,
        ResolvedChecksumSource.Discovered(
          url = s"https://example.invalid/$secret/SHA256SUMS\u001b[31m\nspoof",
          file = s"alpha-$secret\u202e\tbin",
          provenance = dirtyProvenance
        )
      )
      val scrubbedOneArg = ResolvedChecksum.sourceDescription(dirtyDiscovered)
      assert(!scrubbedOneArg.contains("\u001b"))
      assert(!scrubbedOneArg.contains("\u202e"))
      assert(!scrubbedOneArg.contains("\n"))
      assert(!scrubbedOneArg.contains("\t"))
      assert(!scrubbedOneArg.contains("sig=ephemeral"))
      assert(scrubbedOneArg.contains(secret))

      val redactedTwoArg = ResolvedChecksum.sourceDescription(dirtyDiscovered, redactions)
      assert(!redactedTwoArg.contains(secret))
      assert(!redactedTwoArg.contains("\u001b"))
      assert(!redactedTwoArg.contains("\u202e"))
      assert(!redactedTwoArg.contains("\n"))
      assert(!redactedTwoArg.contains("\t"))
      assert(!redactedTwoArg.contains("sig=ephemeral"))
      assert(
        redactedTwoArg.contains("discovered from https://example.invalid/<redacted>/SHA256SUMS")
      )
      assert(redactedTwoArg.contains("for alpha-<redacted>? bin"))
      assert(
        redactedTwoArg.contains("final url: https://cdn.example.invalid/<redacted>/SHA256SUMS")
      )
      assert(ResolvedChecksum.sourceDescription(dirtyDiscovered, null) == scrubbedOneArg)

      val nullSourceChecksum = ResolvedChecksum(ChecksumAlgorithm.Sha256, digest, null)
      assertNpeMessage("checksum must not be null")(ResolvedChecksum.sourceDescription(null))
      assertNpeMessage("checksum must not be null")(
        ResolvedChecksum.sourceDescription(null, redactions)
      )
      assertNpeMessage("checksum.source must not be null")(
        ResolvedChecksum.sourceDescription(nullSourceChecksum)
      )
      assertNpeMessage("checksum.source must not be null")(
        ResolvedChecksum.sourceDescription(nullSourceChecksum, redactions)
      )
      assertNpeMessage("checksum must not be null")(ResolvedChecksum.mismatchSuggestion(null))
      assertNpeMessage("checksum.source must not be null")(
        ResolvedChecksum.mismatchSuggestion(nullSourceChecksum)
      )

      // VersionSummaryRow.renderPlainRow and NewerVersionStatus.render null guards + null redactions tolerance.
      val validRow         = VersionSummaryRow("alpha", "1.0.0", NewerVersionStatus.UpToDate)
      val validLayout      = VersionSummaryRow.layoutFor(Vector(VersionSummaryRow.header, validRow))
      val rowWithNullNewer = VersionSummaryRow("alpha", "1.0.0", null)
      assert(
        VersionSummaryRow.renderPlainRow(validRow, validLayout, null) ==
          VersionSummaryRow.renderPlainRow(validRow, validLayout)
      )
      assertNpeMessage("row must not be null")(VersionSummaryRow.renderPlainRow(null, validLayout))
      assertNpeMessage("row must not be null")(
        VersionSummaryRow.renderPlainRow(null, validLayout, redactions)
      )
      assertNpeMessage("layout must not be null")(VersionSummaryRow.renderPlainRow(validRow, null))
      assertNpeMessage("layout must not be null")(
        VersionSummaryRow.renderPlainRow(validRow, null, redactions)
      )
      assertNpeMessage("row.newer must not be null")(
        VersionSummaryRow.renderPlainRow(rowWithNullNewer, validLayout)
      )
      assertNpeMessage("row.newer must not be null")(
        VersionSummaryRow.renderPlainRow(rowWithNullNewer, validLayout, redactions)
      )
      assertNpeMessage("status must not be null")(NewerVersionStatus.render(null))

      // VersionTransition.{forCompleted, render, outcomeLabel} null guards + null redactions tolerance.
      val validTransition = VersionTransition.forCompleted(alpha, Some("1.0.0"), "2.0.0")
      assert(
        VersionTransition.render(validTransition, null) == VersionTransition.render(validTransition)
      )
      assertNpeMessage("toolName must not be null")(
        VersionTransition.forCompleted(null, None, "1.0.0")
      )
      assertNpeMessage("previousVersion must not be null")(
        VersionTransition.forCompleted(alpha, null, "1.0.0")
      )
      val someNullPrevVersion: Option[String] = Some(null)
      assertNpeMessage("previousVersion must not contain null")(
        VersionTransition.forCompleted(alpha, someNullPrevVersion, "1.0.0")
      )
      assertNpeMessage("targetVersion must not be null")(
        VersionTransition.forCompleted(alpha, None, null)
      )
      assertNpeMessage("transition must not be null")(VersionTransition.render(null))
      assertNpeMessage("transition must not be null")(VersionTransition.render(null, redactions))
      val nullToolTransition =
        VersionTransition(null, None, "1.0.0", VersionTransitionOutcome.Installed)
      val nullPrevTransition =
        VersionTransition(alpha, null, "1.0.0", VersionTransitionOutcome.Installed)
      val someNullPrevTransition =
        VersionTransition(alpha, someNullPrevVersion, "1.0.0", VersionTransitionOutcome.Installed)
      val nullTargetTransition =
        VersionTransition(alpha, None, null, VersionTransitionOutcome.Installed)
      val nullOutcomeTransition = VersionTransition(alpha, None, "1.0.0", null)
      assertNpeMessage("transition.toolName must not be null")(
        VersionTransition.render(nullToolTransition)
      )
      assertNpeMessage("transition.previousVersion must not be null")(
        VersionTransition.render(nullPrevTransition)
      )
      assertNpeMessage("transition.previousVersion must not contain null")(
        VersionTransition.render(someNullPrevTransition)
      )
      assertNpeMessage("transition.previousVersion must not contain null")(
        VersionTransition.render(someNullPrevTransition, redactions)
      )
      assertNpeMessage("transition.targetVersion must not be null")(
        VersionTransition.render(nullTargetTransition)
      )
      assertNpeMessage("transition.targetVersion must not be null")(
        VersionTransition.render(nullTargetTransition, redactions)
      )
      assertNpeMessage("transition.outcome must not be null")(
        VersionTransition.render(nullOutcomeTransition)
      )
      assertNpeMessage("outcome must not be null")(VersionTransition.outcomeLabel(null))

      // InstalledMetadata.renderChecksumFile upfront null-element and null-field guards.
      val validEntry        = InstalledFileChecksum("bin/alpha", digest)
      val withNullEntry     = Vector(validEntry, null)
      val withNullPathEntry = Vector(validEntry, InstalledFileChecksum(null, digest))
      val withNullShaEntry  = Vector(validEntry, InstalledFileChecksum("bin/beta", null))
      assertNpeMessage("fileChecksums must not contain null entries")(
        InstalledMetadata.renderChecksumFile(digest, withNullEntry)
      )
      assertNpeMessage("fileChecksum.relativePath must not be null")(
        InstalledMetadata.renderChecksumFile(digest, withNullPathEntry)
      )
      assertNpeMessage("fileChecksum.sha256 must not be null")(
        InstalledMetadata.renderChecksumFile(digest, withNullShaEntry)
      )
      assertNpeMessage("installSpecSha256 must not be null")(
        InstalledMetadata.renderChecksumFile(digest, Vector(validEntry), null)
      )
      assertNpeMessage("installSpecSha256 must not be null")(
        InstalledMetadata.renderChecksumFile(digest, Vector(validEntry), Some(null))
      )

    test(
      "UrlProvenance toString/sanitization, ApplyPreflightError redaction overload, and core public null guards"
    ):
      def assertNpeMessage(expectedMessage: String)(thunk: => Any): Unit =
        val err = assertThrows[NullPointerException] { val _ = thunk }
        assert(Option(err.getMessage).exists(_.contains(expectedMessage)))

      val alpha = ToolName.fromString("alpha").toOption.get

      // 1) UrlProvenance.toString strips signed redirect queries, scrubs controls/newlines, and tolerates null fields.
      val signedFinal =
        "https://cdn.example.invalid/bin\u001b[31m\nforged?X-Amz-Signature=top-sig&X-Amz-Security-Token=tok-99#frag"
      val initialWithControl = "https://example.invalid/release/tool\u202e\nforged?channel=stable"
      val redirectedProv     = UrlProvenance(
        initialUrl = initialWithControl,
        finalUrl = signedFinal,
        redirects = Vector(
          UrlRedirectHop(initialWithControl, signedFinal, 302)
        )
      )
      val renderedProv = redirectedProv.toString
      assert(!renderedProv.contains("X-Amz-Signature"))
      assert(!renderedProv.contains("top-sig"))
      assert(!renderedProv.contains("tok-99"))
      assert(!renderedProv.contains("#frag"))
      assert(!renderedProv.contains("\u001b"))
      assert(!renderedProv.contains("\u202e"))
      assert(!renderedProv.contains("\n"))
      assert(renderedProv.contains("channel=stable"))
      assert(renderedProv.contains("https://cdn.example.invalid/bin"))

      // Enclosing models inherit UrlProvenance.toString sanitization automatically.
      val enclosingVersion = ResolvedVersion.Concrete("1.0.0", Some(redirectedProv)).toString
      assert(!enclosingVersion.contains("top-sig"))
      assert(!enclosingVersion.contains("\n"))
      assert(!enclosingVersion.contains("\u001b"))

      // Malformed null fields/hops never throw in redirected, withoutRedirectQueries, or toString.
      val allNullProv = UrlProvenance(null, null, null)
      val nullHopProv = UrlProvenance("https://example.invalid/a", null, Vector(null))
      val nullUrlsHop = UrlProvenance(
        "https://example.invalid/a",
        "https://cdn.example.invalid/b?sig=secret",
        Vector(UrlRedirectHop(null, null, 302))
      )
      assert(!allNullProv.redirected)
      assert(allNullProv.withoutRedirectQueries == allNullProv)
      assert(allNullProv.toString ==
        "UrlProvenance(initialUrl=null, finalUrl=null, redirects=null)")
      assert(nullHopProv.redirected)
      assert(nullHopProv.withoutRedirectQueries == nullHopProv)
      assert(nullHopProv.toString.contains("redirects=Vector(null)"))
      assert(nullUrlsHop.withoutRedirectQueries.finalUrl == "https://cdn.example.invalid/b")
      assert(!nullUrlsHop.toString.contains("sig=secret"))

      // 2) redirectSuffix and redirectDetailLines scrub embedded newlines into single-line output.
      val suffix = UrlProvenance.redirectSuffix(Some(redirectedProv))
      assert(suffix.nonEmpty)
      assert(!suffix.contains("\n"))
      assert(!suffix.contains("\u001b"))
      assert(!suffix.contains("top-sig"))
      val detailLines = UrlProvenance.redirectDetailLines("download\nforged", Some(redirectedProv))
      assert(detailLines.size == 3)
      detailLines.foreach: line =>
        assert(!line.contains("\n"))
        assert(!line.contains("\u001b"))
        assert(!line.contains("\u202e"))
        assert(!line.contains("top-sig"))

      // 3) ApplyPreflightError.render 1-arg binary compatibility and 2-arg redaction overload.
      val preflightErr    = ApplyPreflightError.SudoSymlinkNotAllowed(alpha)
      val oneArgPreflight = ApplyPreflightError.render(preflightErr)
      assert(oneArgPreflight ==
        "failed alpha: sudo symlinks are not allowed by policy.allowSudoSymlinks")
      val redactions      = SensitiveValueRedactions(Vector("alpha"))
      val twoArgPreflight = ApplyPreflightError.render(preflightErr, redactions)
      assert(
        twoArgPreflight ==
          "failed <redacted>: sudo symlinks are not allowed by policy.allowSudoSymlinks"
      )
      assert(ApplyPreflightError.render(preflightErr, null) == oneArgPreflight)

      // 4) Descriptive NullPointerException messages across all hardened core public renderers and helpers.
      val someNullProv: Option[UrlProvenance] = Some(null)
      assertNpeMessage("provenance must not be null")(UrlProvenance.redirectSuffix(null))
      assertNpeMessage("provenance must not contain null")(
        UrlProvenance.redirectSuffix(someNullProv)
      )
      assertNpeMessage("label must not be null")(UrlProvenance.redirectDetailLines(null, None))
      assertNpeMessage("provenance must not be null")(
        UrlProvenance.redirectDetailLines("download", null)
      )
      assertNpeMessage("provenance must not contain null")(
        UrlProvenance.redirectDetailLines("download", someNullProv)
      )
      assertNpeMessage("provenance must not be null")(UrlProvenance.redirectChainForDisplay(null))

      assertNpeMessage("error must not be null")(LockCommandError.renderLines(null))
      assertNpeMessage("error must not be null")(ApplyPreflightError.render(null))
      assertNpeMessage("error must not be null")(ApplyPreflightError.render(null, redactions))
      val nullToolPreflight = ApplyPreflightError.SudoSymlinkNotAllowed(null)
      assertNpeMessage("toolName must not be null")(ApplyPreflightError.render(nullToolPreflight))
      assertNpeMessage("toolName must not be null")(
        ApplyPreflightError.render(nullToolPreflight, redactions)
      )

      assertNpeMessage("error must not be null")(ToolInstallError.render(null))
      val nullProvDownload =
        ToolInstallError.DownloadFailed(alpha, "https://example.invalid/a", "failed", null)
      val someNullProvDownload =
        ToolInstallError.DownloadFailed(alpha, "https://example.invalid/a", "failed", someNullProv)
      val nullToolStaging = ToolInstallError.StagingFailed(null, "failed")
      assertNpeMessage("provenance must not be null")(ToolInstallError.render(nullProvDownload))
      assertNpeMessage("provenance must not contain null")(
        ToolInstallError.render(someNullProvDownload)
      )
      assertNpeMessage("toolName must not be null")(ToolInstallError.render(nullToolStaging))

      assertNpeMessage("error must not be null")(LockedApplyError.renderLines(null))

      val basePolicy = InstallPolicy(
        mode = PolicyMode.Strict,
        continueOnError = PolicyOverride.Disabled,
        appsDir = "/tmp/apps",
        allowSudoSymlinks = PolicyOverride.Disabled,
        allowDynamicLatestUrls = None,
        allowMissingChecksums = None,
        stateFile = None
      )
      val someNullOverride: Option[PolicyOverride] = Some(null)
      val nullModePolicy                           = basePolicy.copy(mode = null)
      val nullSudoPolicy                           = basePolicy.copy(allowSudoSymlinks = null)
      val nullContinuePolicy                       = basePolicy.copy(continueOnError = null)
      val nullDynamicPolicy                        = basePolicy.copy(allowDynamicLatestUrls = null)
      val someNullDynamicPolicy         = basePolicy.copy(allowDynamicLatestUrls = someNullOverride)
      val nullMissingChecksumPolicy     = basePolicy.copy(allowMissingChecksums = null)
      val someNullMissingChecksumPolicy = basePolicy.copy(allowMissingChecksums = someNullOverride)

      assertNpeMessage("policy must not be null")(ResolvedPolicy.fromManifest(
        "/tmp/apps",
        None,
        null
      ))
      assertNpeMessage("policy.mode must not be null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, nullModePolicy)
      )
      assertNpeMessage("policy.allowSudoSymlinks must not be null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, nullSudoPolicy)
      )
      assertNpeMessage("policy.continueOnError must not be null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, nullContinuePolicy)
      )
      assertNpeMessage("policy.allowDynamicLatestUrls must not be null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, nullDynamicPolicy)
      )
      assertNpeMessage("policy.allowDynamicLatestUrls must not contain null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, someNullDynamicPolicy)
      )
      assertNpeMessage("policy.allowMissingChecksums must not be null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, nullMissingChecksumPolicy)
      )
      assertNpeMessage("policy.allowMissingChecksums must not contain null")(
        ResolvedPolicy.fromManifest("/tmp/apps", None, someNullMissingChecksumPolicy)
      )

      assertNpeMessage("version must not be null")(ResolvedVersion.render(null))

      val nullValidationList = ResolvePlanError.ValidationFailed(null)
      val nullValidationElem =
        ResolvePlanError.ValidationFailed(Vector[binstaller.config.ValidationError](null))
      val nullSelectionList = ResolvePlanError.SelectionFailed(null)
      val nullSelectionElem = ResolvePlanError.SelectionFailed(Vector[String](null))
      assertNpeMessage("error must not be null")(ResolvePlanError.renderLines(null))
      assertNpeMessage("errors must not be null")(ResolvePlanError.renderLines(nullValidationList))
      assertNpeMessage("errors must not contain null entries")(
        ResolvePlanError.renderLines(nullValidationElem)
      )
      assertNpeMessage("messages must not be null")(ResolvePlanError.renderLines(nullSelectionList))
      assertNpeMessage("messages must not contain null entries")(
        ResolvePlanError.renderLines(nullSelectionElem)
      )

      assertNpeMessage("error must not be null")(ApplyParallelismError.render(null))
      assertNpeMessage("result must not be null")(TerminalToolResult.renderedLine(null))
      assertNpeMessage("result must not be null")(TerminalToolResult.line(null))
      assertNpeMessage("request must not be null")(
        SudoCredentialProvider.unavailable.requestSudoPassword(null)
      )

      assertNpeMessage("error must not be null")(LockFileError.render(null))
      assertNpeMessage("error must not be null")(LockFileError.render(null, redactions))
      assertNpeMessage("error must not be null")(ApplyStateError.render(null))
      assertNpeMessage("error must not be null")(ApplyStateError.render(null, redactions))

      val digestValue = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val nullAlgoChecksum  = ResolvedChecksum(null, digestValue, ResolvedChecksumSource.Configured)
      val nullValueChecksum =
        ResolvedChecksum(ChecksumAlgorithm.Sha256, null, ResolvedChecksumSource.Configured)
      val nullSourceChecksum = ResolvedChecksum(ChecksumAlgorithm.Sha256, digestValue, null)
      val nullProvDiscovered = ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digestValue,
        ResolvedChecksumSource.Discovered("https://example.invalid/SHA256SUMS", "alpha", null)
      )
      assertNpeMessage("checksum must not be null")(LockFileChecksum.fromResolved(null))
      assertNpeMessage("checksum.algorithm must not be null")(
        LockFileChecksum.fromResolved(nullAlgoChecksum)
      )
      assertNpeMessage("checksum.value must not be null")(
        LockFileChecksum.fromResolved(nullValueChecksum)
      )
      assertNpeMessage("checksum.source must not be null")(
        LockFileChecksum.fromResolved(nullSourceChecksum)
      )
      assertNpeMessage("checksum.source.provenance must not be null")(
        LockFileChecksum.fromResolved(nullProvDiscovered)
      )

      val baseLockTool = LockFileTool(
        name = alpha,
        resolvedVersion = Some("1.0.0"),
        versionProvenance = None,
        downloadProvenance = UrlProvenance.direct("https://example.invalid/alpha"),
        sizeBytes = Some(10L),
        checksum = None,
        dynamicSource = false
      )
      val nullElementTools   = Vector[LockFileTool](null)
      val nullOptCheckTools  = Vector(baseLockTool.copy(checksum = null))
      val someNullCheckTools =
        Vector(baseLockTool.copy(checksum = Some(null.asInstanceOf[LockFileChecksum])))
      val nullCheckSourceTools =
        Vector(baseLockTool.copy(checksum = Some(LockFileChecksum("sha256", checksum, null))))
      assertNpeMessage("tools must not be null")(LockFileChecksum.summary(null))
      assertNpeMessage("tools must not contain null entries")(
        LockFileChecksum.summary(nullElementTools)
      )
      assertNpeMessage("tool.checksum must not be null")(
        LockFileChecksum.summary(nullOptCheckTools)
      )
      assertNpeMessage("tool.checksum must not contain null")(
        LockFileChecksum.summary(someNullCheckTools)
      )
      assertNpeMessage("checksum.source must not be null")(
        LockFileChecksum.summary(nullCheckSourceTools)
      )

      val validSummaryTools = Vector(
        baseLockTool.copy(checksum = Some(LockFileChecksum("sha256", checksum))),
        baseLockTool.copy(checksum =
          Some(LockFileChecksum(
            "sha256",
            checksum,
            LockedChecksumSource.Discovered(
              "https://example.invalid/SHA256SUMS",
              "alpha",
              UrlProvenance.direct("https://example.invalid/SHA256SUMS")
            )
          ))
        ),
        baseLockTool.copy(checksum = Some(LockFileChecksum.inspected("sha256", checksum))),
        baseLockTool
      )
      assert(
        LockFileChecksum.summary(validSummaryTools) ==
          "configured 1, discovered 1, inspected 1, missing 1"
      )

    test(
      "injected ProfileSource and ApplyStateStore null returns convert into typed errors without throwing"
    ):
      val profileNullCases: Vector[
        (Either[ConfigLoadError, BinaryDistributionProfile], String)
      ] = Vector(
        (null, "profile source returned null"),
        (Left(null), "profile source returned null error"),
        (Right(null), "profile source returned null profile")
      )

      profileNullCases.foreach: (returned, expectedMessage) =>
        val brokenSource = new ProfileSource:
          override def load(
              configPath: String
          ): Either[ConfigLoadError, BinaryDistributionProfile] = returned
          def load(
              input: ProfileInput
          ): Either[ConfigLoadError, BinaryDistributionProfile] = returned
        val service = installer(ThrowingHttpTextClient(), profileSource = brokenSource)

        val yamlPlan = service.plan(PlanRequest(ProfileInput.Yaml(profileYaml)))
        assert(yamlPlan ==
          Left(ResolvePlanError.ConfigLoadFailed(ConfigLoadError.ParseFailed(expectedMessage))))

        val filePath = Path.of("custom-profile.yaml")
        val filePlan = service.plan(PlanRequest(ProfileInput.File(filePath)))
        assert(filePlan == Left(ResolvePlanError.ConfigLoadFailed(
          ConfigLoadError.ReadFailed(filePath, expectedMessage)
        )))

        val nullFilePlan = service.plan(PlanRequest(ProfileInput.File(null)))
        assert(nullFilePlan ==
          Left(ResolvePlanError.ConfigLoadFailed(ConfigLoadError.ParseFailed(expectedMessage))))

        val legacyFilePlan = service.plan(legacyOptions())
        assert(legacyFilePlan.status == InstallerRunStatus.Failed)
        assert(legacyFilePlan.lines.exists(line =>
          line.contains("config read failed") && line.contains(expectedMessage)
        ))

        val legacyInvalidPathPlan = service.plan(legacyOptions().copy(configPath = "bad\u0000path"))
        assert(legacyInvalidPathPlan.status == InstallerRunStatus.Failed)
        assert(legacyInvalidPathPlan.lines.exists(line =>
          line.contains("config parse failed") && line.contains(expectedMessage)
        ))

        val legacyNullPathPlan = service.plan(legacyOptions().copy(configPath = null))
        assert(legacyNullPathPlan.status == InstallerRunStatus.Failed)
        assert(legacyNullPathPlan.lines.exists(line =>
          line.contains("config parse failed") && line.contains(expectedMessage)
        ))

      val stateLoadNullCases: Vector[(Either[ApplyStateError, Option[ApplyState]], String)] =
        Vector(
          (null, "apply state store returned null"),
          (Left(null), "apply state store returned null error"),
          (Right(null), "apply state store returned null state option"),
          (
            Right(Some(null.asInstanceOf[ApplyState])),
            "apply state store returned null state"
          )
        )

      stateLoadNullCases.foreach: (returned, expectedMessage) =>
        val brokenStateStore = new ApplyStateStore:
          val cwd: Path = Path.of(".").toAbsolutePath.normalize()
          def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = returned
          def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = Right(())
        val service = installer(ThrowingHttpTextClient(), stateStore = brokenStateStore)
        val result  = service.apply(legacyOptions(statePath = Some("broken.state.json")))
        assert(result.status == InstallerRunStatus.Failed)
        assert(result.lines.exists(line =>
          line.contains("state read failed") && line.contains(expectedMessage)
        ))

      val stateSaveNullCases: Vector[(Either[ApplyStateError, Unit], String)] = Vector(
        (null, "apply state store returned null"),
        (Left(null), "apply state store returned null error"),
        (
          Right(null).asInstanceOf[Either[ApplyStateError, Unit]],
          "apply state store returned null result"
        )
      )

      val installSpecs = installSpecsByTool(testResolutionOptions)
      stateSaveNullCases.foreach: (returned, expectedMessage) =>
        val brokenStateStore = new ApplyStateStore:
          val cwd: Path = Path.of(".").toAbsolutePath.normalize()
          def load(path: Path): Either[ApplyStateError, Option[ApplyState]]      = Right(None)
          def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = returned
        val service = BinaryInstallerService.resolving(
          ThrowingHttpTextClient(),
          DirectBinaryInstaller(
            NoDownloadClient(),
            new DelegatingInstallFileSystem(InstallFileSystem.nio):
              override def isSymbolicLink(path: Path): Boolean                    = false
              override def isRegularFile(path: Path): Boolean                     = true
              override def readInstalledVersion(installDir: Path): Option[String] =
                if installDir.toString.endsWith("/alpha") then Some("1.0.0") else Some("2.0.0")
              override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
                val digest      = Sha256Digest.fromString(checksum).toOption.get
                val (name, ver) =
                  if installDir.toString.endsWith("/alpha") then ("alpha", "1.0.0")
                  else ("beta", "2.0.0")
                Some(InstalledMetadata(
                  ver,
                  digest,
                  Vector(InstalledFileChecksum(s"bin/$name", digest)),
                  installSpecs.get(name)
                ))
              override def verifyInstalledChecksums(
                  installDir: Path,
                  meta: InstalledMetadata
              ): Boolean = true
          ),
          brokenStateStore,
          CountingMetadataClient(),
          RecordingLockFileStore(),
          resolutionOptions = testResolutionOptions,
          profileSource = ProfileSource.yamlText(profileYaml)
        )
        val result = service.apply(
          legacyOptions(statePath = Some("broken.state.json")).copy(resetState = ResetState.Enabled)
        )
        assert(result.status == InstallerRunStatus.Failed)
        // Both tools are skipped on disk, so the save of a skip is what fails, not a download.
        assert(result.skippedTools == 2)
        assert(result.lines.exists(line =>
          line.contains("state write failed") && line.contains(expectedMessage)
        ))

    test(
      "custom HttpTextClient returning inner null fields fails cleanly in PlanResolver.resolve"
    ):
      val versionUrl  = "https://example.invalid/alpha-version"
      val checksumUrl = "https://example.invalid/SHA256SUMS"
      val dynamicYaml = s"""apiVersion: binstaller.io/v1alpha1
                           |kind: BinaryDistributionProfile
                           |metadata:
                           |  name: consumer-http-nulls
                           |spec:
                           |  policy:
                           |    appsDir: /tmp/binstaller-consumer-api/apps
                           |  vars: {}
                           |  versions:
                           |    alpha:
                           |      resolver:
                           |        type: http-text
                           |        url: $versionUrl
                           |  plan:
                           |    - name: alpha
                           |      kind: binary-tool
                           |      spec:
                           |        versionRef: alpha
                           |        installDir: /tmp/binstaller-consumer-api/apps/alpha
                           |        download:
                           |          url: https://example.invalid/alpha
                           |          filename: alpha
                           |          checksum:
                           |            algorithm: sha256
                           |            discover:
                           |              type: sha256sum
                           |              url: $checksumUrl
                           |        executables:
                           |          - path: bin/alpha
                           |""".stripMargin
      val profile = ConfigModule.loadString(dynamicYaml) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected load error: $error")

      val invalidProvenances = Vector(
        UrlProvenance(null, versionUrl, Vector.empty),
        UrlProvenance(versionUrl, null, Vector.empty),
        UrlProvenance(versionUrl, versionUrl, null),
        UrlProvenance(versionUrl, versionUrl, Vector(null)),
        UrlProvenance(versionUrl, versionUrl, Vector(UrlRedirectHop(null, versionUrl, 302))),
        UrlProvenance(versionUrl, versionUrl, Vector(UrlRedirectHop(versionUrl, null, 302)))
      )
      val baseHttpNullCases
          : Vector[(String, String => Either[HttpTextError, HttpTextResponse], String)] = Vector(
        (
          "left-null-fields",
          _ => Left(HttpTextError(null, null, null)),
          "HTTP text client returned null error message"
        ),
        (
          "left-some-null-provenance",
          url => Left(HttpTextError(url, "upstream failed", Some(null))),
          "upstream failed"
        ),
        (
          "left-invalid-provenance",
          url => Left(HttpTextError(url, "upstream failed", Some(UrlProvenance(null, url, null)))),
          "upstream failed"
        ),
        (
          "right-null-text",
          url => Right(HttpTextResponse(null, UrlProvenance.direct(url))),
          "HTTP text client returned null text"
        ),
        (
          "right-null-provenance",
          _ => Right(HttpTextResponse("1.0.0", null)),
          "HTTP text client returned null provenance"
        )
      )
      val httpNullCases = baseHttpNullCases ++ invalidProvenances.zipWithIndex.map:
        (badProv, idx) =>
          (
            s"right-invalid-provenance-$idx",
            (_: String) => Right(HttpTextResponse("1.0.0", badProv)),
            "HTTP text client returned invalid provenance"
          )

      httpNullCases.foreach: (label, respond, expectedSubstring) =>
        val client = new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            respond(url)
        PlanResolver.resolve(profile, testResolutionOptions, client) match
          case Left(ResolvePlanError.ValidationFailed(errors)) =>
            assert(errors.exists(error =>
              error.path == "spec.versions.alpha.resolver.url" &&
                error.message.contains(expectedSubstring)
            ))
            assert(errors.exists(error =>
              error.path == "spec.plan[0].spec.download.checksum.discover.url" &&
                error.message.contains(expectedSubstring)
            ))
          case other => throw new java.lang.AssertionError(
              s"expected ValidationFailed for $label, got $other"
            )

    test(
      "custom BinaryMetadataClient returning inner null fields fails cleanly across lock and --locked plan/apply"
    ):
      val validDigest = Sha256Digest.fromString(checksum) match
        case Right(value) => value
        case Left(error)  => throw new java.lang.AssertionError(s"unexpected digest error: $error")
      val lockTarget   = Path.of("consumer-metadata-nulls.lock.json")
      val validBacking = scala.collection.mutable.HashMap.empty[Path, LockFile]
      val validStore   = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] =
          validBacking.get(path).toRight(LockFileError.Missing(path))
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
          val _ = validBacking.put(path, lockFile)
          Right(())

      val initialLock = installer(ThrowingHttpTextClient(), lockFileStore = validStore)
        .lock(LockRequest(ProfileInput.Yaml(profileYaml), lockTarget))
      assert(initialLock.isRight)

      val metadataNullCases: Vector[
        (String, String => Either[BinaryMetadataError, BinaryMetadata], String)
      ] = Vector(
        (
          "left-null-fields",
          _ => Left(BinaryMetadataError(null, null, null)),
          "binary metadata client returned null error message"
        ),
        (
          "left-some-null-provenance",
          url => Left(BinaryMetadataError(url, "metadata boom", Some(null))),
          "metadata boom"
        ),
        (
          "left-invalid-provenance",
          url =>
            Left(BinaryMetadataError(url, "metadata boom", Some(UrlProvenance(null, url, null)))),
          "metadata boom"
        ),
        (
          "right-null-provenance",
          _ => Right(BinaryMetadata(Some(1L), null, Some(validDigest))),
          "binary metadata client returned null provenance"
        ),
        (
          "right-invalid-provenance-url",
          url =>
            Right(BinaryMetadata(
              Some(1L),
              UrlProvenance(url, null, Vector.empty),
              Some(validDigest)
            )),
          "binary metadata client returned invalid provenance"
        ),
        (
          "right-invalid-provenance-hop",
          url =>
            Right(BinaryMetadata(
              Some(1L),
              UrlProvenance(url, url, Vector(UrlRedirectHop(url, null, 302))),
              Some(validDigest)
            )),
          "binary metadata client returned invalid provenance"
        ),
        (
          "right-null-sizeBytes",
          url => Right(BinaryMetadata(null, UrlProvenance.direct(url), Some(validDigest))),
          "binary metadata client returned null sizeBytes"
        ),
        (
          "right-some-null-sizeBytes",
          url =>
            Right(BinaryMetadata(
              Some(null).asInstanceOf[Option[Long]],
              UrlProvenance.direct(url),
              Some(validDigest)
            )),
          "binary metadata client returned null sizeBytes value"
        ),
        (
          "right-null-sha256",
          url => Right(BinaryMetadata(Some(1L), UrlProvenance.direct(url), null)),
          "binary metadata client returned null sha256"
        ),
        (
          "right-some-null-sha256",
          url => Right(BinaryMetadata(Some(1L), UrlProvenance.direct(url), Some(null))),
          "binary metadata client returned null sha256 value"
        )
      )

      val lockedOpts = legacyOptions(
        lockPath = lockTarget.toString,
        lockedApply = LockedApplyMode.Enabled
      )

      metadataNullCases.foreach: (label, inspect, expectedSubstring) =>
        val brokenMetadata: BinaryMetadataClient = url => inspect(url)
        val service                              = installer(
          ThrowingHttpTextClient(),
          metadataClient = brokenMetadata,
          lockFileStore = validStore
        )

        service.lock(LockRequest(ProfileInput.Yaml(profileYaml), lockTarget)) match
          case Left(LockCommandError.InspectionFailed(_, message)) =>
            assert(message.contains(expectedSubstring))
          case other => throw new java.lang.AssertionError(
              s"expected InspectionFailed for $label, got $other"
            )

        val lockedPlan = service.plan(lockedOpts)
        assert(lockedPlan.status == InstallerRunStatus.Failed)
        assert(lockedPlan.lines.exists(_.contains(expectedSubstring)))

        val lockedApply = service.apply(lockedOpts)
        assert(lockedApply.status == InstallerRunStatus.Failed)
        assert(lockedApply.lines.exists(_.contains(expectedSubstring)))

    test(
      "custom ApplyStateStore returning structurally invalid ApplyState records fails with DecodeFailed"
    ):
      val alphaName = ToolName.fromString("alpha").toOption.get
      val validProv = UrlProvenance.direct("https://example.invalid/alpha-1.0.0")
      val validTool = ApplyStateTool(
        name = alphaName,
        status = ApplyStateToolStatus.Completed,
        installDir = Some("/tmp/binstaller-consumer-api/apps/alpha"),
        message = None,
        download = Some(validProv)
      )
      val invalidStates: Vector[(String, ApplyState)] = Vector(
        "null-profileName" -> ApplyState(ApplyState.schemaVersion, null, "fp", Vector.empty),
        "null-manifestFingerprint" ->
          ApplyState(ApplyState.schemaVersion, "consumer-api", null, Vector.empty),
        "null-tools"        -> ApplyState(ApplyState.schemaVersion, "consumer-api", "fp", null),
        "null-tool-element" ->
          ApplyState(ApplyState.schemaVersion, "consumer-api", "fp", Vector(null)),
        "null-tool-name" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(name = null))
        ),
        "null-tool-status" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(status = null))
        ),
        "null-tool-installDir" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(installDir = null))
        ),
        "some-null-installDir" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(installDir = Some(null)))
        ),
        "null-tool-message" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(message = null))
        ),
        "some-null-message" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(message = Some(null)))
        ),
        "null-tool-download" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(download = null))
        ),
        "some-null-download" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(download = Some(null)))
        ),
        "invalid-download-prov" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(download =
            Some(UrlProvenance(null, validProv.finalUrl, Vector.empty))
          ))
        ),
        "invalid-download-hop" -> ApplyState(
          ApplyState.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(download =
            Some(UrlProvenance(
              validProv.initialUrl,
              validProv.finalUrl,
              Vector(UrlRedirectHop(validProv.initialUrl, null, 302))
            ))
          ))
        )
      )

      invalidStates.foreach: (label, badState) =>
        val brokenStateStore = new ApplyStateStore:
          val cwd: Path = Path.of(".").toAbsolutePath.normalize()
          def load(path: Path): Either[ApplyStateError, Option[ApplyState]] = Right(Some(badState))
          def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] = Right(())
        val service = installer(ThrowingHttpTextClient(), stateStore = brokenStateStore)
        val result  = service.apply(legacyOptions(statePath = Some(s"$label.state.json")))
        assert(result.status == InstallerRunStatus.Failed)
        assert(result.lines.exists(_.contains("state decode failed")))

    test(
      "custom LockFileStore returning structurally invalid LockFile records fails safely across --locked plan/apply and service.lock"
    ):
      val alphaName = ToolName.fromString("alpha").toOption.get
      val validProv = UrlProvenance.direct("https://example.invalid/alpha-1.0.0")
      val validTool = LockFileTool(
        name = alphaName,
        resolvedVersion = Some("1.0.0"),
        versionProvenance = None,
        downloadProvenance = validProv,
        sizeBytes = Some(1L),
        checksum = Some(LockFileChecksum("sha256", checksum)),
        dynamicSource = false
      )
      val invalidLocks: Vector[(String, LockFile)] = Vector(
        "null-profileName"         -> LockFile(LockFile.schemaVersion, null, "fp", Vector.empty),
        "null-manifestFingerprint" ->
          LockFile(LockFile.schemaVersion, "consumer-api", null, Vector.empty),
        "null-tools"        -> LockFile(LockFile.schemaVersion, "consumer-api", "fp", null),
        "null-tool-element" -> LockFile(LockFile.schemaVersion, "consumer-api", "fp", Vector(null)),
        "null-tool-name"    -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(name = null))
        ),
        "null-resolvedVersion" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(resolvedVersion = null))
        ),
        "some-null-version" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(resolvedVersion = Some(null)))
        ),
        "null-versionProvenance" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(versionProvenance = null))
        ),
        "some-null-versionProv" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(versionProvenance = Some(null)))
        ),
        "invalid-versionProv" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(versionProvenance =
            Some(UrlProvenance(null, "https://v", Vector.empty))
          ))
        ),
        "null-downloadProvenance" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(downloadProvenance = null))
        ),
        "invalid-downloadProv-url" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(downloadProvenance =
            UrlProvenance(validProv.initialUrl, null, Vector.empty)
          ))
        ),
        "invalid-downloadProv-hop" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(downloadProvenance =
            UrlProvenance(validProv.initialUrl, validProv.finalUrl, Vector(null))
          ))
        ),
        "null-sizeBytes" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(sizeBytes = null))
        ),
        "some-null-sizeBytes" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(sizeBytes = Some(null).asInstanceOf[Option[Long]]))
        ),
        "null-checksum" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum = null))
        ),
        "some-null-checksum" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum = Some(null)))
        ),
        "null-checksum-algorithm" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum = Some(LockFileChecksum(null, checksum))))
        ),
        "null-checksum-value" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum = Some(LockFileChecksum("sha256", null))))
        ),
        "null-checksum-source" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum = Some(LockFileChecksum("sha256", checksum, null))))
        ),
        "null-discovered-url" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum =
            Some(LockFileChecksum(
              "sha256",
              checksum,
              LockedChecksumSource.Discovered(null, "alpha", validProv)
            ))
          ))
        ),
        "null-discovered-file" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum =
            Some(LockFileChecksum(
              "sha256",
              checksum,
              LockedChecksumSource.Discovered("https://s", null, validProv)
            ))
          ))
        ),
        "null-discovered-prov" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum =
            Some(LockFileChecksum(
              "sha256",
              checksum,
              LockedChecksumSource.Discovered("https://s", "alpha", null)
            ))
          ))
        ),
        "invalid-discovered-prov" -> LockFile(
          LockFile.schemaVersion,
          "consumer-api",
          "fp",
          Vector(validTool.copy(checksum =
            Some(LockFileChecksum(
              "sha256",
              checksum,
              LockedChecksumSource.Discovered(
                "https://s",
                "alpha",
                UrlProvenance(null, "https://s", Vector.empty)
              )
            ))
          ))
        )
      )

      invalidLocks.foreach: (label, badLock) =>
        val lockPath  = Path.of(s"invalid-$label.lock.json")
        var savedLock = Option.empty[LockFile]
        val store     = new LockFileStore:
          def load(path: Path): Either[LockFileError, LockFile]                 = Right(badLock)
          def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
            savedLock = Some(lockFile)
            Right(())
        val service = installer(ThrowingHttpTextClient(), lockFileStore = store)
        val opts    =
          legacyOptions(lockPath = lockPath.toString, lockedApply = LockedApplyMode.Enabled)

        val lockedPlan = service.plan(opts)
        assert(lockedPlan.status == InstallerRunStatus.Failed)
        assert(lockedPlan.lines.exists(_.contains("lock decode failed")))

        val lockedApply = service.apply(opts)
        assert(lockedApply.status == InstallerRunStatus.Failed)
        assert(lockedApply.lines.exists(_.contains("lock decode failed")))

        val regenerated = service.lock(LockRequest(ProfileInput.Yaml(profileYaml), lockPath))
        assert(regenerated.isRight)
        assert(savedLock.isDefined)

    test(
      "custom BinaryDownloadClient returning inner null fields fails cleanly, discards artifacts, and preserves continueOnError"
    ):
      val tempRoot = java.nio.file.Files.createTempDirectory("binstaller-consumer-download-nulls-")
      try
        val appsDir   = java.nio.file.Files.createDirectories(tempRoot.resolve("apps"))
        val alphaDir  = appsDir.resolve("alpha")
        val betaDir   = appsDir.resolve("beta")
        val alphaBin  = alphaDir.resolve("bin/alpha")
        val betaBytes = "beta-payload".getBytes(java.nio.charset.StandardCharsets.UTF_8)
        val betaHash  = Sha256Digest.fromString(
          java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(betaBytes)
            .map(b => f"${b & 0xff}%02x")
            .mkString
        ).toOption.get
        val continueYaml = s"""apiVersion: binstaller.io/v1alpha1
                              |kind: BinaryDistributionProfile
                              |metadata:
                              |  name: consumer-download-nulls
                              |spec:
                              |  policy:
                              |    appsDir: $appsDir
                              |    continueOnError: true
                              |  vars: {}
                              |  versions:
                              |    alpha: "1.0.0"
                              |    beta: "2.0.0"
                              |  plan:
                              |    - name: alpha
                              |      kind: binary-tool
                              |      spec:
                              |        versionRef: alpha
                              |        installDir: $alphaDir
                              |        download:
                              |          url: https://example.invalid/alpha-$${version}
                              |          filename: alpha
                              |        executables:
                              |          - path: bin/alpha
                              |    - name: beta
                              |      kind: binary-tool
                              |      spec:
                              |        versionRef: beta
                              |        installDir: $betaDir
                              |        download:
                              |          url: https://example.invalid/beta-$${version}
                              |          filename: beta
                              |          checksum:
                              |            algorithm: sha256
                              |            value: ${betaHash.value}
                              |        executables:
                              |          - path: bin/beta
                              |""".stripMargin

        val badAlphaCases: Vector[
          (String, (String, Path) => Either[BinaryDownloadError, BinaryDownloadArtifact], String)
        ] = Vector(
          (
            "left-null-fields",
            (_, _) => Left(BinaryDownloadError(null, null, null)),
            "download client returned null error message"
          ),
          (
            "left-null-provenance",
            (url, _) => Left(BinaryDownloadError(url, "upstream boom", null)),
            "upstream boom"
          ),
          (
            "left-some-null-provenance",
            (url, _) => Left(BinaryDownloadError(url, "upstream boom", Some(null))),
            "upstream boom"
          ),
          (
            "left-invalid-provenance",
            (url, _) =>
              Left(BinaryDownloadError(url, "upstream boom", Some(UrlProvenance(null, url, null)))),
            "upstream boom"
          ),
          (
            "right-null-path",
            (url, _) =>
              Right(BinaryDownloadArtifact(null, UrlProvenance.direct(url), betaHash, 1L)),
            "download client returned null artifact path"
          ),
          (
            "right-null-sha256",
            (url, file) => Right(BinaryDownloadArtifact(file, UrlProvenance.direct(url), null, 1L)),
            "download client returned null sha256"
          ),
          (
            "right-null-provenance",
            (_, file) => Right(BinaryDownloadArtifact(file, null, betaHash, 1L)),
            "download client returned null provenance"
          ),
          (
            "right-invalid-provenance-url",
            (url, file) =>
              Right(BinaryDownloadArtifact(
                file,
                UrlProvenance(url, null, Vector.empty),
                betaHash,
                1L
              )),
            "download client returned invalid provenance"
          ),
          (
            "right-invalid-provenance-hop",
            (url, file) =>
              Right(BinaryDownloadArtifact(
                file,
                UrlProvenance(url, url, Vector(UrlRedirectHop(url, null, 302))),
                betaHash,
                1L
              )),
            "download client returned invalid provenance"
          )
        )

        badAlphaCases.foreach: (label, alphaReply, expectedSubstring) =>
          deleteRecursivelyBestEffort(alphaDir)
          deleteRecursivelyBestEffort(betaDir)
          java.nio.file.Files.createDirectories(alphaBin.getParent)
          java.nio.file.Files.writeString(alphaBin, "existing-alpha")
          val tempArtifact = java.nio.file.Files.createTempFile(tempRoot, s"$label-", ".bin")
          java.nio.file.Files.writeString(tempArtifact, "bad-alpha")

          val client = new BinaryDownloadClient:
            def downloadArtifactWithProvenance(
                url: String,
                progressObserver: BinaryDownloadProgressObserver
            ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
              if url.contains("alpha") then alphaReply(url, tempArtifact)
              else
                val betaFile = java.nio.file.Files.createTempFile(tempRoot, s"$label-beta-", ".bin")
                java.nio.file.Files.write(betaFile, betaBytes)
                Right(BinaryDownloadArtifact(
                  betaFile,
                  UrlProvenance.direct(url),
                  betaHash,
                  betaBytes.length.toLong
                ))

          val stateStore = RecordingStateStore()
          val service    = BinaryInstallerService.resolving(
            ThrowingHttpTextClient(),
            DirectBinaryInstaller(client, InstallFileSystem.nio),
            stateStore,
            CountingMetadataClient(),
            RecordingLockFileStore(),
            resolutionOptions = testResolutionOptions,
            profileSource = ProfileSource.yamlText(continueYaml)
          )

          val applied = service.apply(legacyOptions(statePath = Some(s"$label.state.json")))
          assert(applied.status == InstallerRunStatus.Failed)
          assert(applied.lines.exists(line =>
            line.contains("failed alpha: download:") && line.contains(expectedSubstring)
          ))
          assert(!applied.lines.exists(_.contains("NullPointerException")))
          assert(java.nio.file.Files.readString(alphaBin) == "existing-alpha")
          assert(java.nio.file.Files.readString(betaDir.resolve("bin/beta")) == "beta-payload")
          assert(stateStore.saveCalls >= 1)
          if label.startsWith("right-") && label != "right-null-path" then
            assert(!java.nio.file.Files.exists(tempArtifact))
          else
            val _ = java.nio.file.Files.deleteIfExists(tempArtifact)
      finally deleteRecursivelyBestEffort(tempRoot)

    test("custom CommandExecutor returning Right(null) is rejected as SymlinkFailed"):
      val tempRoot = java.nio.file.Files.createTempDirectory("binstaller-consumer-exec-right-null-")
      try
        val appsDir    = java.nio.file.Files.createDirectories(tempRoot.resolve("apps"))
        val installDir = appsDir.resolve("alpha")
        val linkTarget = tempRoot.resolve("sudo-bin/alpha")
        val sudoYaml   = s"""apiVersion: binstaller.io/v1alpha1
                            |kind: BinaryDistributionProfile
                            |metadata:
                            |  name: consumer-sudo-right-null
                            |spec:
                            |  policy:
                            |    appsDir: $appsDir
                            |    allowSudoSymlinks: true
                            |  vars: {}
                            |  versions:
                            |    alpha: "1.0.0"
                            |  plan:
                            |    - name: alpha
                            |      kind: binary-tool
                            |      spec:
                            |        versionRef: alpha
                            |        installDir: $installDir
                            |        download:
                            |          url: https://example.invalid/alpha
                            |          filename: alpha
                            |        executables:
                            |          - path: bin/alpha
                            |        symlinks:
                            |          - path: $linkTarget
                            |            target: bin/alpha
                            |            sudo: true
                            |""".stripMargin
        val payload = "alpha-bin".getBytes(java.nio.charset.StandardCharsets.UTF_8)
        val digest  = Sha256Digest.fromString(
          java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(payload)
            .map(b => f"${b & 0xff}%02x")
            .mkString
        ).toOption.get
        val client = new BinaryDownloadClient:
          def downloadArtifactWithProvenance(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
            val file = java.nio.file.Files.createTempFile(tempRoot, "alpha-", ".bin")
            java.nio.file.Files.write(file, payload)
            Right(BinaryDownloadArtifact(file, UrlProvenance.direct(url), digest, payload.length))

        val nullResultExec = new CommandExecutor:
          def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
            Right(null).asInstanceOf[Either[CommandExecutionError, Unit]]

        val service = BinaryInstallerService.resolving(
          ThrowingHttpTextClient(),
          DirectBinaryInstaller(
            client,
            InstallFileSystem.nio,
            nullResultExec,
            SudoCredentialProvider.unavailable
          ),
          RecordingStateStore(),
          CountingMetadataClient(),
          RecordingLockFileStore(),
          resolutionOptions = testResolutionOptions,
          profileSource = ProfileSource.yamlText(sudoYaml)
        )

        val result = service.apply(legacyOptions())
        assert(result.status == InstallerRunStatus.Failed)
        assert(result.lines.exists(line =>
          line.contains("failed alpha: symlink:") &&
            line.contains("command executor returned null result")
        ))
      finally deleteRecursivelyBestEffort(tempRoot)

  private def installer(
      httpTextClient: HttpTextClient,
      stateStore: ApplyStateStore = RecordingStateStore(),
      metadataClient: BinaryMetadataClient = CountingMetadataClient(),
      lockFileStore: LockFileStore = RecordingLockFileStore(),
      profileSource: ProfileSource = ProfileSource.yamlText(profileYaml),
      resolutionOptions: ResolutionOptions = testResolutionOptions
  ): BinaryInstaller = BinaryInstallerService.resolving(
    httpTextClient,
    DirectBinaryInstaller(NoDownloadClient(), InstallFileSystem.nio),
    stateStore,
    metadataClient,
    lockFileStore,
    resolutionOptions = resolutionOptions,
    profileSource = profileSource
  )

  /**
   * Install-spec digest of each `profileYaml` tool, keyed by tool name, as apply would record it
   * under `resolutionOptions`. Fake ports report it so their synthesised metadata can be skipped;
   * resolving with the service's own options keeps a templated path or URL in step with it.
   */
  private def installSpecsByTool(resolutionOptions: ResolutionOptions): Map[String, Sha256Digest] =
    installer(ThrowingHttpTextClient(), resolutionOptions = resolutionOptions)
      .plan(PlanRequest(ProfileInput.Yaml(profileYaml))) match
      case Right(plan) => plan.tools.map(tool =>
          tool.name.value -> InstalledMetadata.installSpecSha256For(tool)
        ).toMap
      case Left(error) => throw new java.lang.AssertionError(s"expected resolved plan, got $error")

  private def legacyOptions(
      statePath: Option[String] = None,
      lockPath: String = LockOptions.defaultOutputPath,
      lockedApply: LockedApplyMode = LockedApplyMode.Disabled
  ): InstallerOptions = InstallerOptions(
    configPath = "ignored-by-inline-source.yaml",
    statePath = statePath,
    resetState = ResetState.Disabled,
    verboseOutput = VerboseOutput.Disabled,
    lockPath = lockPath,
    lockedApply = lockedApply
  )

  private val profileYaml: String = s"""
                                       |apiVersion: binstaller.io/v1alpha1
                                       |kind: BinaryDistributionProfile
                                       |metadata:
                                       |  name: consumer-api
                                       |spec:
                                       |  policy:
                                       |    appsDir: /tmp/binstaller-consumer-api/apps
                                       |  vars: {}
                                       |  versions:
                                       |    alpha: "1.0.0"
                                       |    beta: "2.0.0"
                                       |  plan:
                                       |    - name: alpha
                                       |      kind: binary-tool
                                       |      spec:
                                       |        versionRef: alpha
                                       |        installDir: /tmp/binstaller-consumer-api/apps/alpha
                                       |        download:
                                       |          url: https://example.invalid/alpha-$${version}
                                       |          filename: alpha
                                       |          checksum:
                                       |            algorithm: sha256
                                       |            value: $checksum
                                       |        executables:
                                       |          - path: bin/alpha
                                       |    - name: beta
                                       |      kind: binary-tool
                                       |      spec:
                                       |        versionRef: beta
                                       |        installDir: /tmp/binstaller-consumer-api/apps/beta
                                       |        download:
                                       |          url: https://example.invalid/beta-$${version}
                                       |          filename: beta
                                       |          checksum:
                                       |            algorithm: sha256
                                       |            value: $checksum
                                       |        executables:
                                       |          - path: bin/beta
                                       |""".stripMargin

  private final class ThrowingHttpTextClient extends HttpTextClient:
    var calls: Int = 0

    def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
      calls += 1
      throw new java.lang.AssertionError(s"unexpected HTTP resolver call for $url")

  private object ThrowingHttpTextClient:
    def apply(): ThrowingHttpTextClient = new ThrowingHttpTextClient

  private final class NoDownloadClient extends BinaryDownloadClient:

    def downloadArtifactWithProvenance(
        url: String,
        progressObserver: BinaryDownloadProgressObserver
    ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
      throw new java.lang.AssertionError(s"unexpected download for $url")

  private object NoDownloadClient:
    def apply(): NoDownloadClient = new NoDownloadClient

  private final class CountingMetadataClient extends BinaryMetadataClient:
    var calls: Int = 0

    def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] =
      calls += 1
      Right(BinaryMetadata(
        sizeBytes = Some(1L),
        provenance = UrlProvenance.direct(url),
        sha256 = Sha256Digest.fromString(checksum).toOption
      ))

  private object CountingMetadataClient:
    def apply(): CountingMetadataClient = new CountingMetadataClient

  private final class RecordingLockFileStore extends LockFileStore:
    var loadCalls: Int                  = 0
    var saved: Option[(Path, LockFile)] = None

    def load(path: Path): Either[LockFileError, LockFile] =
      loadCalls += 1
      Left(LockFileError.Missing(path))

    def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
      saved = Some(path -> lockFile)
      Right(())

  private object RecordingLockFileStore:
    def apply(): RecordingLockFileStore = new RecordingLockFileStore

  private final class RecordingStateStore extends ApplyStateStore:
    val cwd: Path      = Path.of(".").toAbsolutePath.normalize()
    var loadCalls: Int = 0
    var saveCalls: Int = 0

    def load(path: Path): Either[ApplyStateError, Option[ApplyState]] =
      loadCalls += 1
      Right(None)

    def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
      saveCalls += 1
      Right(())

  private object RecordingStateStore:
    def apply(): RecordingStateStore = new RecordingStateStore

  private def deleteRecursivelyBestEffort(root: Path): Unit =
    val _ = scala.util.Try:
      if java.nio.file.Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS) then
        scala.util.Using.resource(java.nio.file.Files.walk(root)): stream =>
          stream
            .sorted(java.util.Comparator.reverseOrder())
            .forEach: path =>
              val _ = scala.util.Try(java.nio.file.Files.deleteIfExists(path))

  private final class ConsumerDecorator(underlying: InstallFileSystem)
      extends DelegatingInstallFileSystem(underlying):
    var overriddenVersionCalls: Int = 0

    override def readInstalledVersion(installDir: Path): Option[String] =
      overriddenVersionCalls += 1
      delegate.readInstalledVersion(installDir)
