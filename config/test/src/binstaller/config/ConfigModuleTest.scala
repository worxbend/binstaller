package binstaller.config

import utest.*

import java.nio.file.Files
import java.nio.file.Path
import scala.collection.immutable.VectorMap
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

object ConfigModuleTest extends TestSuite:

  val tests: Tests = Tests:
    test("throwable diagnostics never render as the literal null"):
      // getMessage is nullable, and these are exceptions the program actually hits. Rendering one
      // straight into a diagnostic produces user-facing output like "staging: null".
      assert(Diagnostics.describe(java.io.IOException()) == "java.io.IOException")
      assert(Diagnostics.describe(RuntimeException("boom")) == "boom")
      // An explicit null message is required: RuntimeException(cause) alone derives getMessage
      // from the cause's toString, so it would never exercise the fallback.
      assert(
        Diagnostics.describe(RuntimeException(null, IllegalStateException("inner"))) == "inner"
      )
      // A cause without its own message must not fall back to the outer class name.
      assert(
        Diagnostics.describe(RuntimeException(null, IllegalStateException())) ==
          "java.lang.IllegalStateException"
      )

    test("an uppercase manifest checksum is normalized to lowercase"):
      // The digest is normalized once, at decode, so the comparison that decides whether a
      // downloaded binary is trusted is a plain `==` rather than a case-insensitive compare of a
      // normalized value against an unnormalized one.
      val upper = "0A745198DE24545D0055CD8414BC8D2BA10363EF5F5D38369EA1B399671CC083"
      val lower = upper.toLowerCase(java.util.Locale.ROOT)
      assert(Sha256Digest.fromString(upper).map(_.value) == Right(lower))
      assert(Sha256Digest.fromString(lower).exists(_.value eq lower))
      assert(Sha256Digest.fromString("not-a-digest") ==
        Left("sha256 digest must be 64 hexadecimal characters"))
      // Verify length and ASCII character-range boundaries around 0-9, A-F, and a-f.
      Vector(
        "a" * 63,
        "a" * 65,
        ("a" * 63) + "/",
        ("a" * 63) + ":",
        ("a" * 63) + "@",
        ("a" * 63) + "G",
        ("a" * 63) + "`",
        ("a" * 63) + "g"
      ).foreach: bad =>
        assert(Sha256Digest.fromString(bad) ==
          Left("sha256 digest must be 64 hexadecimal characters"))

    test("literal checksum construction exposes only a literal source"):
      val value    = digest("a" * 64)
      val checksum = ChecksumSpec(ChecksumAlgorithm.Sha256, value)

      assert(checksum.source == ChecksumSource.Literal(value))
      assert(checksum.value.contains(value))
      assert(checksum.discover.isEmpty)

    test("discovery checksum construction exposes only a discovery source"):
      val source = ChecksumDiscoverySpec(
        ChecksumDiscoveryKind.Sha256Sum,
        "https://example.invalid/SHA256SUMS",
        Some("alpha")
      )
      val checksum = ChecksumSpec.discovery(ChecksumAlgorithm.Sha256, source)

      assert(checksum.source == ChecksumSource.Discovery(source))
      assert(checksum.value.isEmpty)
      assert(checksum.discover.contains(source))

    test("config example loads into typed manifest"):
      val profile = exampleProfile

      assert(profile.apiVersion == ApiVersion.V1Alpha1)
      assert(profile.kind == ManifestKind.BinaryDistributionProfile)
      assert(profile.metadata.name == "developer-binaries")
      assert(profile.spec.plan.size == 15)
      assert(profile.spec.versions.contains("kubectl"))
      assert(profile.spec.policy.mode == PolicyMode.Developer)
      assert(profile.spec.policy.allowSudoSymlinks == PolicyOverride.Enabled)

    test("policy defaults to developer behavior with overridable strict gates"):
      val developer = ConfigModule.loadString(policyModeYaml(""))
      val strict    = ConfigModule.loadString(policyModeYaml(
        """mode: strict
          |    allowDynamicLatestUrls: true
          |    allowMissingChecksums: false""".stripMargin
      ))

      developer match
        case Right(profile) =>
          assert(profile.spec.policy.mode == PolicyMode.Developer)
          assert(profile.spec.policy.allowDynamicLatestUrls.isEmpty)
          assert(profile.spec.policy.allowMissingChecksums.isEmpty)
        case Left(error) => abort(s"expected developer policy config, got $error")
      strict match
        case Right(profile) =>
          assert(profile.spec.policy.mode == PolicyMode.Strict)
          assert(profile.spec.policy.allowDynamicLatestUrls.contains(PolicyOverride.Enabled))
          assert(profile.spec.policy.allowMissingChecksums.contains(PolicyOverride.Disabled))
        case Left(error) => abort(s"expected strict policy config, got $error")

    test("config example locks binary tool order and version sources"):
      val profile = exampleProfile

      assert(profile.spec.plan.map(_.name.value) == exampleToolNames)
      assert(profile.spec.versions.keySet == exampleToolNames.toSet)
      assert(pinnedVersions(profile) == expectedPinnedVersions)
      assert(dynamicLatestUrlNames(profile) == expectedDynamicLatestUrlNames)
      assert(profile.spec.versions("kubectl") ==
        VersionSource.Resolver(
          VersionResolverKind.HttpText,
          "https://dl.k8s.io/release/stable.txt"
        ))

    test("config example keeps install directories under appsDir and records checksums"):
      val profile = exampleProfile

      assert(profile.spec.plan.map(entry => entry.name.value -> entry.spec.installDir) ==
        exampleToolNames.map(name => name -> s"$${appsDir}/$name"))
      assert(checksumFor(profile, "helm") ==
        Some(ChecksumSpec(
          ChecksumAlgorithm.Sha256,
          digest("0a745198de24545d0055cd8414bc8d2ba10363ef5f5d38369ea1b399671cc083")
        )))
      assert(checksumFor(profile, "kustomize") ==
        Some(ChecksumSpec(
          ChecksumAlgorithm.Sha256,
          digest("029a7f0f4e1932c52a0476cf02a0fd855c0bb85694b82c338fc648dcb53a819d")
        )))
      assert(checksumFor(profile, "dotbot") ==
        Some(ChecksumSpec(
          ChecksumAlgorithm.Sha256,
          digest("45d49e064d8684926fed97ad051c6ecebbf796a3c709edaa7a4a166b2978633d")
        )))
      assert(checksumFor(profile, "nerd-font-installer") ==
        Some(ChecksumSpec(
          ChecksumAlgorithm.Sha256,
          digest("25c70bcf327930282823fa6abecc54f14f53fb44b01f988187a07218b711a1a7")
        )))

    test("config example installs Helm from archive, not installer script"):
      val helm    = toolNamed(exampleProfile, "helm")
      val archive = helm.spec.download.archive.getOrElse(abort("missing Helm archive spec"))

      assert(helm.spec.download.url == "https://get.helm.sh/helm-${version}-linux-amd64.tar.gz")
      assert(archive.archiveType == ArchiveType.TarGz)
      assert(archive.extract.files.map(mapping => mapping.from -> mapping.to) ==
        Vector("linux-amd64/helm" -> "bin/helm"))
      assert(helm.spec.executables.map(_.path) == Vector("bin/helm"))

    test("config example installs Kustomize from archive, not installer script"):
      val kustomize = toolNamed(exampleProfile, "kustomize")
      val archive   =
        kustomize.spec.download.archive.getOrElse(abort("missing Kustomize archive spec"))

      assert(
        kustomize.spec.download.url ==
          "https://github.com/kubernetes-sigs/kustomize/releases/download/kustomize/${version}/kustomize_${version}_linux_amd64.tar.gz"
      )
      assert(archive.archiveType == ArchiveType.TarGz)
      assert(archive.extract.files.map(mapping => mapping.from -> mapping.to) ==
        Vector("kustomize" -> "bin/kustomize"))
      assert(kustomize.spec.executables.map(_.path) == Vector("bin/kustomize"))

    test("config example includes Neovim sudo symlinks gated by policy"):
      val profile      = exampleProfile
      val neovim       = toolNamed(profile, "neovim")
      val sudoSymlinks = neovim.spec.symlinks.filter(_.privilege == SymlinkPrivilege.Sudo)

      assert(sudoSymlinks.map(_.path) == Vector(
        "/usr/local/bin/neovim",
        "/usr/local/bin/vim",
        "/usr/local/bin/nvim",
        "/usr/bin/nvim",
        "/usr/bin/neovim"
      ))
      assert(sudoSymlinks.map(_.target).distinct == Vector("${appsDir}/neovim/bin/nvim"))
      assert(exampleWithSudoPolicy(allowSudoSymlinks = true).isRight)
      val neovimIndex        = profile.spec.plan.indexWhere(_.name.value == "neovim")
      val expectedErrorPaths = neovim.spec.symlinks.zipWithIndex.collect:
        case (symlink, index) if symlink.privilege == SymlinkPrivilege.Sudo =>
          s"spec.plan[$neovimIndex].spec.symlinks[$index].sudo"
      val rejectedErrors = exampleWithSudoPolicy(allowSudoSymlinks = false) match
        case Left(ConfigLoadError.ValidationFailed(errors)) => errors
        case Left(error)    => abort(s"expected sudo policy validation errors, got $error")
        case Right(profile) => abort(s"expected sudo policy validation errors, got $profile")
      assert(rejectedErrors.map(_.path) == expectedErrorPaths)
      assert(rejectedErrors.forall(_.message.contains("neovim")))

    test("invalid manifest values aggregate validation errors with YAML paths"):
      val errors = validationErrors(invalidValuesYaml)

      assert(errors.exists(errorAt("apiVersion")))
      assert(errors.exists(errorAt("kind")))
      assert(errors.exists(errorAt("spec.plan[0].kind")))
      assert(errors.exists(errorAt("spec.plan[0].spec.download.archive.type")))
      assert(errors.exists(errorAt("spec.plan[0].spec.installer")))
      assert(errors.exists(errorAt("spec.plan[0].spec.executables[0].mode")))

    test("duplicate tool names report every duplicated name"):
      val errors   = validationErrors(duplicateNamesYaml)
      val messages = errors.map(_.message).mkString("\n")

      assert(messages.contains("duplicate tool name 'alpha'"))
      assert(messages.contains("duplicate tool name 'beta'"))

    test("validated profile construction rejects duplicate tool names"):
      val profile       = exampleProfile
      val duplicateSpec = profile.spec.copy(
        plan = profile.spec.plan :+ profile.spec.plan.head
      )
      val errors = profileValidationErrors(profile, duplicateSpec)

      assert(errors.exists(_.message.contains("duplicate tool name 'yazi'")))

    test("validated profile construction rejects unknown version references"):
      val profile            = exampleProfile
      val first              = profile.spec.plan.head
      val unknownVersionSpec = profile.spec.copy(
        plan = first.copy(spec = first.spec.copy(versionRef = "missing")) +:
          profile.spec.plan.tail
      )
      val errors = profileValidationErrors(profile, unknownVersionSpec)

      assert(errors.exists(errorAt("spec.plan[0].spec.versionRef")))

    test("validated profile construction rejects empty version references"):
      // The `validated` factory reaches the validator with no decode pass, so an empty ref must be
      // flagged here rather than assumed impossible after decoding.
      val profile      = exampleProfile
      val first        = profile.spec.plan.head
      val emptyRefSpec = profile.spec.copy(
        plan = first.copy(spec = first.spec.copy(versionRef = "")) +:
          profile.spec.plan.tail
      )
      val errors = profileValidationErrors(profile, emptyRefSpec)

      assert(errors.exists(errorAt("spec.plan[0].spec.versionRef")))

    test("an empty version ref reports once, from the decoder only"):
      val errors = validationErrors(
        policyModeYaml("").replace("        versionRef: alpha", "        versionRef: \"\"")
      )

      assert(errors == Vector(ValidationError(
        "spec.plan[0].spec.versionRef",
        "required string must not be empty"
      )))

    test("validated profile construction rejects forbidden sudo symlinks"):
      val profile           = exampleProfile
      val forbiddenSudoSpec = profile.spec.copy(
        policy = profile.spec.policy.copy(allowSudoSymlinks = PolicyOverride.Disabled)
      )
      val errors = profileValidationErrors(profile, forbiddenSudoSpec)

      assert(errors.exists(_.path.endsWith(".sudo")))

    test("tool names must be non-empty and path-safe"):
      val errors = validationErrors(unsafeToolNamesYaml)

      assert(errors.exists(errorAt("spec.plan[0].name")))
      assert(errors.exists(errorAt("spec.plan[1].name")))
      assert(errors.exists(errorAt("spec.plan[2].name")))
      assert(errors.exists(errorAt("spec.plan[3].name")))
      assert(errors.exists(_.message.contains("must not be empty")))
      assert(errors.exists(_.message.contains("traversal")))
      assert(errors.exists(_.message.contains("control")))
      assert(errors.exists(_.message.contains("path separators")))

    test("tool names that --only and --skip cannot address are rejected"):
      // A name starting with `-` reads as an option: `--only --only` and `--only=--only` both fail.
      Vector("my tool", "a,b", "non\u00a0breaking", "--only", "--skip", "-V").foreach: name =>
        val errors = validationErrors(
          policyModeYaml("").replace("    - name: alpha", s"    - name: \"$name\"")
        )

        assert(errors == Vector(ValidationError(
          "spec.plan[0].name",
          "tool name must not start with '-' or contain whitespace or commas, " +
            "so that --only and --skip can select it"
        )))

    test("a blank tool name produces only its prerequisite string error"):
      val errors = validationErrors(
        policyModeYaml("").replace("    - name: alpha", "    - name: \"\"")
      )

      assert(errors == Vector(ValidationError(
        "spec.plan[0].name",
        "required string must not be empty"
      )))

    test("distinct invalid tool names do not produce a sentinel duplicate"):
      val errors = validationErrors(unsafeToolNamesYaml)

      assert(!errors.exists(_.message.contains("duplicate tool name '<invalid>'")))

    test("the sentinel spelling remains a valid duplicate tool name"):
      val errors = validationErrors(
        duplicateNamesYaml.replace("    - name: alpha", "    - name: <invalid>")
      )

      assert(errors.exists(_.message.contains("duplicate tool name '<invalid>'")))

    test("unknown version refs report tool name and field path"):
      val errors = validationErrors(unknownVersionYaml)

      assert(
        errors.contains(
          ValidationError(
            "spec.plan[0].spec.versionRef",
            "tool 'alpha' references unknown version 'missing'"
          )
        )
      )

    test("sudo symlinks fail unless allowed by policy"):
      val rejected = validationErrors(sudoSymlinkYaml(allowSudoSymlinks = false))
      val accepted = ConfigModule.loadString(sudoSymlinkYaml(allowSudoSymlinks = true))

      assert(rejected.exists(errorAt("spec.plan[0].spec.symlinks[0].sudo")))
      assert(accepted.isRight)

    test("strict sudo symlink validation includes a typed policy suggestion"):
      val errors = validationErrors(strictSudoSymlinkYaml)

      assert(errors.exists(error =>
        error.path == "spec.plan[0].spec.symlinks[0].sudo" &&
          error.message.contains("strict-policy[sudo-symlink]") &&
          error.message.contains("suggestion[allow-sudo-symlinks]")
      ))

    test("a when selector no host can match is rejected"):
      val architecture = validationErrors(whenYaml("architecture: x86-64"))
      val family       = validationErrors(whenYaml("os:\n          family: linx"))

      assert(architecture == Vector(ValidationError(
        "spec.plan[0].when.architecture",
        "unsupported value 'x86-64', expected one of " +
          "amd64, x86_64, x64, arm64, aarch64, 386, x86, i386, i486, i586, i686"
      )))
      assert(family == Vector(ValidationError(
        "spec.plan[0].when.os.family",
        s"unsupported value 'linx', expected $osFamilySpellings"
      )))

    test("a when family naming more than one family, or a fragment of one, is rejected"):
      // Fragment matching resolved each of these to the first family in its table, so on any
      // other host the entry left every plan without a message.
      val values = Vector(
        "linux, darwin",
        "darwin or linux",
        "linux|darwin",
        "not-linux",
        "!windows",
        "Mac OS X"
      )
      values.foreach: value =>
        val errors = validationErrors(whenYaml(s"os:\n          family: \"$value\""))

        assert(errors == Vector(ValidationError(
          "spec.plan[0].when.os.family",
          s"unsupported value '$value', expected $osFamilySpellings"
        )))

    test("every when selector spelling the plan resolver understands still loads"):
      val families = Vector(
        "linux",
        "Linux",
        "\" linux \"",
        "darwin",
        "macos",
        "MacOS",
        "mac",
        "osx",
        "windows"
      )
      val architectures = Vector("amd64", "x86_64", "X64", "arm64", "aarch64", "\"386\"", "i686")
      val selectors     = families.map(family => s"os:\n          family: $family") ++
        architectures.map(architecture => s"architecture: $architecture")

      selectors.foreach: selector =>
        ConfigModule.loadString(whenYaml(selector)) match
          case Right(_)    => ()
          case Left(error) => abort(s"expected '$selector' to load, got $error")

    test("host vocabulary maps a spelling to its canonical name and knows no other"):
      assert(HostVocabulary.osFamily(" LINUX ").contains("linux"))
      assert(HostVocabulary.osFamily("osx").contains("darwin"))
      assert(HostVocabulary.osFamily("Mac OS X").isEmpty)
      assert(HostVocabulary.osFamily("FreeBSD").isEmpty)
      assert(HostVocabulary.hostOsFamily("Mac OS X").contains("darwin"))
      assert(HostVocabulary.hostOsFamily("Windows 11").contains("windows"))
      assert(HostVocabulary.hostOsFamily("FreeBSD").isEmpty)
      // The plan resolver normalizes a manifest family with the host rule, so each manifest
      // spelling must mean the same family under both.
      Vector("linux", "darwin", "macos", "mac", "osx", "windows").foreach: spelling =>
        assert(HostVocabulary.hostOsFamily(spelling) == HostVocabulary.osFamily(spelling))
      assert(HostVocabulary.architecture("x86_64").contains("amd64"))
      assert(HostVocabulary.architecture("AArch64").contains("arm64"))
      assert(HostVocabulary.architecture("i686").contains("386"))
      assert(HostVocabulary.architecture("riscv64").isEmpty)

    test("validated profile construction rejects a when selector no host can match"):
      val profile  = exampleProfile
      val first    = profile.spec.plan.head
      val typoSpec = profile.spec.copy(
        plan = first.copy(when = Some(WhenClause(None, Some("amd46")))) +: profile.spec.plan.tail
      )
      val errors = profileValidationErrors(profile, typoSpec)

      assert(errors.exists(errorAt("spec.plan[0].when.architecture")))

    test("installer blocks are rejected"):
      val errors = validationErrors(unsupportedInstallerYaml)

      assert(errors.contains(
        ValidationError(
          "spec.plan[0].spec.installer",
          "installer scripts are not supported; use direct binary or archive download"
        )
      ))

    test("sha256 checksums must be 64 hex characters"):
      val errors = validationErrors(invalidChecksumYaml)

      assert(errors.contains(
        ValidationError(
          "spec.plan[0].spec.download.checksum.value",
          "sha256 checksum must be 64 hexadecimal characters"
        )
      ))

    test("checksum discovery source is typed and mutually exclusive with literal value"):
      val profile = ConfigModule.loadString(checksumDiscoveryYaml) match
        case Right(value) => value
        case Left(error)  => abort(s"expected checksum discovery config, got $error")
      val checksum = checksumFor(profile, "alpha").getOrElse(abort("missing checksum"))

      assert(checksum.algorithm == ChecksumAlgorithm.Sha256)
      assert(checksum.value.isEmpty)
      assert(checksum.discover.contains(ChecksumDiscoverySpec(
        ChecksumDiscoveryKind.Sha256Sum,
        "https://example.invalid/releases/${version}/SHA256SUMS",
        Some("alpha-${version}.tar.gz")
      )))

    test("checksum discovery rejects ambiguous checksum declarations"):
      val errors = validationErrors(ambiguousChecksumYaml)

      assert(errors.contains(ValidationError(
        "spec.plan[0].spec.download.checksum",
        "checksum must declare either value or discover, not both"
      )))

    test("a non-string checksum value reports only the type error"):
      val errors = validationErrors(invalidChecksumYaml.replace("value: not-a-sha", "value: 123"))

      assert(errors == Vector(ValidationError(
        "spec.plan[0].spec.download.checksum.value",
        "value must be a string"
      )))

    test("a non-string checksum value beside discover is still an ambiguous declaration"):
      val errors = validationErrors(ambiguousChecksumYaml.replace("a" * 64, "123"))

      assert(errors == Vector(
        ValidationError("spec.plan[0].spec.download.checksum.value", "value must be a string"),
        ValidationError(
          "spec.plan[0].spec.download.checksum",
          "checksum must declare either value or discover, not both"
        )
      ))

    test("an empty document reports one error, not one per field it lacks"):
      assert(validationErrors("") == Vector(ValidationError("$", "value must be a map")))

    test("a missing block reports one error, not one per field under it"):
      val errors =
        validationErrors(policyModeYaml("").replace("metadata:\n  name: policy-mode\n", ""))

      assert(errors == Vector(ValidationError("metadata", "required map is missing")))

    test("plan entries that are not maps report one error each"):
      val yaml   = policyModeYaml("")
      val errors = validationErrors(
        yaml.substring(0, yaml.indexOf("  plan:")) + "  plan:\n    - first\n    - second\n"
      )

      assert(errors == Vector(
        ValidationError("spec.plan[0]", "value must be a map"),
        ValidationError("spec.plan[1]", "value must be a map")
      ))

    test("a list item that is not a map reports one error"):
      val errors = validationErrors(
        policyModeYaml("").replace("          - path: bin/alpha", "          - bin/alpha")
      )

      assert(errors == Vector(ValidationError(
        "spec.plan[0].spec.executables[0]",
        "value must be a map"
      )))

    test("a wrong-typed discover block reports one error"):
      val errors = validationErrors(
        invalidChecksumYaml.replace("value: not-a-sha", "discover: sha256sum")
      )

      assert(errors == Vector(ValidationError(
        "spec.plan[0].spec.download.checksum.discover",
        "value must be a map"
      )))

    test("a wrong-typed versions block does not also report unknown version refs"):
      val errors = validationErrors(
        policyModeYaml("").replace("  versions:\n    alpha: \"1.0.0\"", "  versions: []")
      )

      assert(errors == Vector(ValidationError("spec.versions", "value must be a map")))

    test("a wrong-typed allowSudoSymlinks does not also forbid the sudo symlinks"):
      val errors = validationErrors(
        sudoSymlinkYaml(allowSudoSymlinks = true)
          .replace("allowSudoSymlinks: true", "allowSudoSymlinks: \"true\"")
      )

      assert(errors == Vector(ValidationError(
        "spec.policy.allowSudoSymlinks",
        "value must be a boolean"
      )))

    test("a wrong-typed policy block does not also forbid the sudo symlinks"):
      val errors = validationErrors(
        sudoSymlinkYaml(allowSudoSymlinks = true).replace(
          "  policy:\n    appsDir: \"${HOME}/.apps\"\n    allowSudoSymlinks: true",
          "  policy: []"
        )
      )

      assert(errors == Vector(ValidationError("spec.policy", "value must be a map")))

    test("unknown fields are rejected at every manifest level"):
      val yaml = policyModeYaml("")
        .replace("metadata:\n", "metadata:\n  unexpectedMetadata: value\n")
        .replace("    appsDir:", "    cleanInstall: true\n    appsDir:")
        .replace(
          "          filename: alpha",
          "          filename: alpha\n          unexpectedDownload: value"
        )
      val errors = validationErrors(yaml)

      assert(errors.contains(ValidationError(
        "metadata.unexpectedMetadata",
        "unknown field 'unexpectedMetadata'"
      )))
      assert(errors.contains(ValidationError(
        "spec.policy.cleanInstall",
        "unknown field 'cleanInstall'"
      )))
      assert(errors.contains(ValidationError(
        "spec.plan[0].spec.download.unexpectedDownload",
        "unknown field 'unexpectedDownload'"
      )))

    test("an unknown key spelled like a manifest path does not hide the validator's errors"):
      val broken = whenYaml("architecture: sparc")
        .replace("  name: policy-mode", "  name: a/b")
        .replace("versionRef: alpha", "versionRef: missing")
      val rootKey = validationErrors("\"$\": typo\n" + broken)
      val specKey =
        validationErrors(broken.replace("  vars: {}", "  vars: {}\n  \"plan[0]\": typo"))

      assert(rootKey.contains(ValidationError("$", "unknown field '$'")))
      assert(specKey.contains(ValidationError("spec.plan[0]", "unknown field 'plan[0]'")))
      Vector(rootKey, specKey).foreach: errors =>
        assert(errors.exists(errorAt("metadata.name")))
        assert(errors.exists(errorAt("spec.plan[0].when.architecture")))
        assert(errors.exists(errorAt("spec.plan[0].spec.versionRef")))

    test("unknown keys matching validator-checked paths do not suppress sudo or version errors"):
      val brokenSudo = sudoSymlinkYaml(allowSudoSymlinks = false)
        .replace("versionRef: alpha", "versionRef: missing")
      val collidingRootKeys = "\"spec.versions\": typo\n\"spec.policy.allowSudoSymlinks\": typo\n" +
        brokenSudo
      val errors = validationErrors(collidingRootKeys)

      assert(errors.contains(ValidationError("spec.versions", "unknown field 'spec.versions'")))
      assert(errors.contains(ValidationError(
        "spec.policy.allowSudoSymlinks",
        "unknown field 'spec.policy.allowSudoSymlinks'"
      )))
      assert(errors.exists(errorAt("spec.plan[0].spec.versionRef")))
      assert(errors.exists(errorAt("spec.plan[0].spec.symlinks[0].sudo")))

    test("DecodeResult preserves issue order and distinguishes placeholder from non-placeholder"):
      val placeholderA = ValidationError("spec.versions", "value must be a map")
      val unknownKey   = ValidationError("spec.extra", "unknown field 'extra'")
      val placeholderB = ValidationError("spec.plan[0].name", "required string is missing")
      val result       = DecodeResult.accumulate: acc =>
        val _ = acc(DecodeResult.invalid("a", placeholderA.path, placeholderA.message))
        acc.reportIssues(Vector(DecodeIssue.NonPlaceholder(unknownKey)))
        acc.report(Vector(placeholderB))
        "ok"

      assert(result.value == "ok")
      assert(result.errors == Vector(placeholderA, unknownKey, placeholderB))
      assert(result.failedPlaceholderPaths == Set("spec.versions", "spec.plan[0].name"))

    test("YAML mappings reject non-string keys instead of silently dropping them"):
      ConfigModule.loadString("1: value") match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("mapping keys must be strings"))
        case result => abort(s"expected a parse failure, got $result")

    test("YAML input is bounded before constructing an unbounded object graph"):
      val oversized = "x" * (2 * 1024 * 1024 + 1)
      ConfigModule.loadString(oversized) match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("exceeds the limit"))
        case result => abort(s"expected a parse failure, got $result")

    test("text past the code-point limit is rejected before the YAML parser scans it"):
      // snakeyaml checks its own limit only when it fetches a token, so it scanned this one
      // comment in full, which is quadratic, and then accepted it.
      val comment = "#" * (8 * 1024 * 1024)

      assert(parseFailure(comment) == "YAML document exceeds the limit of 2097152 code points")

    test("a line past the line limit is rejected with its line number"):
      // One long number scalar took the parser tens of seconds while inside every other limit.
      val hexDigits     = "a: 0x" + ("f" * 2000000)
      val decimalDigits = "a: " + ("1" * 2000000)

      Vector(hexDigits, decimalDigits).foreach: yaml =>
        assert(parseFailure(yaml) == "YAML line 1 exceeds the limit of 65536 characters")
      assert(
        parseFailure("a: 1\nb: " + ("x" * 65536)) ==
          "YAML line 2 exceeds the limit of 65536 characters"
      )

    test("overlong lines report accurate 1-based line numbers across LF, CR, and CRLF endings"):
      val overlong = "x" * 65537
      assert(
        parseFailure(s"a: 1\nb: 2\n$overlong") ==
          "YAML line 3 exceeds the limit of 65536 characters"
      )
      assert(
        parseFailure(s"a: 1\rb: 2\r$overlong") ==
          "YAML line 3 exceeds the limit of 65536 characters"
      )
      assert(
        parseFailure(s"a: 1\r\nb: 2\r\n$overlong") ==
          "YAML line 3 exceeds the limit of 65536 characters"
      )
      assert(
        parseFailure(s"\r\n\r\n$overlong") ==
          "YAML line 3 exceeds the limit of 65536 characters"
      )
      assert(
        parseFailure(s"\r\r$overlong") ==
          "YAML line 3 exceeds the limit of 65536 characters"
      )
      assert(
        parseFailure(s"\n\r$overlong") ==
          "YAML line 3 exceeds the limit of 65536 characters"
      )
      assert(
        parseFailure(s"a: 1\r\nb: 2\rc: 3\n$overlong") ==
          "YAML line 4 exceeds the limit of 65536 characters"
      )
      // A line right at the 65,536-code-point limit followed by CRLF is accepted.
      val exactLimit = "# " + ("x" * 65534) + "\r\n" + policyModeYaml("")
      assert(ConfigModule.loadString(exactLimit).isRight)

    test("line and document limits count supplementary surrogate pairs as single code points"):
      val emoji = "\uD83D\uDE00"
      // 2 ASCII chars + 65,534 emoji = 65,536 code points (131,070 UTF-16 code units).
      val atLineLimit = "# " + (emoji * 65534) + "\n" + policyModeYaml("")
      assert(ConfigModule.loadString(atLineLimit).isRight)

      // One more emoji pushes line 1 to 65,537 code points.
      val overLineLimit = "# " + (emoji * 65535)
      assert(parseFailure(overLineLimit) == "YAML line 1 exceeds the limit of 65536 characters")

      val overSecondLine = "# " + (emoji * 4) + "\r\n" + (emoji * 65537)
      assert(parseFailure(overSecondLine) == "YAML line 2 exceeds the limit of 65536 characters")

    test("document code-point limit takes precedence over an earlier overlong line"):
      val overlongLine = "x" * 65537
      val filler       = "y" * (2097151 - overlongLine.length)
      // With LF: total = 2,097,152 (at limit) -> line 1 error is reported.
      assert(
        parseFailure(overlongLine + filler + "\n") ==
          "YAML line 1 exceeds the limit of 65536 characters"
      )
      // With CRLF: total = 2,097,153 (over limit) -> document limit takes precedence.
      assert(
        parseFailure(overlongLine + filler + "\r\n") ==
          "YAML document exceeds the limit of 2097152 code points"
      )

    test("invalid filesystem path strings return a parse failure"):
      ConfigModule.load("config\u0000.yaml") match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.startsWith("invalid config path:"))
        case result => abort(s"expected an invalid-path parse failure, got $result")

    test("a missing config file is reported with a reason, not with its path repeated"):
      val missing = java.nio.file.Path.of("no-such-directory", "config.yaml").toAbsolutePath

      ConfigLoader.load(missing) match
        case Left(ConfigLoadError.ReadFailed(path, message)) =>
          assert(path == missing)
          assert(message == "no such file")
        case result => abort(s"expected a read failure, got $result")

    test("an oversized config file is a read failure, not an OutOfMemoryError"):
      // One byte over the limit takes the same branch as a disk image: past 2 GiB the JDK cannot
      // read a file into one array at any heap size, and the loader reads at most limit + 1 bytes.
      val directory = Files.createTempDirectory("binstaller-oversized")
      val oversized = directory.resolve("oversized.yaml")
      try
        val _ = Files.write(oversized, Array.fill(8 * 1024 * 1024 + 1)('#'.toByte))

        ConfigModule.load(oversized) match
          case Left(ConfigLoadError.ReadFailed(path, message)) =>
            assert(path == oversized)
            assert(message == "config file is larger than 8388608 bytes")
          case result => abort(s"expected a read failure, got $result")
      finally
        val _ = Files.deleteIfExists(oversized)
        Files.delete(directory)

    test("a config file that is not UTF-8 text is a read failure"):
      val binary = Files.createTempFile("binstaller-binary", ".yaml")
      try
        Files.write(binary, Array(0xff.toByte, 0xfe.toByte, 0x00.toByte))

        ConfigModule.load(binary) match
          case Left(ConfigLoadError.ReadFailed(_, message)) =>
            assert(message == "file is not valid UTF-8 text")
          case result => abort(s"expected a read failure, got $result")
      finally Files.delete(binary)

    test("deeply nested YAML fails as a parse error instead of overflowing the stack"):
      // One bracket per line keeps every line inside the line limit, so the parser sees it.
      val depth  = 50000
      val nested = ("[\n" * depth) + ("]\n" * depth)
      ConfigModule.loadString(nested) match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("too deeply nested"))
        case result => abort(s"expected a parse failure, got $result")

    test("nesting past the supported depth fails at the depth guard"):
      val depth = 150
      ConfigModule.loadString(("[" * depth) + ("]" * depth)) match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("maximum supported depth"))
        case result => abort(s"expected a parse failure, got $result")

    test("a recursive alias fails at the depth guard instead of looping"):
      ConfigModule.loadString("a: &a [*a]") match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("maximum supported depth"))
        case result => abort(s"expected a parse failure, got $result")

    test("a duplicate key is a parse failure, not a silent last-one-wins"):
      ConfigModule.loadString("a: 1\na: 2") match
        case Left(ConfigLoadError.ParseFailed(message)) => assert(message.contains("duplicate key"))
        case result => abort(s"expected a parse failure, got $result")

    test("a multi-document stream is a parse failure, not a silently ignored tail"):
      ConfigModule.loadString("a: 1\n---\nb: 2") match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("single document"))
        case result => abort(s"expected a parse failure, got $result")

    test("a block shared through an anchor and an alias loads as both fields"):
      val yaml = policyModeYaml("").replace(
        "  name: policy-mode",
        "  name: policy-mode\n  labels: &shared\n    role: development\n  annotations: *shared"
      )
      val metadata = ConfigModule.loadString(yaml) match
        case Right(profile) => profile.metadata
        case Left(error)    => abort(s"expected a valid profile, got $error")

      assert(metadata.labels == Map("role" -> "development"))
      assert(metadata.annotations == metadata.labels)

    test("a self-merging document fails at the depth guard instead of looping"):
      // With merge keys on, snakeyaml looped forever inside its own merge before any guard here.
      Vector("a: &a {<<: *a}", "a: &a {k: 1, <<: *a}", "a: &a\n  <<: *a").foreach: yaml =>
        withinSeconds(30, () => ConfigModule.loadString(yaml)) match
          case Left(ConfigLoadError.ParseFailed(message)) =>
            assert(message.contains("maximum supported depth"))
          case result => abort(s"expected a parse failure for '$yaml', got $result")

    test("an explicit merge tag is rejected before the YAML parser merges anything"):
      // The composer merges on the tag itself, whatever the scalar resolver says about `<<`.
      val tagged = Vector(
        "a: &a {!!merge <<: *a}",
        "a: &a {!<tag:yaml.org,2002:merge> x: *a}",
        "%TAG !t! tag:yaml.org,2002:\n---\na: &a {!t!merge x: *a}"
      )
      tagged.foreach: yaml =>
        withinSeconds(30, () => ConfigModule.loadString(yaml)) match
          case Left(ConfigLoadError.ParseFailed(message)) =>
            assert(message == "YAML merge keys are not supported")
          case result => abort(s"expected a parse failure for '$yaml', got $result")

    test("a benign exclamation mark still parses while explicit merge tags in profiles fail"):
      val withBang = "# note!\n" + policyModeYaml("").replace(
        "      kind: binary-tool",
        "      kind: binary-tool\n      description: \"fast! tool\""
      )
      ConfigModule.loadString(withBang) match
        case Right(profile) => assert(profile.spec.plan.head.description.contains("fast! tool"))
        case Left(error)    => abort(s"expected valid profile with '!', got $error")

      val profileWithMergeTag = policyModeYaml("").replace(
        "  name: policy-mode",
        "  name: policy-mode\n  annotations: &shared\n    role: dev\n  labels: {!!merge <<: *shared}"
      )
      val profileWithTagDirective = "%TAG !m! tag:yaml.org,2002:\n---\n" +
        policyModeYaml("").replace(
          "  name: policy-mode",
          "  name: policy-mode\n  annotations: &shared\n    role: dev\n  labels: {!m!merge <<: *shared}"
        )
      Vector(profileWithMergeTag, profileWithTagDirective).foreach: yaml =>
        assert(parseFailure(yaml) == "YAML merge keys are not supported")

    test("a wide map merged many times is not expanded by the YAML parser"):
      // A merge copies its source inside snakeyaml, before the node budget counts anything: 49
      // merges of one wide map, inside the alias cap, cost gigabytes of heap.
      val wide    = (0 until 2000).map(index => s"k$index: v").mkString("{", ", ", "}")
      val sources = Vector.fill(49)("*wide").mkString("[", ", ", "]")
      val yaml    = policyModeYaml("").replace(
        "  name: policy-mode",
        s"  name: policy-mode\n  annotations: &wide $wide\n  labels: {<<: $sources}"
      )

      assert(validationErrors(yaml) == Vector(ValidationError(
        "metadata.labels.<<",
        "value must be a string"
      )))

    test("a merge-key spelling in spec.vars is an ordinary variable name"):
      val yaml = policyModeYaml("").replace("  vars: {}", "  vars:\n    <<: value")
      val vars = ConfigModule.loadString(yaml) match
        case Right(profile) => profile.spec.vars
        case Left(error)    => abort(s"expected a valid profile, got $error")

      assert(vars == Map("<<" -> "value"))

    test("alias fan-out that expands past the node budget fails as a parse error"):
      // 33 alias references, inside snakeyaml's cap of 50, expand to several million nodes.
      val base   = "l0: &l0 [x, x, x, x, x, x, x, x, x, x]"
      val levels = (1 to 11).map: level =>
        val previous = s"*l${level - 1}"
        s"l$level: &l$level [$previous, $previous, $previous]"
      ConfigModule.loadString((base +: levels).mkString("\n")) match
        case Left(ConfigLoadError.ParseFailed(message)) => assert(message.contains("aliases"))
        case Left(other) => abort(s"expected a parse failure, got ${other.getClass.getSimpleName}")
        case Right(_)    => abort("expected a parse failure, got a profile")

    test("every YAML 1.2 Core spelling of null is null, not a literal string"):
      Vector("~", "null", "Null", "NULL", "").foreach: spelling =>
        val errors = validationErrors(policyModeYaml(s"stateFile: $spelling"))

        assert(errors == Vector(ValidationError(
          "spec.policy.stateFile",
          "value must be a string"
        )))

    test("capitalized booleans are booleans"):
      val policy = ConfigModule.loadString(policyModeYaml("continueOnError: True")) match
        case Right(profile) => profile.spec.policy
        case Left(error)    => abort(s"expected a valid profile, got $error")

      assert(policy.continueOnError == PolicyOverride.Enabled)

    test("YAML 1.1 booleans such as yes stay strings"):
      val errors = validationErrors(policyModeYaml("continueOnError: yes"))

      assert(errors == Vector(ValidationError(
        "spec.policy.continueOnError",
        "value must be a boolean"
      )))

    test("an unquoted executable mode is a number and must be quoted"):
      val errors = validationErrors(policyModeYaml("").replace(
        "          - path: bin/alpha",
        "          - path: bin/alpha\n            mode: 0755"
      ))

      assert(errors == Vector(ValidationError(
        "spec.plan[0].spec.executables[0].mode",
        "mode must be a quoted string, e.g. \"0755\""
      )))

    test("required strings reject empty values"):
      val errors = validationErrors(emptyUrlYaml)

      assert(errors.exists(errorAt("spec.plan[0].spec.download.url")))
      assert(errors.exists(_.message.contains("must not be empty")))

    test("numeric version scalars are rejected with a quote-the-version message"):
      val errors = validationErrors(numericVersionYaml)

      assert(errors.exists(errorAt("spec.versions.alpha")))
      assert(errors.exists(_.message.contains("quoted string")))

    test("metadata name is hardened like plan tool names"):
      val errors = validationErrors(unsafeMetadataNameYaml)

      assert(errors.exists(errorAt("metadata.name")))
      assert(errors.exists(_.message.contains("path separators")))

    test("an unsafe metadata name is reported as a profile name, not a tool name"):
      val errors = validationErrors(unsafeMetadataNameYaml)

      assert(errors == Vector(ValidationError(
        "metadata.name",
        "profile name must not contain path separators"
      )))

    test("a profile name may contain the spaces and commas a tool name may not"):
      val yaml = policyModeYaml("").replace("  name: policy-mode", "  name: \"dev tools, laptop\"")

      assert(ConfigModule.loadString(yaml).map(_.metadata.name) == Right("dev tools, laptop"))

    test("error accumulation surfaces every failing sibling field, not just the first"):
      val errors = validationErrors(twoEmptySiblingFieldsYaml)

      // url and filename are decoded as siblings in the same accumulate body; both must surface.
      assert(errors.exists(errorAt("spec.plan[0].spec.download.url")))
      assert(errors.exists(errorAt("spec.plan[0].spec.download.filename")))
      assert(errors.count(_.message.contains("must not be empty")) >= 2)

    test(
      "YAML conversion preserves the first error and short-circuits before later non-string keys"
    ):
      val nested = ("[" * 105) + ("]" * 105)
      val yaml   = s"deep: $nested\n123: trailing-non-string-key"
      ConfigModule.loadString(yaml) match
        case Left(ConfigLoadError.ParseFailed(message)) =>
          assert(message.contains("maximum supported depth"))
          assert(!message.contains("mapping keys must be strings"))
        case result => abort(s"expected depth parse failure, got $result")

    test("Sha256Digest and HostVocabulary normalization are locale-independent under tr-TR"):
      val previous        = java.util.Locale.getDefault
      val previousDisplay = java.util.Locale.getDefault(java.util.Locale.Category.DISPLAY)
      val previousFormat  = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT)
      try
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
        val upper = "ABCDEF0123456789" * 4
        assert(Sha256Digest.fromString(upper).map(_.value) == Right("abcdef0123456789" * 4))
        assert(HostVocabulary.osFamily("LINUX").contains("linux"))
        assert(HostVocabulary.osFamily("DARWIN").contains("darwin"))
        assert(HostVocabulary.osFamily("WINDOWS").contains("windows"))
        assert(HostVocabulary.hostOsFamily("WINDOWS 11").contains("windows"))
        assert(HostVocabulary.architecture("I686").contains("386"))

        val selectorYaml = whenYaml("os:\n          family: LINUX\n        architecture: I686")
        ConfigModule.loadString(selectorYaml) match
          case Right(profile) =>
            val when = profile.spec.plan.head.when
            assert(when.flatMap(_.os).flatMap(_.family).contains("LINUX"))
            assert(when.flatMap(_.architecture).contains("I686"))
          case Left(error) => abort(s"expected tr-TR manifest to load, got $error")
      finally
        java.util.Locale.setDefault(previous)
        java.util.Locale.setDefault(java.util.Locale.Category.DISPLAY, previousDisplay)
        java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, previousFormat)

    test("YAML maps with 5+ entries preserve document order for values and validation errors"):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: ordered-maps
                   |  labels:
                   |    z-key: 1
                   |    a-key: 2
                   |    m-key: 3
                   |    b-key: 4
                   |    q-key: 5
                   |    c-key: 6
                   |spec:
                   |  policy:
                   |    appsDir: "${HOME}/.apps"
                   |  vars:
                   |    v-z: "1"
                   |    v-a: "2"
                   |    v-m: "3"
                   |    v-b: "4"
                   |    v-q: "5"
                   |    v-c: "6"
                   |  versions:
                   |    z-ver: 1
                   |    a-ver: 2
                   |    m-ver: 3
                   |    b-ver: 4
                   |    q-ver: 5
                   |    c-ver: 6
                   |  plan:
                   |    - name: alpha
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: z-ver
                   |        installDir: "${appsDir}/alpha"
                   |        download:
                   |          url: https://example.invalid/alpha
                   |          filename: alpha
                   |        executables:
                   |          - path: bin/alpha
                   |""".stripMargin
      val errors      = validationErrors(yaml)
      val labelPaths  = errors.map(_.path).filter(_.startsWith("metadata.labels."))
      val versionPath = errors.map(_.path).filter(_.startsWith("spec.versions."))
      assert(labelPaths == Vector(
        "metadata.labels.z-key",
        "metadata.labels.a-key",
        "metadata.labels.m-key",
        "metadata.labels.b-key",
        "metadata.labels.q-key",
        "metadata.labels.c-key"
      ))
      assert(versionPath == Vector(
        "spec.versions.z-ver",
        "spec.versions.a-ver",
        "spec.versions.m-ver",
        "spec.versions.b-ver",
        "spec.versions.q-ver",
        "spec.versions.c-ver"
      ))

    test(
      "ProfileValidator does not leak <invalid> sentinel when plan entry name fails decoding alongside bad versionRef or sudo symlink"
    ):
      val yaml = """apiVersion: binstaller.io/v1alpha1
                   |kind: BinaryDistributionProfile
                   |metadata:
                   |  name: sentinel-guard
                   |spec:
                   |  policy:
                   |    appsDir: "${HOME}/.apps"
                   |    allowSudoSymlinks: false
                   |  vars: {}
                   |  versions:
                   |    known: "1.0.0"
                   |  plan:
                   |    - name: "../bad"
                   |      kind: binary-tool
                   |      spec:
                   |        versionRef: missing
                   |        installDir: "${appsDir}/alpha"
                   |        download:
                   |          url: https://example.invalid/alpha
                   |          filename: alpha
                   |        executables:
                   |          - path: bin/alpha
                   |        symlinks:
                   |          - path: /usr/local/bin/alpha
                   |            target: bin/alpha
                   |            sudo: true
                   |""".stripMargin
      val errors = validationErrors(yaml)
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.versionRef" && e.message.contains("plan entry 0")
      ))
      assert(errors.exists(e =>
        e.path == "spec.plan[0].spec.symlinks[0].sudo" && e.message.contains("plan entry 0")
      ))
      assert(!errors.exists(_.message.contains("<invalid>")))

    test("config smart constructors, ConfigModule.loadString, and ConfigLoadError.renderLines"):
      assert(Sha256Digest.fromString(null).isLeft)
      assert(ToolName.fromString(null).isLeft)
      assert(ExecutableMode.fromString(null).isLeft)
      assert(ExecutableMode.fromString("0755").map(_.value) == Right("0755"))
      assert(ExecutableMode.fromString("0789").isLeft)
      assert(ExecutableMode.fromString("755").isLeft)
      assert(ExecutableMode.fromString("1755").isLeft)
      assert(ConfigModule.loadString(null) ==
        Left(ConfigLoadError.ParseFailed("YAML document must not be null")))
      assert(
        ConfigLoadError.renderLines(ConfigLoadError.ParseFailed("bad yaml")) ==
          Vector("config parse failed: bad yaml")
      )
      assert(
        ConfigLoadError.renderLines(ConfigLoadError.ReadFailed(Path.of("a.yaml"), "missing")) ==
          Vector("config read failed for a.yaml: missing")
      )
      assert(
        ConfigLoadError.renderLines(
          ConfigLoadError.ValidationFailed(Vector(ValidationError("spec.plan", "boom")))
        ) == Vector("spec.plan: boom")
      )

    test("HostVocabulary and ConfigModule.load handle null inputs totally without NPE"):
      assert(HostVocabulary.osFamily(null).isEmpty)
      assert(HostVocabulary.hostOsFamily(null).isEmpty)
      assert(HostVocabulary.architecture(null).isEmpty)

      assert(
        ConfigModule.load(null: String) ==
          Left(ConfigLoadError.ParseFailed("config path must not be null"))
      )
      assert(
        ConfigModule.load(null: Path) ==
          Left(ConfigLoadError.ParseFailed("config path must not be null"))
      )

      val baseProfile  = exampleProfile
      val withNullWhen = baseProfile.spec.plan.head.copy(
        when = Some(WhenClause(os = Some(OsClause(family = Some(null))), architecture = Some(null)))
      )
      val validated = BinaryDistributionProfile.validated(
        baseProfile.apiVersion,
        baseProfile.kind,
        baseProfile.metadata,
        baseProfile.spec.copy(plan = Vector(withNullWhen))
      )
      assert(validated.isLeft)
      val errors = validated.left.getOrElse(Vector.empty)
      assert(errors.exists(_.path == "spec.plan[0].when.os.family"))
      assert(errors.exists(_.path == "spec.plan[0].when.architecture"))

    test(
      "BinaryDistributionProfile.validated rejects null fields, collections, and blank required strings"
    ):
      val base = exampleProfile
      // Top-level null apiVersion/kind/metadata/spec never throw NPE or return Right.
      val nullTop = BinaryDistributionProfile.validated(null, null, null, null)
      assert(nullTop.left.exists(errs =>
        Vector("apiVersion", "kind", "metadata", "spec").forall(p => errs.exists(_.path == p))
      ))

      val nullApiAndKind = BinaryDistributionProfile.validated(null, null, base.metadata, base.spec)
      assert(nullApiAndKind.left.exists(errs =>
        errs.exists(_.path == "apiVersion") && errs.exists(_.path == "kind")
      ))

      // Null nested collections and blocks.
      val badMeta = base.metadata.copy(labels = null, annotations = null)
      val badSpec = base.spec.copy(
        policy = null,
        vars = null,
        versions = null,
        plan = null
      )
      val nullNested = BinaryDistributionProfile.validated(
        base.apiVersion,
        base.kind,
        badMeta,
        badSpec
      )
      assert(nullNested.left.exists(errs =>
        Vector(
          "metadata.labels",
          "metadata.annotations",
          "spec.policy",
          "spec.vars",
          "spec.versions",
          "spec.plan"
        ).forall(p => errs.exists(_.path == p))
      ))

      // Blank required strings and null elements inside plan entries.
      val firstEntry = base.spec.plan.head
      val blankEntry = firstEntry.copy(
        spec = firstEntry.spec.copy(
          versionRef = "  ",
          installDir = "",
          createDirectories = Vector(null),
          download = firstEntry.spec.download.copy(url = " ", filename = ""),
          executables = Vector(ExecutableSpec("  ", None)),
          symlinks = Vector(SymlinkSpec("", " ", null))
        )
      )
      val blankResult = BinaryDistributionProfile.validated(
        base.apiVersion,
        base.kind,
        base.metadata,
        base.spec.copy(
          policy = base.spec.policy.copy(appsDir = "   "),
          plan = Vector(blankEntry)
        )
      )
      assert(blankResult.left.exists(errs =>
        Vector(
          "spec.policy.appsDir",
          "spec.plan[0].spec.versionRef",
          "spec.plan[0].spec.installDir",
          "spec.plan[0].spec.createDirectories[0]",
          "spec.plan[0].spec.download.url",
          "spec.plan[0].spec.download.filename",
          "spec.plan[0].spec.executables[0].path",
          "spec.plan[0].spec.symlinks[0].path",
          "spec.plan[0].spec.symlinks[0].target",
          "spec.plan[0].spec.symlinks[0].sudo"
        ).forall(p => errs.exists(_.path == p))
      ))

      // Null map keys/values, version sources, checksum discovery, and archive mappings.
      val badDownload = firstEntry.spec.download.copy(
        checksum = Some(ChecksumSpec.discovery(
          null,
          ChecksumDiscoverySpec(null, " ", Some(null))
        )),
        archive = Some(ArchiveSpec(
          null,
          ArchiveExtract(
            files = Vector(ExtractMapping(null, "")),
            directories = Vector(null)
          )
        ))
      )
      val deepNullResult = BinaryDistributionProfile.validated(
        base.apiVersion,
        base.kind,
        base.metadata.copy(
          labels = Map((null: String) -> "v", "k" -> (null: String))
        ),
        base.spec.copy(
          versions = Map(
            (null: String) -> VersionSource.Pinned("1.0.0"),
            "dyn"          -> VersionSource.Dynamic(null, Some(null)),
            "res"          -> VersionSource.Resolver(null, " ")
          ),
          plan = Vector(firstEntry.copy(spec = firstEntry.spec.copy(download = badDownload)))
        )
      )
      assert(deepNullResult.left.exists(errs =>
        Vector(
          ValidationError("metadata.labels", "map key must not be null"),
          ValidationError("metadata.labels.k", "value must not be null"),
          ValidationError("spec.versions", "map key must not be null"),
          ValidationError("spec.versions.dyn.dynamic.type", "value must not be null"),
          ValidationError("spec.versions.dyn.dynamic.note", "value must not be null"),
          ValidationError("spec.versions.res.resolver.type", "value must not be null"),
          ValidationError("spec.versions.res.resolver.url", "required string must not be empty"),
          ValidationError(
            "spec.plan[0].spec.download.checksum.algorithm",
            "value must not be null"
          ),
          ValidationError(
            "spec.plan[0].spec.download.checksum.discover.type",
            "value must not be null"
          ),
          ValidationError(
            "spec.plan[0].spec.download.checksum.discover.url",
            "required string must not be empty"
          ),
          ValidationError(
            "spec.plan[0].spec.download.checksum.discover.file",
            "value must not be null"
          ),
          ValidationError("spec.plan[0].spec.download.archive.type", "value must not be null"),
          ValidationError(
            "spec.plan[0].spec.download.archive.extract.files[0].from",
            "required string must not be null"
          ),
          ValidationError(
            "spec.plan[0].spec.download.archive.extract.files[0].to",
            "required string must not be empty"
          ),
          ValidationError(
            "spec.plan[0].spec.download.archive.extract.directories[0]",
            "value must not be null"
          )
        ).forall(errs.contains)
      ))

    test("duplicate tool names are reported in first-occurrence order, skipping placeholders"):
      val base    = exampleProfile
      val entries = base.spec.plan
      val zeta    = entries(0)
      val alpha   = entries(1)
      val unique  = entries(2)
      // `alpha` repeats at index 3 before `zeta` repeats at index 4, but `zeta` appeared first.
      val orderedPlan = Vector(zeta, alpha, unique, alpha, zeta, alpha)
      val errors      = profileValidationErrors(base, base.spec.copy(plan = orderedPlan))
      assert(
        errors == Vector(
          ValidationError("spec.plan", s"duplicate tool name '${zeta.name}'"),
          ValidationError("spec.plan", s"duplicate tool name '${alpha.name}'")
        )
      )

      // Placeholder entries at failed decoder paths are ignored even when their sentinel repeats.
      val sentinel         = zeta.copy(name = ToolName.invalidSentinel)
      val withPlaceholders = base.copy(
        spec = base.spec.copy(plan = Vector(sentinel, zeta, sentinel, alpha, zeta))
      )
      val validated = ProfileValidator.validate(
        withPlaceholders,
        failedDecoderPaths = Set("spec.plan[0].name", "spec.plan[2].name")
      )
      assert(validated ==
        Vector(ValidationError("spec.plan", s"duplicate tool name '${zeta.name}'")))

    test("unknown fields within one mapping are reported in sorted key order"):
      val yaml = policyModeYaml("").replace(
        "metadata:\n  name: policy-mode",
        "metadata:\n  zExtra: 1\n  name: policy-mode\n  aExtra: 2\n  mExtra: 3"
      )
      val errors = validationErrors(yaml)
      assert(
        errors == Vector(
          ValidationError("metadata.aExtra", "unknown field 'aExtra'"),
          ValidationError("metadata.mExtra", "unknown field 'mExtra'"),
          ValidationError("metadata.zExtra", "unknown field 'zExtra'")
        )
      )

    test(
      "YamlDecode optionalStringList and optionalStringMap handle empty, wrong-typed, and mixed entries"
    ):
      assert(YamlDecode.optionalStringList(Map.empty, "dirs", "p") ==
        DecodeResult.valid(Vector.empty))
      assert(
        YamlDecode.optionalStringList(
          Map("dirs" -> YamlValue.Sequence(Vector.empty)),
          "dirs",
          "p"
        ) ==
          DecodeResult.valid(Vector.empty)
      )
      assert(
        YamlDecode.optionalStringList(Map("dirs" -> YamlValue.Str("oops")), "dirs", "p") ==
          DecodeResult.invalid(Vector.empty, "p", "value must be a list")
      )

      val mixedList = YamlDecode.optionalStringList(
        Map(
          "dirs" -> YamlValue.Sequence(Vector(
            YamlValue.Str("bin"),
            YamlValue.Num(42),
            YamlValue.Str("lib"),
            YamlValue.Bool(true)
          ))
        ),
        "dirs",
        "spec.dirs"
      )
      assert(mixedList.value == Vector("bin", "", "lib", ""))
      assert(
        mixedList.issues == Vector(
          DecodeIssue.PlaceholderFailure(ValidationError("spec.dirs[1]", "value must be a string")),
          DecodeIssue.PlaceholderFailure(ValidationError("spec.dirs[3]", "value must be a string"))
        )
      )

      assert(YamlDecode.optionalStringMap(Map.empty, "vars", "p") == DecodeResult.valid(Map.empty))
      assert(
        YamlDecode.optionalStringMap(Map("vars" -> YamlValue.Mapping(Map.empty)), "vars", "p") ==
          DecodeResult.valid(Map.empty)
      )
      assert(
        YamlDecode.optionalStringMap(
          Map("vars" -> YamlValue.Sequence(Vector.empty)),
          "vars",
          "p"
        ) ==
          DecodeResult.invalid(Map.empty, "p", "value must be a map")
      )

      val orderedEntries = VectorMap(
        "z" -> YamlValue.Str("1"),
        "a" -> YamlValue.Num(2),
        "m" -> YamlValue.Str("3"),
        "b" -> YamlValue.Bool(false),
        "q" -> YamlValue.Str("5")
      )
      val mixedMap = YamlDecode.optionalStringMap(
        Map("vars" -> YamlValue.Mapping(orderedEntries)),
        "vars",
        "spec.vars"
      )
      assert(mixedMap.value.keys.toVector == Vector("z", "a", "m", "b", "q"))
      assert(mixedMap.value == VectorMap("z" -> "1", "a" -> "", "m" -> "3", "b" -> "", "q" -> "5"))
      assert(
        mixedMap.issues == Vector(
          DecodeIssue.PlaceholderFailure(ValidationError("spec.vars.a", "value must be a string")),
          DecodeIssue.PlaceholderFailure(ValidationError("spec.vars.b", "value must be a string"))
        )
      )

    test(
      "YamlDecode requiredEnum and optionalEnum handle valid, missing, wrong-typed, and invalid values"
    ):
      val archiveSpec = ToolSpecDecoder.archiveTypeEnum
      assert(
        YamlDecode.requiredEnum(Map("type" -> YamlValue.Str("tar.xz")), "type", "p", archiveSpec) ==
          DecodeResult.valid(ArchiveType.TarXz)
      )
      assert(
        YamlDecode.requiredEnum(Map.empty, "type", "p", archiveSpec) ==
          DecodeResult.invalid(ArchiveType.Zip, "p", "required string is missing")
      )
      assert(
        YamlDecode.requiredEnum(Map("type" -> YamlValue.Str("   ")), "type", "p", archiveSpec) ==
          DecodeResult.invalid(ArchiveType.Zip, "p", "required string must not be empty")
      )
      assert(
        YamlDecode.requiredEnum(Map("type" -> YamlValue.Num(7)), "type", "p", archiveSpec) ==
          DecodeResult.invalid(ArchiveType.Zip, "p", "required string must be a string")
      )
      assert(
        YamlDecode.requiredEnum(Map("type" -> YamlValue.Str("rar")), "type", "p", archiveSpec) ==
          DecodeResult.invalid(
            ArchiveType.Zip,
            "p",
            "unsupported value 'rar', expected one of zip, tar.gz, tar.xz"
          )
      )

      val modeSpec = ManifestDecoder.policyModeEnum
      assert(
        YamlDecode.optionalEnum(Map.empty, "mode", "spec.policy.mode", modeSpec) ==
          DecodeResult.valid(PolicyMode.Developer)
      )
      assert(
        YamlDecode.optionalEnum(
          Map("mode" -> YamlValue.Str("strict")),
          "mode",
          "spec.policy.mode",
          modeSpec
        ) == DecodeResult.valid(PolicyMode.Strict)
      )
      assert(
        YamlDecode.optionalEnum(
          Map("mode" -> YamlValue.Bool(true)),
          "mode",
          "spec.policy.mode",
          modeSpec
        ) ==
          DecodeResult.invalid(PolicyMode.Developer, "spec.policy.mode", "value must be a string")
      )
      assert(
        YamlDecode.optionalEnum(
          Map("mode" -> YamlValue.Str("relaxed")),
          "mode",
          "spec.policy.mode",
          modeSpec
        ) == DecodeResult.invalid(
          PolicyMode.Developer,
          "spec.policy.mode",
          "unsupported value 'relaxed', expected one of developer, strict"
        )
      )

    test("invalid and missing manifest enum fields report exact paths and expected values"):
      val invalidEnumsYaml = """apiVersion: example.invalid/v2
                               |kind: UnknownKind
                               |metadata:
                               |  name: invalid-enums
                               |spec:
                               |  policy:
                               |    mode: custom
                               |    appsDir: "${HOME}/.apps"
                               |  vars: {}
                               |  versions:
                               |    dyn:
                               |      dynamic:
                               |        type: polling
                               |    res:
                               |      resolver:
                               |        type: dns-txt
                               |        url: https://example.invalid/version.txt
                               |  plan:
                               |    - name: alpha
                               |      kind: shell-script
                               |      spec:
                               |        versionRef: res
                               |        installDir: "${appsDir}/alpha"
                               |        download:
                               |          url: https://example.invalid/alpha.rar
                               |          filename: alpha.rar
                               |          checksum:
                               |            algorithm: md5
                               |            discover:
                               |              type: md5sum
                               |              url: https://example.invalid/MD5SUMS
                               |          archive:
                               |            type: rar
                               |            extract:
                               |              files:
                               |                - from: alpha
                               |                  to: bin/alpha
                               |        executables:
                               |          - path: bin/alpha
                               |""".stripMargin

      val errors = validationErrors(invalidEnumsYaml)
      assert(errors == Vector(
        ValidationError(
          "apiVersion",
          "unsupported value 'example.invalid/v2', expected one of binstaller.io/v1alpha1"
        ),
        ValidationError(
          "kind",
          "unsupported value 'UnknownKind', expected one of BinaryDistributionProfile"
        ),
        ValidationError(
          "spec.policy.mode",
          "unsupported value 'custom', expected one of developer, strict"
        ),
        ValidationError(
          "spec.versions.dyn.dynamic.type",
          "unsupported value 'polling', expected one of latest-url"
        ),
        ValidationError(
          "spec.versions.res.resolver.type",
          "unsupported value 'dns-txt', expected one of http-text"
        ),
        ValidationError(
          "spec.plan[0].kind",
          "unsupported value 'shell-script', expected one of binary-tool"
        ),
        ValidationError(
          "spec.plan[0].spec.download.checksum.algorithm",
          "unsupported value 'md5', expected one of sha256"
        ),
        ValidationError(
          "spec.plan[0].spec.download.checksum.discover.type",
          "unsupported value 'md5sum', expected one of sha256sum"
        ),
        ValidationError(
          "spec.plan[0].spec.download.archive.type",
          "unsupported value 'rar', expected one of zip, tar.gz, tar.xz"
        )
      ))

      val missingApiVersionErrors =
        validationErrors(policyModeYaml("").replace("apiVersion: binstaller.io/v1alpha1\n", ""))
      assert(missingApiVersionErrors == Vector(
        ValidationError("apiVersion", "required string is missing")
      ))

    test(
      "ManifestPath.hasAncestorIn agrees with reference oracle across root, nested, sibling, and special-key paths"
    ):
      def isAtOrUnder(path: String, ancestor: String): Boolean = ancestor == "$" ||
        path == ancestor ||
        (path.length > ancestor.length &&
          path.startsWith(ancestor) &&
          (path.charAt(ancestor.length) == '.' || path.charAt(ancestor.length) == '['))

      val cases = Vector(
        ("spec.plan[0].name", "$", true),
        ("$", "$", true),
        ("spec.versions", "spec.versions", true),
        ("spec.plan[0].name", "spec.plan[0]", true),
        ("spec.plan[0].name", "spec.plan", true),
        ("spec.plan[0].name", "spec", true),
        ("spec.plan2", "spec.plan", false),
        ("spec.plan[10].name", "spec.plan[1]", false),
        ("spec.plan", "spec.plan[0]", false),
        ("spec.policy.allowSudoSymlinksExtra", "spec.policy.allowSudoSymlinks", false),
        ("spec.versions.a.b.dynamic.type", "spec.versions.a.b", true),
        ("spec.versions.a.b.dynamic.type", "spec.versions.a", true),
        ("spec.versions.a[0].dynamic.type", "spec.versions.a[0]", true),
        ("spec.versions.a[0].dynamic.type", "spec.versions.a", true),
        ("spec.versions.a.bc", "spec.versions.a.b", false),
        (".leading", "", true),
        ("[0]", "", true),
        ("plain", "", false)
      )
      cases.foreach: (path, ancestor, expected) =>
        assert(isAtOrUnder(path, ancestor) == expected)
        assert(ManifestPath.hasAncestorIn(path, Set(ancestor)) == expected)
        assert(!ManifestPath.hasAncestorIn(path, Set.empty))

      val ancestorSets = Vector(
        Set.empty[String],
        Set("$"),
        Set("spec.versions", "spec.plan[0].name"),
        Set("spec.versions.a.b", "spec.versions.a[0]", "spec.plan[1]"),
        Set("spec.plan", "metadata.labels"),
        Set("", "spec.policy")
      )
      val samplePaths = Vector(
        "$",
        "metadata.name",
        "metadata.labels.env",
        "spec.policy.allowSudoSymlinks",
        "spec.versions",
        "spec.versions.a.b.dynamic.type",
        "spec.versions.a[0].dynamic.type",
        "spec.versions.a.bc",
        "spec.plan[0].name",
        "spec.plan[1].spec.versionRef",
        "spec.plan[10].spec.versionRef",
        "spec.plan2",
        ".leading",
        "[0]",
        "plain"
      )
      for
        ancestors <- ancestorSets
        path      <- samplePaths
      do
        assert(
          ManifestPath.hasAncestorIn(path, ancestors) ==
            ancestors.exists(isAtOrUnder(path, _))
        )

    test("ProfileValidator handles empty and non-empty failedDecoderPaths consistently"):
      val base    = exampleProfile
      val entries = base.spec.plan
      val entry0  = entries(0).copy(
        when = Some(WhenClause(Some(OsClause(Some("linx"))), Some("sparc"))),
        spec = entries(0).spec.copy(
          versionRef = "missing-0",
          symlinks = Vector(SymlinkSpec("/usr/local/bin/t0", "bin/t0", SymlinkPrivilege.Sudo))
        )
      )
      val entry1 = entries(1).copy(
        name = entries(0).name,
        when = Some(WhenClause(Some(OsClause(Some("linux"))), Some("amd64"))),
        spec = entries(1).spec.copy(versionRef = "missing-1", symlinks = Vector.empty)
      )
      val brokenProfile = base.copy(
        spec = base.spec.copy(
          policy = base.spec.policy.copy(allowSudoSymlinks = PolicyOverride.Disabled),
          plan = Vector(entry0, entry1)
        )
      )

      val withoutFailedPaths = ProfileValidator.validate(brokenProfile, Set.empty)
      assert(withoutFailedPaths == Vector(
        ValidationError("spec.plan", s"duplicate tool name '${entry0.name}'"),
        ValidationError(
          "spec.plan[0].spec.versionRef",
          s"tool '${entry0.name}' references unknown version 'missing-0'"
        ),
        ValidationError(
          "spec.plan[1].spec.versionRef",
          s"tool '${entry1.name}' references unknown version 'missing-1'"
        ),
        ValidationError(
          "spec.plan[0].spec.symlinks[0].sudo",
          s"tool '${entry0.name}' uses a sudo symlink but policy.allowSudoSymlinks is false"
        ),
        ValidationError(
          "spec.plan[0].when.os.family",
          s"unsupported value 'linx', expected $osFamilySpellings"
        ),
        ValidationError(
          "spec.plan[0].when.architecture",
          "unsupported value 'sparc', expected one of " +
            "amd64, x86_64, x64, arm64, aarch64, 386, x86, i386, i486, i586, i686"
        )
      ))

      val withNameAndWhenFailed = ProfileValidator.validate(
        brokenProfile,
        Set("spec.plan[0].name", "spec.plan[0].when")
      )
      assert(withNameAndWhenFailed == Vector(
        ValidationError(
          "spec.plan[0].spec.versionRef",
          "plan entry 0 references unknown version 'missing-0'"
        ),
        ValidationError(
          "spec.plan[1].spec.versionRef",
          s"tool '${entry1.name}' references unknown version 'missing-1'"
        ),
        ValidationError(
          "spec.plan[0].spec.symlinks[0].sudo",
          "plan entry 0 uses a sudo symlink but policy.allowSudoSymlinks is false"
        )
      ))

      val withVersionsAndPolicyFailed = ProfileValidator.validate(
        brokenProfile,
        Set("spec.versions", "spec.policy")
      )
      assert(withVersionsAndPolicyFailed.map(_.path) == Vector(
        "spec.plan",
        "spec.plan[0].when.os.family",
        "spec.plan[0].when.architecture"
      ))

      assert(ProfileValidator.validate(brokenProfile, Set("$")).isEmpty)

    test("ConfigLoadError.renderLines rejects null error, null error list, and null entries"):
      val nullError = assertThrows[NullPointerException]:
        val _ = ConfigLoadError.renderLines(null)
      assert(Option(nullError.getMessage).contains("error must not be null"))

      val nullVectorError = ConfigLoadError.ValidationFailed(null)
      val nullErrors      = assertThrows[NullPointerException]:
        val _ = ConfigLoadError.renderLines(nullVectorError)
      assert(Option(nullErrors.getMessage).contains("errors must not be null"))

      val nullEntryError = ConfigLoadError.ValidationFailed(Vector(null))
      val nullEntry      = assertThrows[NullPointerException]:
        val _ = ConfigLoadError.renderLines(nullEntryError)
      assert(Option(nullEntry.getMessage).contains("validation error must not be null"))

  private def validationErrors(yaml: String): Vector[ValidationError] =
    ConfigModule.loadString(yaml) match
      case Left(ConfigLoadError.ValidationFailed(errors)) => errors
      case Left(error)    => abort(s"expected validation errors, got $error")
      case Right(profile) => abort(s"expected validation errors, got $profile")

  private def profileValidationErrors(
      profile: BinaryDistributionProfile,
      spec: ProfileSpec
  ): Vector[ValidationError] = BinaryDistributionProfile.validated(
    profile.apiVersion,
    profile.kind,
    profile.metadata,
    spec
  ) match
    case Left(errors)     => errors
    case Right(validated) => abort(s"expected profile validation errors, got $validated")

  private def exampleProfile: BinaryDistributionProfile = ConfigModule.load(exampleConfigPath) match
    case Right(profile) => profile
    case Left(error)    => abort(s"expected valid example config, got $error")

  private def pinnedVersions(profile: BinaryDistributionProfile): Vector[(String, String)] =
    exampleToolNames.flatMap: name =>
      profile.spec.versions.get(name).collect:
        case VersionSource.Pinned(value) => name -> value

  private def dynamicLatestUrlNames(profile: BinaryDistributionProfile): Vector[String] =
    exampleToolNames.filter: name =>
      profile.spec.versions.get(name).exists:
        case VersionSource.Dynamic(DynamicVersionKind.LatestUrl, _) => true
        case _                                                      => false

  private def checksumFor(
      profile: BinaryDistributionProfile,
      toolName: String
  ): Option[ChecksumSpec] = toolNamed(profile, toolName).spec.download.checksum

  private def toolNamed(profile: BinaryDistributionProfile, name: String): PlanEntry =
    profile.spec.plan.find(_.name.value == name).getOrElse(abort(s"missing tool $name"))

  private def exampleWithSudoPolicy(
      allowSudoSymlinks: Boolean
  ): Either[ConfigLoadError, BinaryDistributionProfile] =
    val source = Files.readString(exampleConfigPath)
    // Silent false-pass guard: if the example config drifts, the replace below is a no-op.
    assert(source.contains("allowSudoSymlinks: true"))
    ConfigModule.loadString(source.replace(
      "allowSudoSymlinks: true",
      s"allowSudoSymlinks: $allowSudoSymlinks"
    ))

  private def errorAt(path: String)(error: ValidationError): Boolean = error.path == path

  private def parseFailure(yaml: String): String = ConfigModule.loadString(yaml) match
    case Left(ConfigLoadError.ParseFailed(message)) => message
    case result => abort(s"expected a parse failure, got $result")

  // A hang must fail its test instead of stalling the suite. The global pool's threads are
  // daemons, so a thread stuck in a loop does not keep the test JVM alive.
  private def withinSeconds[A](seconds: Int, body: () => A): A =
    Await.result(Future(body())(using ExecutionContext.global), seconds.seconds)

  private val osFamilySpellings = "one of linux, darwin, macos, mac, osx, windows"

  private def abort(message: String): Nothing = throw java.lang.AssertionError(message)

  /** Parse a hex literal into a digest, failing the test rather than the assertion on a typo. */
  private def digest(hex: String): Sha256Digest = Sha256Digest.fromString(hex) match
    case Right(value) => value
    case Left(error)  => abort(s"invalid test digest: $error")

  private def exampleConfigPath: Path =
    val directCandidate = sys.props
      .get("binstaller.exampleConfig")
      .filter(_.nonEmpty)
      .iterator
      .map(Path.of(_).toAbsolutePath)
    (directCandidate ++ repoRootCandidates.map(_.resolve("config.example.yaml")))
      .find(Files.exists(_))
      .getOrElse(abort("could not locate config.example.yaml"))

  private def repoRootCandidates: Iterator[Path] =
    sys.props.get("binstaller.repoRoot").iterator.map(Path.of(_).toAbsolutePath) ++
      upwardPaths(Path.of("").toAbsolutePath)

  private def upwardPaths(start: Path): Iterator[Path] =
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null)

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

  private val expectedPinnedVersions: Vector[(String, String)] = Vector(
    "yazi"                -> "v26.5.6",
    "zig"                 -> "0.15.2",
    "kind"                -> "0.31.0",
    "zellij"              -> "0.44.1",
    "helm"                -> "v3.21.2",
    "kustomize"           -> "v5.8.1",
    "lazygit"             -> "0.61.0",
    "jujutsu"             -> "0.40.0",
    "dotbot"              -> "v0.3.0",
    "nerd-font-installer" -> "v1.0.6"
  )

  private val expectedDynamicLatestUrlNames: Vector[String] = Vector(
    "minikube",
    "xplr",
    "neovide",
    "neovim"
  )

  private val invalidValuesYaml: String = """
                                            |apiVersion: example.invalid/v1
                                            |kind: WrongKind
                                            |metadata:
                                            |  name: invalid-values
                                            |spec:
                                            |  policy:
                                            |    appsDir: "${HOME}/.apps"
                                            |    allowSudoSymlinks: true
                                            |  vars: {}
                                            |  versions:
                                            |    alpha: "1.0.0"
                                            |  plan:
                                            |    - name: alpha
                                            |      kind: legacy-script
                                            |      spec:
                                            |        versionRef: alpha
                                            |        installDir: "${appsDir}/alpha"
                                            |        download:
                                            |          url: https://example.invalid/alpha.tar.rar
                                            |          filename: alpha.tar.rar
                                            |          archive:
                                            |            type: rar
                                            |            extract:
                                            |              files:
                                            |                - from: alpha
                                            |                  to: bin/alpha
                                            |        installer:
                                            |          shell: fish
                                            |          args: []
                                            |        executables:
                                            |          - path: bin/alpha
                                            |            mode: "755"
                                            |""".stripMargin

  private val invalidChecksumYaml: String = """
                                              |apiVersion: binstaller.io/v1alpha1
                                              |kind: BinaryDistributionProfile
                                              |metadata:
                                              |  name: invalid-checksum
                                              |spec:
                                              |  policy:
                                              |    appsDir: "${HOME}/.apps"
                                              |  vars: {}
                                              |  versions:
                                              |    alpha: "1.0.0"
                                              |  plan:
                                              |    - name: alpha
                                              |      kind: binary-tool
                                              |      spec:
                                              |        versionRef: alpha
                                              |        installDir: "${appsDir}/alpha"
                                              |        download:
                                              |          url: https://example.invalid/alpha
                                              |          filename: alpha
                                              |          checksum:
                                              |            algorithm: sha256
                                              |            value: not-a-sha
                                              |        executables:
                                              |          - path: bin/alpha
                                              |""".stripMargin

  private val checksumDiscoveryYaml: String =
    """
      |apiVersion: binstaller.io/v1alpha1
      |kind: BinaryDistributionProfile
      |metadata:
      |  name: checksum-discovery
      |spec:
      |  policy:
      |    appsDir: "${HOME}/.apps"
      |  vars: {}
      |  versions:
      |    alpha: "1.0.0"
      |  plan:
      |    - name: alpha
      |      kind: binary-tool
      |      spec:
      |        versionRef: alpha
      |        installDir: "${appsDir}/alpha"
      |        download:
      |          url: https://example.invalid/releases/${version}/alpha-${version}.tar.gz
      |          filename: alpha-${version}.tar.gz
      |          checksum:
      |            algorithm: sha256
      |            discover:
      |              type: sha256sum
      |              url: https://example.invalid/releases/${version}/SHA256SUMS
      |              file: alpha-${version}.tar.gz
      |        executables:
      |          - path: bin/alpha
      |""".stripMargin

  private val ambiguousChecksumYaml: String =
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: ambiguous-checksum
       |spec:
       |  policy:
       |    appsDir: "$${HOME}/.apps"
       |  vars: {}
       |  versions:
       |    alpha: "1.0.0"
       |  plan:
       |    - name: alpha
       |      kind: binary-tool
       |      spec:
       |        versionRef: alpha
       |        installDir: "$${appsDir}/alpha"
       |        download:
       |          url: https://example.invalid/alpha
       |          filename: alpha
       |          checksum:
       |            algorithm: sha256
       |            value: ${"a" * 64}
       |            discover:
       |              type: sha256sum
       |              url: https://example.invalid/SHA256SUMS
       |        executables:
       |          - path: bin/alpha
       |""".stripMargin

  private val duplicateNamesYaml: String = """
                                             |apiVersion: binstaller.io/v1alpha1
                                             |kind: BinaryDistributionProfile
                                             |metadata:
                                             |  name: duplicate-names
                                             |spec:
                                             |  policy:
                                             |    appsDir: "${HOME}/.apps"
                                             |  vars: {}
                                             |  versions:
                                             |    alpha: "1.0.0"
                                             |    beta: "2.0.0"
                                             |  plan:
                                             |    - name: alpha
                                             |      kind: binary-tool
                                             |      spec:
                                             |        versionRef: alpha
                                             |        installDir: "${appsDir}/alpha"
                                             |        download:
                                             |          url: https://example.invalid/alpha
                                             |          filename: alpha
                                             |        executables:
                                             |          - path: bin/alpha
                                             |    - name: beta
                                             |      kind: binary-tool
                                             |      spec:
                                             |        versionRef: beta
                                             |        installDir: "${appsDir}/beta"
                                             |        download:
                                             |          url: https://example.invalid/beta
                                             |          filename: beta
                                             |        executables:
                                             |          - path: bin/beta
                                             |    - name: alpha
                                             |      kind: binary-tool
                                             |      spec:
                                             |        versionRef: alpha
                                             |        installDir: "${appsDir}/alpha-again"
                                             |        download:
                                             |          url: https://example.invalid/alpha-again
                                             |          filename: alpha-again
                                             |        executables:
                                             |          - path: bin/alpha
                                             |    - name: beta
                                             |      kind: binary-tool
                                             |      spec:
                                             |        versionRef: beta
                                             |        installDir: "${appsDir}/beta-again"
                                             |        download:
                                             |          url: https://example.invalid/beta-again
                                             |          filename: beta-again
                                             |        executables:
                                             |          - path: bin/beta
                                             |""".stripMargin

  private val unknownVersionYaml: String = """
                                             |apiVersion: binstaller.io/v1alpha1
                                             |kind: BinaryDistributionProfile
                                             |metadata:
                                             |  name: unknown-version
                                             |spec:
                                             |  policy:
                                             |    appsDir: "${HOME}/.apps"
                                             |  vars: {}
                                             |  versions:
                                             |    known: "1.0.0"
                                             |  plan:
                                             |    - name: alpha
                                             |      kind: binary-tool
                                             |      spec:
                                             |        versionRef: missing
                                             |        installDir: "${appsDir}/alpha"
                                             |        download:
                                             |          url: https://example.invalid/alpha
                                             |          filename: alpha
                                             |        executables:
                                             |          - path: bin/alpha
                                             |""".stripMargin

  private val unsafeToolNamesYaml: String = """
                                              |apiVersion: binstaller.io/v1alpha1
                                              |kind: BinaryDistributionProfile
                                              |metadata:
                                              |  name: unsafe-tool-names
                                              |spec:
                                              |  policy:
                                              |    appsDir: "${HOME}/.apps"
                                              |  vars: {}
                                              |  versions:
                                              |    alpha: "1.0.0"
                                              |  plan:
                                              |    - name: ""
                                              |      kind: binary-tool
                                              |      spec:
                                              |        versionRef: alpha
                                              |        installDir: "${appsDir}/empty"
                                              |        download:
                                              |          url: https://example.invalid/empty
                                              |          filename: empty
                                              |        executables:
                                              |          - path: bin/empty
                                              |    - name: ".."
                                              |      kind: binary-tool
                                              |      spec:
                                              |        versionRef: alpha
                                              |        installDir: "${appsDir}/traversal"
                                              |        download:
                                              |          url: https://example.invalid/traversal
                                              |          filename: traversal
                                              |        executables:
                                              |          - path: bin/traversal
                                              |    - name: "bad\a"
                                              |      kind: binary-tool
                                              |      spec:
                                              |        versionRef: alpha
                                              |        installDir: "${appsDir}/control"
                                              |        download:
                                              |          url: https://example.invalid/control
                                              |          filename: control
                                              |        executables:
                                              |          - path: bin/control
                                              |    - name: alpha/beta
                                              |      kind: binary-tool
                                              |      spec:
                                              |        versionRef: alpha
                                              |        installDir: "${appsDir}/separator"
                                              |        download:
                                              |          url: https://example.invalid/separator
                                              |          filename: separator
                                              |        executables:
                                              |          - path: bin/separator
                                              |""".stripMargin

  private val unsupportedInstallerYaml: String =
    """
      |apiVersion: binstaller.io/v1alpha1
      |kind: BinaryDistributionProfile
      |metadata:
      |  name: unsupported-installer
      |spec:
      |  policy:
      |    appsDir: "${HOME}/.apps"
      |  vars: {}
      |  versions:
      |    alpha: "1.0.0"
      |  plan:
      |    - name: alpha
      |      kind: binary-tool
      |      spec:
      |        versionRef: alpha
      |        installDir: "${appsDir}/alpha"
      |        download:
      |          url: https://example.invalid/install.sh
      |          filename: install.sh
      |        installer:
      |          shell: sh
      |          args:
      |            - "${downloadPath}"
      |        executables:
      |          - path: bin/alpha
      |""".stripMargin

  private val emptyUrlYaml: String = """
                                       |apiVersion: binstaller.io/v1alpha1
                                       |kind: BinaryDistributionProfile
                                       |metadata:
                                       |  name: empty-url
                                       |spec:
                                       |  policy:
                                       |    appsDir: "${HOME}/.apps"
                                       |  vars: {}
                                       |  versions:
                                       |    alpha: "1.0.0"
                                       |  plan:
                                       |    - name: alpha
                                       |      kind: binary-tool
                                       |      spec:
                                       |        versionRef: alpha
                                       |        installDir: "${appsDir}/alpha"
                                       |        download:
                                       |          url: ""
                                       |          filename: alpha
                                       |        executables:
                                       |          - path: bin/alpha
                                       |""".stripMargin

  private val numericVersionYaml: String = """
                                             |apiVersion: binstaller.io/v1alpha1
                                             |kind: BinaryDistributionProfile
                                             |metadata:
                                             |  name: numeric-version
                                             |spec:
                                             |  policy:
                                             |    appsDir: "${HOME}/.apps"
                                             |  vars: {}
                                             |  versions:
                                             |    alpha: 1.20
                                             |  plan:
                                             |    - name: alpha
                                             |      kind: binary-tool
                                             |      spec:
                                             |        versionRef: alpha
                                             |        installDir: "${appsDir}/alpha"
                                             |        download:
                                             |          url: https://example.invalid/alpha
                                             |          filename: alpha
                                             |        executables:
                                             |          - path: bin/alpha
                                             |""".stripMargin

  private val unsafeMetadataNameYaml: String = """
                                                 |apiVersion: binstaller.io/v1alpha1
                                                 |kind: BinaryDistributionProfile
                                                 |metadata:
                                                 |  name: "../escape"
                                                 |spec:
                                                 |  policy:
                                                 |    appsDir: "${HOME}/.apps"
                                                 |  vars: {}
                                                 |  versions:
                                                 |    alpha: "1.0.0"
                                                 |  plan:
                                                 |    - name: alpha
                                                 |      kind: binary-tool
                                                 |      spec:
                                                 |        versionRef: alpha
                                                 |        installDir: "${appsDir}/alpha"
                                                 |        download:
                                                 |          url: https://example.invalid/alpha
                                                 |          filename: alpha
                                                 |        executables:
                                                 |          - path: bin/alpha
                                                 |""".stripMargin

  private val twoEmptySiblingFieldsYaml: String = """
                                                    |apiVersion: binstaller.io/v1alpha1
                                                    |kind: BinaryDistributionProfile
                                                    |metadata:
                                                    |  name: two-empty-siblings
                                                    |spec:
                                                    |  policy:
                                                    |    appsDir: "${HOME}/.apps"
                                                    |  vars: {}
                                                    |  versions:
                                                    |    alpha: "1.0.0"
                                                    |  plan:
                                                    |    - name: alpha
                                                    |      kind: binary-tool
                                                    |      spec:
                                                    |        versionRef: alpha
                                                    |        installDir: "${appsDir}/alpha"
                                                    |        download:
                                                    |          url: ""
                                                    |          filename: ""
                                                    |        executables:
                                                    |          - path: bin/alpha
                                                    |""".stripMargin

  private def policyModeYaml(policyLines: String): String =
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: policy-mode
       |spec:
       |  policy:
       |    appsDir: "$${HOME}/.apps"
       |    $policyLines
       |  vars: {}
       |  versions:
       |    alpha: "1.0.0"
       |  plan:
       |    - name: alpha
       |      kind: binary-tool
       |      spec:
       |        versionRef: alpha
       |        installDir: "$${appsDir}/alpha"
       |        download:
       |          url: https://example.invalid/alpha
       |          filename: alpha
       |        executables:
       |          - path: bin/alpha
       |""".stripMargin

  private def whenYaml(selector: String): String = policyModeYaml("").replace(
    "      kind: binary-tool",
    s"      kind: binary-tool\n      when:\n        $selector"
  )

  private def sudoSymlinkYaml(allowSudoSymlinks: Boolean): String =
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: sudo-symlink
       |spec:
       |  policy:
       |    appsDir: "$${HOME}/.apps"
       |    allowSudoSymlinks: $allowSudoSymlinks
       |  vars: {}
       |  versions:
       |    alpha: "1.0.0"
       |  plan:
       |    - name: alpha
       |      kind: binary-tool
       |      spec:
       |        versionRef: alpha
       |        installDir: "$${appsDir}/alpha"
       |        download:
       |          url: https://example.invalid/alpha
       |          filename: alpha
       |        executables:
       |          - path: bin/alpha
       |        symlinks:
       |          - path: /usr/local/bin/alpha
       |            target: "$${appsDir}/alpha/bin/alpha"
       |            sudo: true
       |""".stripMargin

  private val strictSudoSymlinkYaml: String = """
                                                |apiVersion: binstaller.io/v1alpha1
                                                |kind: BinaryDistributionProfile
                                                |metadata:
                                                |  name: strict-sudo-symlink
                                                |spec:
                                                |  policy:
                                                |    mode: strict
                                                |    appsDir: "${HOME}/.apps"
                                                |  vars: {}
                                                |  versions:
                                                |    alpha: "1.0.0"
                                                |  plan:
                                                |    - name: alpha
                                                |      kind: binary-tool
                                                |      spec:
                                                |        versionRef: alpha
                                                |        installDir: "${appsDir}/alpha"
                                                |        download:
                                                |          url: https://example.invalid/alpha
                                                |          filename: alpha
                                                |        executables:
                                                |          - path: bin/alpha
                                                |        symlinks:
                                                |          - path: /usr/local/bin/alpha
                                                |            target: "${appsDir}/alpha/bin/alpha"
                                                |            sudo: true
                                                |""".stripMargin
