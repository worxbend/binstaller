package binstaller.core

import binstaller.config.BinaryToolSpec
import binstaller.config.ChecksumAlgorithm
import binstaller.config.ConfigLoadError
import binstaller.config.ConfigModule
import binstaller.config.DownloadSpec
import binstaller.config.PlanEntry
import binstaller.config.PlanKind
import binstaller.config.Sha256Digest
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import scala.jdk.CollectionConverters.*
import upickle.default.read
import upickle.default.write

/** The `versions` and `lock` commands, checksum discovery, and locked apply. */
object VersionsAndLockTest extends TestSuite with CoreTestSupport:

  val tests: Tests = Tests:
    test("versions output includes package version summary table"):
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient("v1.34.0"),
        resolutionOptions = testResolutionOptions
      )
      val result = service.versions(applyOptions(exampleConfigPath))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.exists(line =>
        line.startsWith("package") && line.endsWith("newer version")
      ))
      // yazi and kustomize are GitHub release-download tools; the fake client cannot reach the
      // GitHub latest-release API, so their status is unknown ("?") rather than a false "-".
      // helm, kubectl and minikube are never checked at all (non-GitHub or dynamic-latest), so
      // they also render "?" — only a genuinely checked up-to-date tool may render "-".
      assert(versionSummaryRowExists(result.lines, "yazi", "v26.5.6", "?"))
      assert(versionSummaryRowExists(result.lines, "helm", "v3.21.2", "?"))
      assert(versionSummaryRowExists(result.lines, "kustomize", "v5.8.1", "?"))

      // The same facts also cross the boundary as data, so a renderer never has to split the
      // padded text back into columns to recover them.
      assert(result.versionRows.contains(
        VersionSummaryRow("helm", "v3.21.2", NewerVersionStatus.Unknown)
      ))
      assert(result.versionRows.contains(
        VersionSummaryRow("yazi", "v26.5.6", NewerVersionStatus.Unknown)
      ))
      assert(versionSummaryRowExists(result.lines, "kubectl", "v1.34.0", "?"))
      assert(versionSummaryRowExists(result.lines, "minikube", "dynamic latest-url", "?"))
      assert(!result.lines.exists(_.contains("https://")))
      assert(!result.lines.exists(_.contains("final url")))

    test("versions output reports newer GitHub release for pinned downloads"):
      val tempRoot = tempDirectory("core-github-latest")
      val config   = writeConfig(tempRoot, githubReleaseYaml(tempRoot, "0.40.0"))
      val service  = testResolvingService(
        httpTextClient = RoutingHttpTextClient(Map(
          "https://api.github.com/repos/jj-vcs/jj/releases/latest" -> Right(HttpTextResponse(
            """{"tag_name":"v0.41.0"}""",
            UrlProvenance.direct("https://api.github.com/repos/jj-vcs/jj/releases/latest")
          ))
        ))
      )

      val result = service.versions(applyOptions(config))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(versionSummaryRowExists(result.lines, "jujutsu", "0.40.0", "v0.41.0"))
      assert(!result.lines.exists(_.contains("github:")))

    test("versions checks the same GitHub repository once for several tools"):
      val apiUrl = "https://api.github.com/repos/jj-vcs/jj/releases/latest"
      val plan   = resolve(sameRepoGitHubYaml)
      val calls  = java.util.concurrent.atomic.AtomicInteger(0)
      val client = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          assert(url == apiUrl)
          val _ = calls.incrementAndGet()
          Right(HttpTextResponse("""{"tag_name":"v0.41.0"}""", UrlProvenance.direct(url)))

      val statuses = GitHubReleaseVersions.versionStatusByTool(plan, client)

      assert(calls.get() == 1)
      assert(statuses == Map(
        toolName("jujutsu")     -> NewerVersionStatus.Available("v0.41.0"),
        toolName("jujutsu-alt") -> NewerVersionStatus.Available("v0.41.0")
      ))

    test("semantic version ordering distinguishes stable and prerelease versions"):
      assert(VersionOrdering.compare("v1.2.0", "v1.2.0-rc.1") == VersionOrder.Greater)
      assert(VersionOrdering.compare("v1.2.0-rc.2", "v1.2.0-rc.1") == VersionOrder.Greater)
      assert(VersionOrdering.compare("v1.2.0-rc.1", "v1.2.0") == VersionOrder.Less)

    test("sha256sum lookup prefers exact path over basename and resolves it"):
      val content = s"${"a" * 64}  linux/tool\n${"b" * 64}  darwin/tool\n"
      assert(Sha256SumChecksumFile.find(content, "linux/tool") ==
        Sha256SumChecksumFile.Lookup.Found(digest("a" * 64)))
      assert(Sha256SumChecksumFile.find(content, "darwin/tool") ==
        Sha256SumChecksumFile.Lookup.Found(digest("b" * 64)))

    test("sha256sum lookup reports ambiguity for basename-colliding entries"):
      val content = s"${"a" * 64}  linux/tool\n${"b" * 64}  darwin/tool\n"
      Sha256SumChecksumFile.find(content, "tool") match
        case Sha256SumChecksumFile.Lookup.Ambiguous(paths) =>
          assert(paths == Vector("linux/tool", "darwin/tool"))
        case other => abort(s"expected ambiguous lookup, got $other")

    test("sha256sum lookup collapses duplicate identical digests to a single found entry"):
      val content = s"${"c" * 64}  tool\n${"C" * 64} *tool\n"
      assert(Sha256SumChecksumFile.find(content, "tool") ==
        Sha256SumChecksumFile.Lookup.Found(digest("c" * 64)))

    test("sha256sum lookup reports not found when no entry matches"):
      val content = s"${"a" * 64}  other\n"
      assert(Sha256SumChecksumFile.find(content, "tool") == Sha256SumChecksumFile.Lookup.NotFound)

    test("sha256sum lookup unescapes GNU backslash-prefixed filenames"):
      val content = s"\\${"a" * 64}  weird\\\\name\n"
      assert(Sha256SumChecksumFile.find(content, "weird\\name") ==
        Sha256SumChecksumFile.Lookup.Found(digest("a" * 64)))

    test("versions output flags unavailable GitHub release metadata without failing"):
      val tempRoot = tempDirectory("core-github-unavailable")
      val config   = writeConfig(tempRoot, githubReleaseYaml(tempRoot, "0.40.0"))
      val service  = testResolvingService(
        httpTextClient = RoutingHttpTextClient(Map(
          "https://api.github.com/repos/jj-vcs/jj/releases/latest" ->
            Left(HttpTextError(
              "https://api.github.com/repos/jj-vcs/jj/releases/latest",
              "HTTP 403"
            ))
        ))
      )

      val result = service.versions(applyOptions(config))

      assert(result.status == InstallerRunStatus.Succeeded)
      // A failed latest-release fetch renders "?" so it is distinguishable from a genuine "-".
      assert(versionSummaryRowExists(result.lines, "jujutsu", "0.40.0", "?"))
      assert(!result.lines.exists(_.contains("HTTP 403")))

    test("lock writes pinned http-text and dynamic source metadata without apply state"):
      val tempRoot = tempDirectory("core-lock")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("resolved.lock.json")
      val service  = testResolvingService(
        LockHttpTextClient(
          "2.0.0",
          UrlProvenance(
            "https://example.invalid/beta-version",
            "https://cdn.example.invalid/beta-version",
            Vector(UrlRedirectHop(
              "https://example.invalid/beta-version",
              "https://cdn.example.invalid/beta-version",
              302
            ))
          )
        ),
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("lock must not download"),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        RoutingBinaryMetadataClient(Map(
          "https://example.invalid/alpha-1.0.0" -> BinaryMetadata(
            Some(11L),
            UrlProvenance.direct("https://example.invalid/alpha-1.0.0"),
            Some(Sha256Digest.trusted("a" * 64))
          ),
          "https://example.invalid/beta-2.0.0" -> BinaryMetadata(
            Some(22L),
            UrlProvenance(
              "https://example.invalid/beta-2.0.0",
              "https://cdn.example.invalid/beta-2.0.0",
              Vector(UrlRedirectHop(
                "https://example.invalid/beta-2.0.0",
                "https://cdn.example.invalid/beta-2.0.0",
                301
              ))
            ),
            Some(Sha256Digest.trusted("b" * 64))
          ),
          "https://example.invalid/latest/gamma" -> BinaryMetadata(
            None,
            UrlProvenance.direct("https://example.invalid/latest/gamma"),
            Some(Sha256Digest.trusted("c" * 64))
          )
        )),
        LockFileStore.nio
      )

      val result = service.lock(applyOptions(config), LockOptions(lockPath.toString))
      val lock   = read[LockFile](Files.readString(lockPath))
      val tools  = lock.tools.map(tool => tool.name -> tool).toMap

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.exists(_.contains("wrote lock file")))
      assert(lock.schemaVersion == LockFile.schemaVersion)
      assert(lock.profileName == "lock-profile")
      assert(lock.manifestFingerprint.nonEmpty)
      assert(lock.tools.map(_.name.value) == Vector("alpha", "beta", "gamma"))
      assert(tools(toolName("alpha")).resolvedVersion.contains("1.0.0"))
      assert(tools(toolName("alpha")).versionProvenance.isEmpty)
      assert(
        tools(toolName("alpha")).downloadProvenance.finalUrl ==
          "https://example.invalid/alpha-1.0.0"
      )
      assert(tools(toolName("alpha")).sizeBytes.contains(11L))
      assert(tools(toolName("alpha")).checksum.contains(LockFileChecksum("sha256", "a" * 64)))
      assert(!tools(toolName("alpha")).dynamicSource)
      assert(tools(toolName("beta")).resolvedVersion.contains("2.0.0"))
      assert(tools(toolName("beta")).versionProvenance.exists(_.finalUrl ==
        "https://cdn.example.invalid/beta-version"))
      assert(
        tools(toolName("beta")).downloadProvenance.finalUrl ==
          "https://cdn.example.invalid/beta-2.0.0"
      )
      assert(tools(toolName("beta")).sizeBytes.contains(22L))
      assert(!tools(toolName("beta")).dynamicSource)
      assert(tools(toolName("gamma")).resolvedVersion.isEmpty)
      assert(tools(toolName("gamma")).versionProvenance.isEmpty)
      assert(tools(toolName("gamma")).sizeBytes.isEmpty)
      assert(tools(toolName("gamma")).checksum.exists(_.value == "c" * 64))
      assert(tools(toolName("gamma")).dynamicSource)
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))
      assert(!Files.exists(tempRoot.resolve("apps")))

    test("lock --only replaces its tools' entries and keeps the rest of a compatible lock"):
      val tempRoot = tempDirectory("core-lock-merge")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      val existing = currentLockFile(config, Some(33L))
      writeLock(
        lockPath,
        existing.copy(tools = existing.tools.map: tool =>
          if tool.name.value == "alpha" then tool.copy(sizeBytes = Some(999L)) else tool)
      )

      val result = lockedApplyService(tempRoot, None).lock(
        applyOptions(config).copy(selection = ToolSelection(Vector("alpha"), Vector.empty)),
        LockOptions(lockPath.toString)
      )
      val lock  = read[LockFile](Files.readString(lockPath))
      val sizes = lock.tools.map(tool => tool.name.value -> tool.sizeBytes)

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.contains("tools: 3"))
      assert(result.lines.contains("kept from existing lock file: 2"))
      assert(sizes == Vector("alpha" -> Some(11L), "beta" -> Some(22L), "gamma" -> Some(33L)))
      assert(lock.manifestFingerprint == existing.manifestFingerprint)

    test("lock --only over a lock for another manifest writes only this run's tools"):
      val tempRoot = tempDirectory("core-lock-no-merge")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      writeLock(lockPath, currentLockFile(config, Some(33L)).copy(manifestFingerprint = "other"))

      val result = lockedApplyService(tempRoot, None).lock(
        applyOptions(config).copy(selection = ToolSelection(Vector("alpha"), Vector.empty)),
        LockOptions(lockPath.toString)
      )
      val lock = read[LockFile](Files.readString(lockPath))

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.contains("kept from existing lock file: 0"))
      assert(lock.tools.map(_.name.value) == Vector("alpha"))

    test("lock building stops metadata requests after the first failure"):
      val tempRoot = tempDirectory("core-lock-short-circuit")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("failed.lock.json")
      val metadata = RecordingBinaryMetadataClient: url =>
        if url.endsWith("alpha-1.0.0") then Left(BinaryMetadataError(url, "metadata unavailable"))
        else
          Right(BinaryMetadata(
            Some(1L),
            UrlProvenance.direct(url),
            Some(Sha256Digest.trusted("a" * 64))
          ))
      val service = testResolvingService(
        LockHttpTextClient("2.0.0", betaVersionProvenance),
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("lock must not download"),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        metadata,
        LockFileStore.nio
      )

      val result = service.lock(applyOptions(config), LockOptions(lockPath.toString))

      assert(result.status == InstallerRunStatus.Failed)
      assert(metadata.urls == Vector("https://example.invalid/alpha-1.0.0"))
      assert(!Files.exists(lockPath))

    test("discovered checksum succeeds and is visible in plan versions and lock output"):
      val tempRoot        = tempDirectory("core-checksum-discovered")
      val artifactBytes   = "alpha-binary".getBytes(StandardCharsets.UTF_8)
      val artifactHash    = sha256(artifactBytes)
      val checksumFileUrl = "https://example.invalid/releases/1.0.0/SHA256SUMS"
      val config          = writeConfig(tempRoot, checksumDiscoveryYaml(tempRoot, checksumFileUrl))
      val lockPath        = tempRoot.resolve("checksum.lock.json")
      val service         = testResolvingService(
        RoutingHttpTextClient(Map(
          checksumFileUrl -> Right(HttpTextResponse(
            s"$artifactHash  alpha-1.0.0.tar.gz\n",
            UrlProvenance.direct(checksumFileUrl)
          ))
        )),
        DirectBinaryInstaller(
          RoutingBinaryDownloadClient(Map(
            "https://example.invalid/releases/1.0.0/alpha-1.0.0.tar.gz" -> Right(artifactBytes)
          )),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        RoutingBinaryMetadataClient(Map(
          "https://example.invalid/releases/1.0.0/alpha-1.0.0.tar.gz" -> BinaryMetadata(
            Some(artifactBytes.length.toLong),
            UrlProvenance.direct("https://example.invalid/releases/1.0.0/alpha-1.0.0.tar.gz"),
            Some(Sha256Digest.trusted(artifactHash))
          )
        )),
        LockFileStore.nio
      )

      val planResult     = service.plan(applyOptions(config))
      val versionsResult = service.versions(applyOptions(config))
      val applyResult    = service.apply(applyOptions(config))
      val lockResult     = service.lock(applyOptions(config), LockOptions(lockPath.toString))
      val lock           = read[LockFile](Files.readString(lockPath))

      assert(planResult.status == InstallerRunStatus.Succeeded)
      assert(planResult.lines.exists(_.contains(s"checksum: sha256 $artifactHash (discovered")))
      assert(planResult.lines.exists(_.contains(checksumFileUrl)))
      assert(versionsResult.status == InstallerRunStatus.Succeeded)
      // alpha's download is not a GitHub release URL, so its newer-version status is unchecked.
      assert(versionSummaryRowExists(versionsResult.lines, "alpha", "1.0.0", "?"))
      assert(!versionsResult.lines.exists(_.contains("checksums:")))
      assert(applyResult.status == InstallerRunStatus.Succeeded)
      assert(Files.readString(tempRoot.resolve("apps/alpha/bin/alpha")) == "alpha-binary")
      assert(lockResult.status == InstallerRunStatus.Succeeded)
      assert(lockResult.lines.exists(_.contains(
        "checksums: configured 0, discovered 1, inspected 0, missing 0"
      )))
      // Matching the case binds url and file together, so the three facts cannot disagree the way
      // a string tag plus two independently-nullable fields could.
      assert(lock.tools.head.checksum.map(_.source).exists:
        case LockedChecksumSource.Discovered(url, file, _) => url == checksumFileUrl &&
          file == "alpha-1.0.0.tar.gz"
        case _ => false)

    test("ambiguous discovered checksum fails resolution with a colliding-path diagnostic"):
      val tempRoot        = tempDirectory("core-checksum-ambiguous")
      val checksumFileUrl = "https://example.invalid/releases/1.0.0/SHA256SUMS"
      val config          = writeConfig(tempRoot, checksumDiscoveryYaml(tempRoot, checksumFileUrl))
      val service         = testResolvingService(
        httpTextClient = RoutingHttpTextClient(Map(
          checksumFileUrl -> Right(HttpTextResponse(
            s"${"a" * 64}  linux/alpha-1.0.0.tar.gz\n${"b" * 64}  darwin/alpha-1.0.0.tar.gz\n",
            UrlProvenance.direct(checksumFileUrl)
          ))
        ))
      )

      val result = service.plan(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains(
        "checksum discovery found multiple sha256sum entries matching 'alpha-1.0.0.tar.gz'"
      )))
      assert(result.lines.exists(line =>
        line.contains("linux/alpha-1.0.0.tar.gz") && line.contains("darwin/alpha-1.0.0.tar.gz")
      ))

    test("missing checksum file fails resolution with a typed diagnostic"):
      val tempRoot        = tempDirectory("core-checksum-missing-file")
      val checksumFileUrl = "https://example.invalid/releases/1.0.0/SHA256SUMS"
      val config          = writeConfig(tempRoot, checksumDiscoveryYaml(tempRoot, checksumFileUrl))
      val service         = testResolvingService(
        httpTextClient = RoutingHttpTextClient(Map(
          checksumFileUrl -> Left(HttpTextError(checksumFileUrl, "HTTP 404"))
        ))
      )

      val result = service.plan(applyOptions(config))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("checksum discovery failed: HTTP 404")))
      assert(result.lines.exists(_.contains("spec.plan[0].spec.download.checksum.discover.url")))

    test("mismatched discovered checksum fails before replacement"):
      val tempRoot        = tempDirectory("core-checksum-discovered-mismatch")
      val checksumFileUrl = "https://example.invalid/releases/1.0.0/SHA256SUMS"
      val config          = writeConfig(tempRoot, checksumDiscoveryYaml(tempRoot, checksumFileUrl))
      val existingFile    = tempRoot.resolve("apps/alpha/bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val service = testResolvingService(
        httpTextClient = RoutingHttpTextClient(Map(
          checksumFileUrl -> Right(HttpTextResponse(
            s"${"0" * 64}  alpha-1.0.0.tar.gz\n",
            UrlProvenance.direct(checksumFileUrl)
          ))
        )),
        installer = DirectBinaryInstaller(
          RoutingBinaryDownloadClient(Map(
            "https://example.invalid/releases/1.0.0/alpha-1.0.0.tar.gz" ->
              Right("replacement".getBytes(StandardCharsets.UTF_8))
          )),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      val result = service.apply(applyOptions(config))
      val output = result.lines.mkString("\n")

      assert(result.status == InstallerRunStatus.Failed)
      assert(output.contains("checksum: sha256 expected"))
      assert(output.contains("checksum source: discovered"))
      assert(output.contains(checksumFileUrl))
      assert(Files.readString(existingFile) == "existing")

    test("locked plan validates lock and renders locked provenance without writes"):
      val tempRoot = tempDirectory("core-locked-plan")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      writeLock(lockPath, currentLockFile(config, dynamicSize = Some(33L)))
      val service = lockedApplyService(
        tempRoot,
        dynamicSize = Some(33L),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("locked plan must not download"),
          InstallFileSystem.nio
        )
      )

      val result = service.plan(
        applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )

      assert(result.status == InstallerRunStatus.Succeeded)
      assert(result.lines.exists(_.startsWith("lock file: ")))
      assert(result.lines.exists(_.contains("(validated)")))
      assert(result.lines.exists(
        _.contains("locked download final url: https://cdn.example.invalid/beta-2.0.0")
      ))
      assert(result.lines.exists(
        _.contains("locked version final url: https://cdn.example.invalid/beta-version")
      ))
      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test("locked apply rejects a concrete version marked dynamic before side effects"):
      val tempRoot = tempDirectory("core-locked-concrete-dynamic")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      val current  = currentLockFile(config, dynamicSize = Some(33L))
      writeLock(
        lockPath,
        current.copy(tools = current.tools.map:
          case tool if tool.name.value == "alpha" => tool.copy(dynamicSource = true)
          case tool                               => tool)
      )
      val delegate = lockMetadataClient(Some(33L))
      val metadata = RecordingBinaryMetadataClient(delegate.metadata)
      val service  = testResolvingService(
        LockHttpTextClient("2.0.0", betaVersionProvenance),
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("locked apply must not download"),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        metadata,
        LockFileStore.nio
      )

      val result = service.apply(applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      ))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("unexpected concrete version fields")))
      assert(metadata.urls.isEmpty)
      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test("locked apply rejects dynamic version concrete fields before side effects"):
      val tempRoot = tempDirectory("core-locked-dynamic-fields")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      val current  = currentLockFile(config, dynamicSize = Some(33L))
      writeLock(
        lockPath,
        current.copy(tools = current.tools.map:
          case tool if tool.name.value == "gamma" => tool.copy(resolvedVersion = Some("latest"))
          case tool                               => tool)
      )
      val delegate = lockMetadataClient(Some(33L))
      val metadata = RecordingBinaryMetadataClient(delegate.metadata)
      val service  = testResolvingService(
        LockHttpTextClient("2.0.0", betaVersionProvenance),
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("locked apply must not download"),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        metadata,
        LockFileStore.nio
      )

      val result = service.apply(applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      ))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("unexpected concrete version fields")))
      assert(metadata.urls.isEmpty)
      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test("locked apply rejects stale manifest fingerprint before install"):
      val tempRoot  = tempDirectory("core-locked-stale")
      val config    = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath  = tempRoot.resolve("binstaller.lock.json")
      val staleLock = currentLockFile(config, dynamicSize = Some(33L)).copy(
        manifestFingerprint = "stale-fingerprint"
      )
      writeLock(lockPath, staleLock)
      val service = lockedApplyService(tempRoot, dynamicSize = Some(33L))

      val result = service.apply(
        applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("manifest fingerprint changed")))
      assert(!Files.exists(tempRoot.resolve("apps/alpha")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test("locked apply rejects a malformed locked checksum even when the manifest pins one"):
      // The format check used to run only for tools with no manifest checksum, so a corrupt digest
      // on a pinned tool fell through to a comparison against an unvalidated string.
      val tempRoot  = tempDirectory("core-locked-bad-digest")
      val config    = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath  = tempRoot.resolve("binstaller.lock.json")
      val current   = currentLockFile(config, dynamicSize = Some(33L))
      val corrupted = current.copy(tools = current.tools.map: tool =>
        if tool.name.value == "alpha" then
          tool.copy(checksum = tool.checksum.map(_.copy(value = "not-a-valid-sha256")))
        else tool)
      writeLock(lockPath, corrupted)
      val service = lockedApplyService(tempRoot, dynamicSize = Some(33L))

      val result = service.apply(
        applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("invalid locked checksum")))
      assert(!Files.exists(tempRoot.resolve("apps/alpha")))

    test("locked apply rejects download provenance drift before install"):
      val tempRoot  = tempDirectory("core-locked-url-drift")
      val config    = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath  = tempRoot.resolve("binstaller.lock.json")
      val staleBeta = currentLockFile(config, dynamicSize = Some(33L)).tools.map:
        case tool if tool.name.value == "beta" =>
          tool.copy(downloadProvenance =
            UrlProvenance(
              "https://example.invalid/beta-2.0.0",
              "https://old-cdn.example.invalid/beta-2.0.0",
              Vector(UrlRedirectHop(
                "https://example.invalid/beta-2.0.0",
                "https://old-cdn.example.invalid/beta-2.0.0",
                301
              ))
            )
          )
        case tool => tool
      writeLock(lockPath, currentLockFile(config, dynamicSize = Some(33L)).copy(tools = staleBeta))
      val service = lockedApplyService(tempRoot, dynamicSize = Some(33L))

      val result = service.apply(
        applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("download provenance changed")))
      assert(!Files.exists(tempRoot.resolve("apps/beta")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test("locked plan accepts a redirect target whose signed query changed"):
      val tempRoot   = tempDirectory("core-locked-signed-url")
      val config     = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath   = tempRoot.resolve("binstaller.lock.json")
      val lockedBeta = currentLockFile(config, dynamicSize = Some(33L)).tools.map:
        case tool if tool.name.value == "beta" =>
          tool.copy(downloadProvenance = signedBetaDownloadProvenance("old"))
        case tool => tool
      writeLock(lockPath, currentLockFile(config, dynamicSize = Some(33L)).copy(tools = lockedBeta))
      val delegate = lockMetadataClient(Some(33L))
      val resigned = RecordingBinaryMetadataClient: url =>
        delegate.metadata(url).map: metadata =>
          if url == betaDownloadProvenance.initialUrl then
            metadata.copy(provenance = signedBetaDownloadProvenance("new"))
          else metadata
      val service = testResolvingService(
        LockHttpTextClient("2.0.0", betaVersionProvenance),
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("locked plan must not download"),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        resigned,
        LockFileStore.nio
      )

      val result = service.plan(
        applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )

      assert(result.status == InstallerRunStatus.Succeeded)

    test("locked apply rejects missing dynamic lock data"):
      val tempRoot = tempDirectory("core-locked-dynamic-missing")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      writeLock(lockPath, currentLockFile(config, dynamicSize = None))
      val service = lockedApplyService(tempRoot, dynamicSize = Some(33L))
      val options = applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      )

      val planResult  = service.plan(options)
      val applyResult = service.apply(options)

      assert(planResult.status == InstallerRunStatus.Failed)
      assert(planResult.lines.exists(_.contains("no locked sha256 digest")))
      assert(applyResult.status == InstallerRunStatus.Failed)
      assert(applyResult.lines.exists(_.contains("no locked sha256 digest")))
      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test("locked apply rejects missing lock before install"):
      val tempRoot   = tempDirectory("core-locked-missing")
      val installDir = tempRoot.resolve("alpha")
      val config     = writeConfig(tempRoot, directBinaryYaml(installDir))
      val lockPath   = tempRoot.resolve("missing.lock.json")
      val service    = statefulService(tempRoot, RoutingBinaryDownloadClient.success)

      val result = service.apply(
        applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("is missing")))
      assert(!Files.exists(installDir))

    test("nested unknown lock checksum source is classified as a decode failure"):
      val tempRoot = tempDirectory("core-lock-decode")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("corrupt.lock.json")
      val encoded  = write(currentLockFile(config, dynamicSize = Some(33L)), indent = 2)
      val corrupt  = encoded.replace("\"configured\"", "\"unknown-checksum-source\"")
      assert(corrupt != encoded)
      Files.writeString(lockPath, corrupt)

      LockFileStore.nio.load(lockPath) match
        case Left(LockFileError.DecodeFailed(_, message)) =>
          assert(message.contains("unknown-checksum-source"))
        case other => abort(s"expected lock decode failure, got $other")

    test("locked apply verifies digest against bytes from the installation GET"):
      val tempRoot     = tempDirectory("core-locked-get-digest")
      val installDir   = tempRoot.resolve("alpha")
      val config       = writeConfig(tempRoot, directBinaryYaml(installDir))
      val lockPath     = tempRoot.resolve("binstaller.lock.json")
      val expected     = "expected".getBytes(StandardCharsets.UTF_8)
      val changed      = "changed!".getBytes(StandardCharsets.UTF_8)
      val expectedHash = sha256(expected)
      val profile      = ConfigModule.load(config) match
        case Right(value) => value
        case Left(error)  => abort(s"expected valid config, got $error")
      val url = "https://example.invalid/alpha"
      writeLock(
        lockPath,
        LockFile(
          LockFile.schemaVersion,
          profile.metadata.name,
          ManifestFingerprint.profile(profile),
          Vector(LockFileTool(
            toolName("alpha"),
            Some("1.0.0"),
            None,
            UrlProvenance.direct(url),
            Some(expected.length.toLong),
            Some(LockFileChecksum.inspected("sha256", expectedHash)),
            false
          ))
        )
      )
      val service = testResolvingService(
        FakeHttpTextClient(""),
        DirectBinaryInstaller(
          RoutingBinaryDownloadClient(Map(url -> Right(changed))),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        RoutingBinaryMetadataClient(Map(url -> BinaryMetadata(
          Some(expected.length.toLong),
          UrlProvenance.direct(url),
          Some(Sha256Digest.trusted(expectedHash))
        ))),
        LockFileStore.nio
      )

      val result = service.apply(applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      ))

      assert(result.status == InstallerRunStatus.Failed)
      assert(result.lines.exists(_.contains("checksum: sha256 expected")))
      assert(!Files.exists(installDir))

    test("checksum mismatch diagnostics redact discovered checksum source"):
      val tempRoot = tempDirectory("core-checksum-redact")
      val appsDir  = tempRoot.resolve("apps")
      val secret   = "secret-token-value"
      val plan     = ResolvedPlan(
        ResolvedPolicy.restricted(appsDir.toString),
        Vector(directTool(appsDir.resolve("alpha")).copy(download =
          ResolvedDownload(
            url = "https://example.invalid/alpha",
            filename = "alpha",
            checksum = Some(ResolvedChecksum(
              ChecksumAlgorithm.Sha256,
              digest("0" * 64),
              ResolvedChecksumSource.Discovered(
                s"https://example.invalid/$secret/SHA256SUMS",
                "alpha",
                UrlProvenance.direct(s"https://example.invalid/$secret/SHA256SUMS")
              )
            )),
            archive = None
          )
        )),
        SensitiveValueRedactions(Vector(secret))
      )
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success("replacement".getBytes(StandardCharsets.UTF_8)),
        RecordingInstallFileSystem(stagedFiles = Vector("bin/alpha"), createTempDir = tempDirectory)
      )

      val result = installer.installPlan(plan)
      val output = result.lines.mkString("\n")

      assert(result.status == InstallerRunStatus.Failed)
      assert(output.contains(
        "checksum source: discovered from https://example.invalid/<redacted>/SHA256SUMS"
      ))
      assert(!output.contains(secret))

    test("VersionOrdering handles >32-bit segments and SemVer prerelease numeric rules"):
      assert(VersionOrdering.compare("1.0.202501011234", "1.0.202501011235") == VersionOrder.Less)
      assert(VersionOrdering.compare("1.0.202501011235", "1.0.202501011234") ==
        VersionOrder.Greater)
      assert(
        VersionOrdering.compare("1.0.0-20250101123456", "1.0.0-2") == VersionOrder.Greater
      )
      // "-1" is non-numeric per SemVer 2.0.0 and therefore has higher precedence than numeric "1".
      assert(VersionOrdering.compare("1.0.0--1", "1.0.0-1") == VersionOrder.Greater)
      assert(VersionOrdering.compare("1.0.0-1", "1.0.0--1") == VersionOrder.Less)

    test("GitHubRepo.fromReleaseDownloadUrl handles mixed case and rejects encoded injection"):
      assert(
        GitHubRepo.fromReleaseDownloadUrl(
          "https://GitHub.com/jj-vcs/jj/releases/download/v0.40.0/jj.tar.gz"
        ) == Some(GitHubRepo("jj-vcs", "jj"))
      )
      assert(
        GitHubRepo.fromReleaseDownloadUrl(
          "https://github.com/org/repo%3Ffoo=bar/releases/download/v1/x"
        ).isEmpty
      )
      assert(
        GitHubRepo.fromReleaseDownloadUrl(
          "https://github.com/org/repo%23frag/releases/download/v1/x"
        ).isEmpty
      )
      assert(
        GitHubRepo.fromReleaseDownloadUrl(
          "https://github.com/org/../releases/download/v1/x"
        ).isEmpty
      )

    test("versions table layout uses redacted values and lock report scrubs output"):
      val tempRoot = tempDirectory("core-versions-lock-redaction")
      val secret   = "very-long-secret-token-value-1234567890"
      val config   = writeConfig(
        tempRoot,
        s"""
           |apiVersion: binstaller.io/v1alpha1
           |kind: BinaryDistributionProfile
           |metadata:
           |  name: redact-test
           |spec:
           |  policy:
           |    appsDir: "$tempRoot/apps"
           |  vars: {}
           |  versions:
           |    alpha: "1.0.0-$secret"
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
           |""".stripMargin
      )
      val options = ResolutionOptions(
        Map("API_TOKEN" -> secret),
        HostPlatform("linux", "x86_64")
      )
      val lockPath = tempRoot.resolve(s"out-$secret.lock.json")
      val service  = testResolvingService(
        FakeHttpTextClient(""),
        DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("unused"),
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        RoutingBinaryMetadataClient(Map(
          "https://example.invalid/alpha" -> BinaryMetadata(
            Some(5L),
            UrlProvenance.direct("https://example.invalid/alpha"),
            Some(Sha256Digest.trusted("a" * 64))
          )
        )),
        LockFileStore.nio,
        resolutionOptions = options
      )

      val versionsResult = service.versions(applyOptions(config))
      assert(versionsResult.status == InstallerRunStatus.Succeeded)
      val headerLine =
        versionsResult.lines.find(_.startsWith("package")).getOrElse(abort("no header"))
      val alphaLine = versionsResult.lines.find(_.startsWith("alpha")).getOrElse(abort("no row"))
      assert(!versionsResult.lines.mkString("\n").contains(secret))
      // Column alignment matches "<redacted>" length (16 chars for "1.0.0-<redacted>"), not secret length.
      assert(headerLine.indexOf("newer version") == alphaLine.indexOf("?"))

      val lockResult = service.lock(applyOptions(config), LockOptions(lockPath.toString))
      assert(lockResult.status == InstallerRunStatus.Succeeded)
      assert(!lockResult.lines.mkString("\n").contains(secret))
      assert(lockResult.lines.exists(_.contains("<redacted>")))

    test("VersionOrdering rejects empty prerelease segments and stays reflexive"):
      assert(VersionOrdering.compare("1.0.0-a..1", "1.0.0-a..1") == VersionOrder.Unknown)
      assert(VersionOrdering.compare("1.0.0-.a", "1.0.0-.a") == VersionOrder.Unknown)
      assert(VersionOrdering.compare("1.0.0-alpha.", "1.0.0-alpha.") == VersionOrder.Unknown)
      assert(VersionOrdering.compare("1.0.0--1", "1.0.0--1") == VersionOrder.Equal)
      assert(VersionOrdering.compare("1.0.0-alpha.1", "1.0.0-alpha.1") == VersionOrder.Equal)
      assert(VersionOrdering.compare("1.0.0-alpha", "1.0.0-alpha.1") == VersionOrder.Less)
      assert(VersionOrdering.compare("1.0.0-alpha.1", "1.0.0-alpha") == VersionOrder.Greater)

    test(
      "UrlProvenance.withoutRedirectQueries preserves direct query URLs and LockFileBuilder strips signed redirect queries"
    ):
      val directWithQuery = UrlProvenance.direct("https://example.invalid/tool?channel=stable&v=1")
      assert(directWithQuery.withoutRedirectQueries == directWithQuery)
      assert(!directWithQuery.withoutRedirectQueries.redirected)

      val signedRedirect = UrlProvenance(
        initialUrl = "https://example.invalid/release?channel=stable",
        finalUrl =
          "https://objects.example.invalid/bin?X-Amz-Signature=secret-sig&X-Amz-Security-Token=tok",
        redirects = Vector(
          UrlRedirectHop(
            "https://example.invalid/release?channel=stable",
            "https://mid.example.invalid/hop?sig=mid-sig",
            302
          ),
          UrlRedirectHop(
            "https://mid.example.invalid/hop?sig=mid-sig",
            "https://objects.example.invalid/bin?X-Amz-Signature=secret-sig&X-Amz-Security-Token=tok",
            302
          )
        )
      )
      val stripped = signedRedirect.withoutRedirectQueries
      assert(stripped.initialUrl == "https://example.invalid/release?channel=stable")
      assert(stripped.finalUrl == "https://objects.example.invalid/bin")
      assert(stripped.redirects == Vector(
        UrlRedirectHop(
          "https://example.invalid/release?channel=stable",
          "https://mid.example.invalid/hop",
          302
        ),
        UrlRedirectHop(
          "https://mid.example.invalid/hop",
          "https://objects.example.invalid/bin",
          302
        )
      ))

      val tempRoot       = tempDirectory("core-lock-strips-signed")
      val config         = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath       = tempRoot.resolve("stripped.lock.json")
      val delegate       = lockMetadataClient(Some(33L))
      val signedMetadata = RecordingBinaryMetadataClient: url =>
        delegate.metadata(url).map: metadata =>
          if url == betaDownloadProvenance.initialUrl then
            metadata.copy(provenance = signedBetaDownloadProvenance("ephemeral-token"))
          else metadata
      val service = testResolvingService(
        LockHttpTextClient("2.0.0", betaVersionProvenance),
        DirectBinaryInstaller(FakeBinaryDownloadClient.failure("unused"), InstallFileSystem.nio),
        ApplyStateStore.nio(tempRoot),
        signedMetadata,
        LockFileStore.nio
      )
      val lockRes = service.lock(applyOptions(config), LockOptions(lockPath.toString))
      assert(lockRes.status == InstallerRunStatus.Succeeded)
      val rawLock = Files.readString(lockPath)
      assert(!rawLock.contains("ephemeral-token"))
      assert(!rawLock.contains("X-Amz-Signature"))

    test("VersionOrdering compares remaining prerelease identifiers after numerically equal ones"):
      assert(VersionOrdering.compare("1.0.0-01.2", "1.0.0-1.3") == VersionOrder.Less)
      assert(VersionOrdering.compare("1.0.0-01.3", "1.0.0-1.2") == VersionOrder.Greater)
      assert(VersionOrdering.compare("1.0.0-01.2", "1.0.0-1") == VersionOrder.Greater)
      assert(VersionOrdering.compare("1.0.0-1", "1.0.0-01.2") == VersionOrder.Less)
      assert(VersionOrdering.compare("1.0.0-01", "1.0.0-1") == VersionOrder.Equal)

    test(
      "VersionOrdering zero-regex parser handles v/V prefixes, build metadata, and malformed inputs"
    ):
      assert(VersionOrdering.compare("V1.2.3+build-1", "v1.2.3+build.2") == VersionOrder.Equal)
      assert(VersionOrdering.compare("1.2.3+build-1", "1.2.3-rc.1+build.1") == VersionOrder.Greater)
      assert(VersionOrdering.compare("1.2", "1.2.0") == VersionOrder.Equal)
      assert(VersionOrdering.compare("1.2.3-alpha-1.beta-2+001", "1.2.3-alpha-1.beta-2") ==
        VersionOrder.Equal)

      val malformed = Vector(
        null,
        "",
        "v",
        "V",
        "vv1.0.0",
        "1.",
        ".1",
        "1..2",
        "1.0.0-",
        "1.0.0+",
        "1.0.0+a..b",
        "1.0.0+.a",
        "1.0.0+a.",
        "1.0.0+a+b",
        "1.0.0+bad!",
        "1.0.0-bad!",
        "1.0.0\n"
      )
      malformed.foreach: bad =>
        assert(VersionOrdering.compare(bad, "1.0.0") == VersionOrder.Unknown)
        assert(VersionOrdering.compare("1.0.0", bad) == VersionOrder.Unknown)

    test(
      "Sha256SumChecksumFile deduplicates identical basename lines, skips blank filenames, distinguishes exact conflicts, and caps ambiguity lists"
    ):
      val shaA = "a" * 64
      val shaB = "b" * 64
      // 1) Duplicate identical lines resolve to Found for both exact and basename lookup.
      val dupLines = s"$shaA  ./tool.tar.gz\n$shaA  ./tool.tar.gz\n"
      val dupIdx   = Sha256SumChecksumFile.index(dupLines)
      assert(dupIdx.find("./tool.tar.gz") == Sha256SumChecksumFile.Lookup.Found(digest(shaA)))
      assert(dupIdx.find("tool.tar.gz") == Sha256SumChecksumFile.Lookup.Found(digest(shaA)))

      // 2) Digest-only lines followed by whitespace or '*' do not index empty filename "".
      val blankIdx = Sha256SumChecksumFile.index(s"$shaA   \n$shaB  *\n$shaA  ok.bin\n")
      assert(blankIdx.find("") == Sha256SumChecksumFile.Lookup.NotFound)
      assert(blankIdx.find("ok.bin") == Sha256SumChecksumFile.Lookup.Found(digest(shaA)))

      // 3) Conflicting digests for the same path return Conflicting, not misleading Ambiguous.
      val conflictIdx = Sha256SumChecksumFile.index(s"$shaA  ./tool.tar.gz\n$shaB  ./tool.tar.gz\n")
      assert(conflictIdx.find("./tool.tar.gz") ==
        Sha256SumChecksumFile.Lookup.Conflicting("./tool.tar.gz"))
      assert(conflictIdx.find("tool.tar.gz") ==
        Sha256SumChecksumFile.Lookup.Conflicting("./tool.tar.gz"))

      // 4) RemoteArtifactResolver renders Conflicting without "set checksum.discover.file" and caps >5 ambiguous paths.
      val manyPaths = (1 to 7).map(i => s"$shaA  dir$i/tool.tar.gz").mkString("\n")
      val resolver  = RemoteArtifactResolver(new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          val body =
            if url.endsWith("/CONFLICT") then s"$shaA  tool.tar.gz\n$shaB  tool.tar.gz\n"
            else manyPaths
          Right(HttpTextResponse(body, UrlProvenance.direct(url))))
      val ctx          = TemplateContext(Map.empty, ResolvedVersion.Concrete("1.0.0"))
      val conflictSpec = binstaller.config.ChecksumSpec.discovery(
        ChecksumAlgorithm.Sha256,
        binstaller.config.ChecksumDiscoverySpec(
          binstaller.config.ChecksumDiscoveryKind.Sha256Sum,
          "https://example.invalid/CONFLICT",
          Some("tool.tar.gz")
        )
      )
      val conflictRes = resolver.resolveDiscoveredChecksum(
        conflictSpec.algorithm,
        conflictSpec.discover.get,
        "spec.plan[0].spec.download",
        ctx,
        ResolvedValue.valid("tool.tar.gz")
      )
      assert(conflictRes.errors.exists(_.message.contains("conflicting sha256sum digests")))
      assert(!conflictRes.errors.exists(_.message.contains("set checksum.discover.file")))

      val ambigSpec = binstaller.config.ChecksumSpec.discovery(
        ChecksumAlgorithm.Sha256,
        binstaller.config.ChecksumDiscoverySpec(
          binstaller.config.ChecksumDiscoveryKind.Sha256Sum,
          "https://example.invalid/AMBIG",
          None
        )
      )
      val ambigRes = resolver.resolveDiscoveredChecksum(
        ambigSpec.algorithm,
        ambigSpec.discover.get,
        "spec.plan[0].spec.download",
        ctx,
        ResolvedValue.valid("tool.tar.gz")
      )
      assert(ambigRes.errors.exists(_.message.contains("and 2 more")))
      assert(!ambigRes.errors.exists(_.message.contains("dir6/tool.tar.gz")))

    test(
      "RemoteArtifactResolver keys checksumIndexCache by requested URL even when custom HttpTextClient shares provenance.initialUrl"
    ):
      val shaA   = "a" * 64
      val shaB   = "b" * 64
      val shared = UrlProvenance.direct("https://example.invalid/shared-provenance")
      val client = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          if url == "https://example.invalid/sums-a" then
            Right(HttpTextResponse(s"$shaA  tool.bin\n", shared))
          else Right(HttpTextResponse(s"$shaB  tool.bin\n", shared))
      val resolver              = RemoteArtifactResolver(client)
      val ctx                   = TemplateContext(Map.empty, ResolvedVersion.Concrete("1.0.0"))
      def discover(url: String) =
        val disc = binstaller.config.ChecksumDiscoverySpec(
          binstaller.config.ChecksumDiscoveryKind.Sha256Sum,
          url,
          None
        )
        resolver.resolveDiscoveredChecksum(
          ChecksumAlgorithm.Sha256,
          disc,
          "spec.plan[0].spec.download",
          ctx,
          ResolvedValue.valid("tool.bin")
        )
      assert(discover("https://example.invalid/sums-a").value.map(_.value) == Some(digest(shaA)))
      assert(discover("https://example.invalid/sums-b").value.map(_.value) == Some(digest(shaB)))

    test(
      "LockedApplyValidator rejects malformed or non-sha256 digests and ValidatedLockApply.applyTo overlays validated digests without overwriting manifest checksums"
    ):
      val tempRoot  = tempDirectory("core-lock-validated-apply")
      val alphaSha  = "a" * 64
      val betaSha   = "b" * 64
      val betaCheck = ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digest(betaSha),
        ResolvedChecksumSource.Configured
      )
      val alpha = directTool(tempRoot.resolve("apps/alpha")).copy(
        name = toolName("alpha"),
        download = ResolvedDownload("https://example.invalid/alpha", "alpha", None, None)
      )
      val beta = directTool(tempRoot.resolve("apps/beta")).copy(
        name = toolName("beta"),
        download = ResolvedDownload("https://example.invalid/beta", "beta", Some(betaCheck), None),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val profile = binstaller.config.ConfigModule.loadString(twoToolYaml(tempRoot, "s.json")) match
        case Right(value) => value
        case Left(error)  => abort(s"unexpected config error: $error")
      val fingerprint = ManifestFingerprint.profile(profile)
      val prepared    = PreparedPlan(
        profile = profile,
        profileName = profile.metadata.name,
        manifestFingerprint = fingerprint,
        plan = ResolvedPlan(ResolvedPolicy.restricted(tempRoot.toString), Vector(alpha, beta))
      )
      val lockPath     = tempRoot.resolve("binstaller.lock.json")
      val betaLockTool = LockFileTool(
        name = beta.name,
        resolvedVersion = Some("1.0.0"),
        versionProvenance = None,
        downloadProvenance = UrlProvenance.direct(beta.download.url),
        sizeBytes = Some(5L),
        checksum = Some(LockFileChecksum("sha256", betaSha)),
        dynamicSource = false
      )
      def saveLockForAlpha(checksum: LockFileChecksum): Unit =
        val alphaLockTool = LockFileTool(
          name = alpha.name,
          resolvedVersion = Some("1.0.0"),
          versionProvenance = None,
          downloadProvenance = UrlProvenance.direct(alpha.download.url),
          sizeBytes = Some(5L),
          checksum = Some(checksum),
          dynamicSource = false
        )
        val lockFile = LockFile(
          schemaVersion = LockFile.schemaVersion,
          profileName = profile.metadata.name,
          manifestFingerprint = fingerprint,
          tools = Vector(alphaLockTool, betaLockTool)
        )
        assert(LockFileStore.nio.save(lockPath, lockFile).isRight)

      var metadataCalls                        = 0
      val metadataClient: BinaryMetadataClient = url =>
        metadataCalls += 1
        val sha = if url == alpha.download.url then alphaSha else betaSha
        Right(BinaryMetadata(Some(5L), UrlProvenance.direct(url), Some(digest(sha))))

      saveLockForAlpha(LockFileChecksum("sha256", "not-a-valid-64-hex-digest"))
      val malformedResult =
        LockedApplyValidator.validate(prepared, lockPath, LockFileStore.nio, metadataClient)
      assert(malformedResult.left.exists:
        case LockedApplyError.Incompatible(_, msg) => msg.contains("invalid locked checksum")
        case _                                     => false)
      assert(metadataCalls == 0)

      // Non-sha256 algorithm carrying a 64-hex string must also be rejected locally.
      saveLockForAlpha(LockFileChecksum("sha512", alphaSha))
      val wrongAlgoResult =
        LockedApplyValidator.validate(prepared, lockPath, LockFileStore.nio, metadataClient)
      assert(wrongAlgoResult.left.exists:
        case LockedApplyError.Incompatible(_, msg) => msg.contains("invalid locked checksum")
        case _                                     => false)
      assert(metadataCalls == 0)

      // Valid sha256 digests pass validation; applyTo overlays alpha and keeps beta's manifest source.
      saveLockForAlpha(LockFileChecksum("sha256", alphaSha))
      val validated =
        LockedApplyValidator.validate(prepared, lockPath, LockFileStore.nio, metadataClient) match
          case Right(value) => value
          case Left(error)  => abort(s"unexpected lock validation error: $error")
      val updated = validated.applyTo(prepared)
      assert(
        updated.plan.tools.head.download.checksum == Some(ResolvedChecksum(
          ChecksumAlgorithm.Sha256,
          digest(alphaSha),
          ResolvedChecksumSource.Locked(lockPath.toAbsolutePath.normalize())
        ))
      )
      assert(updated.plan.tools(1).download.checksum == Some(betaCheck))

    test(
      "LockedApplyValidator validates every selected tool locally before invoking metadataClient"
    ):
      val tempRoot = tempDirectory("core-lock-two-stage")
      val alphaDir = tempRoot.resolve("apps/alpha")
      val betaDir  = tempRoot.resolve("apps/beta")
      val alpha    = directTool(alphaDir).copy(
        name = toolName("alpha"),
        download = ResolvedDownload("https://example.invalid/alpha", "alpha", None, None)
      )
      val beta = directTool(betaDir).copy(
        name = toolName("beta"),
        download = ResolvedDownload("https://example.invalid/beta", "beta", None, None),
        executables = Vector(ResolvedExecutable("bin/beta", None))
      )
      val profile = binstaller.config.ConfigModule.loadString(twoToolYaml(tempRoot, "s.json")) match
        case Right(value) => value
        case Left(error)  => abort(s"unexpected config error: $error")
      val fingerprint = ManifestFingerprint.profile(profile)
      val prepared    = PreparedPlan(
        profile = profile,
        profileName = profile.metadata.name,
        manifestFingerprint = fingerprint,
        plan = ResolvedPlan(ResolvedPolicy.restricted(tempRoot.toString), Vector(alpha, beta))
      )
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      val lockFile = LockFile(
        schemaVersion = LockFile.schemaVersion,
        profileName = profile.metadata.name,
        manifestFingerprint = fingerprint,
        tools = Vector(
          LockFileTool(
            name = alpha.name,
            resolvedVersion = Some("1.0.0"),
            versionProvenance = None,
            downloadProvenance = UrlProvenance.direct(alpha.download.url),
            sizeBytes = Some(10L),
            checksum = Some(LockFileChecksum("sha256", "a" * 64)),
            dynamicSource = false
          )
          // beta intentionally omitted to trigger a local mismatch on tool 2
        )
      )
      assert(LockFileStore.nio.save(lockPath, lockFile).isRight)
      var metadataCalls                        = 0
      val metadataClient: BinaryMetadataClient = url =>
        metadataCalls += 1
        Right(BinaryMetadata(Some(10L), UrlProvenance.direct(url), Some(digest("a" * 64))))
      val result =
        LockedApplyValidator.validate(prepared, lockPath, LockFileStore.nio, metadataClient)
      assert(result.left.exists:
        case LockedApplyError.Incompatible(_, msg) =>
          msg.contains("missing lock entry for tool 'beta'")
        case _ => false)
      assert(metadataCalls == 0)

    test(
      "locked apply succeeds end-to-end, skips concrete and lock-pinned dynamic tools via metadata, repairs artifact digest drift, and enforces locked digests under --force-installed"
    ):
      val tempRoot   = tempDirectory("core-locked-apply-e2e")
      val appsDir    = tempRoot.resolve("apps")
      val alphaBytes = "alpha-locked-v1".getBytes(StandardCharsets.UTF_8)
      val gammaBytes = "gamma-dynamic-locked-v1".getBytes(StandardCharsets.UTF_8)
      val alphaSha   = sha256(alphaBytes)
      val gammaSha   = sha256(gammaBytes)
      val alphaUrl   = "https://example.invalid/alpha-1.0.0"
      val gammaUrl   = "https://example.invalid/latest/gamma"
      // Omit stateFile so idempotent skips are proved exclusively through InstalledMetadata.
      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: locked-e2e
                    |spec:
                    |  policy:
                    |    appsDir: "$appsDir"
                    |  vars: {}
                    |  versions:
                    |    alpha: "1.0.0"
                    |    gamma:
                    |      dynamic:
                    |        type: latest-url
                    |        note: latest endpoint
                    |  plan:
                    |    - name: alpha
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: alpha
                    |        installDir: "$appsDir/alpha"
                    |        download:
                    |          url: $alphaUrl
                    |          filename: alpha
                    |          checksum:
                    |            algorithm: sha256
                    |            value: $alphaSha
                    |        executables:
                    |          - path: bin/alpha
                    |    - name: gamma
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: gamma
                    |        installDir: "$appsDir/gamma"
                    |        download:
                    |          url: $gammaUrl
                    |          filename: gamma
                    |        executables:
                    |          - path: bin/gamma
                    |""".stripMargin
      val config   = writeConfig(tempRoot, yaml)
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      val metadata = RoutingBinaryMetadataClient(Map(
        alphaUrl -> BinaryMetadata(
          Some(alphaBytes.length.toLong),
          UrlProvenance.direct(alphaUrl),
          Some(digest(alphaSha))
        ),
        gammaUrl -> BinaryMetadata(
          Some(gammaBytes.length.toLong),
          UrlProvenance.direct(gammaUrl),
          Some(digest(gammaSha))
        )
      ))

      final case class LockedHarness(
          service: BinaryInstallerService,
          downloaded: java.util.concurrent.ConcurrentLinkedQueue[String]
      )

      def makeService(payloads: Map[String, Array[Byte]]): LockedHarness =
        val downloaded = java.util.concurrent.ConcurrentLinkedQueue[String]()
        val client     = new BytesBinaryDownloadClient:
          protected def bytesFor(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadResult] =
            val _ = downloaded.add(url)
            payloads.get(url)
              .toRight(BinaryDownloadError(url, s"unexpected URL $url"))
              .map(bytes => BinaryDownloadResult(bytes, UrlProvenance.direct(url)))
        val service = testResolvingService(
          FakeHttpTextClient(""),
          DirectBinaryInstaller(client, InstallFileSystem.nio),
          ApplyStateStore.nio(tempRoot),
          metadata,
          LockFileStore.nio
        )
        LockedHarness(service, downloaded)

      val lockedOptions = applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      )

      // 0) Create the lock file via `lock`.
      val lockHarness = makeService(Map.empty)
      val lockRes = lockHarness.service.lock(applyOptions(config), LockOptions(lockPath.toString))
      assert(lockRes.status == InstallerRunStatus.Succeeded)
      assert(lockHarness.downloaded.isEmpty)

      // 1) Initial `--locked` apply installs both concrete and dynamic tools and writes metadata.
      val run1 = makeService(Map(alphaUrl -> alphaBytes, gammaUrl -> gammaBytes))
      val res1 = run1.service.apply(lockedOptions)
      assert(res1.status == InstallerRunStatus.Succeeded)
      assert(res1.skippedTools == 0)
      assert(run1.downloaded.size() == 2)
      assert(Files.readString(appsDir.resolve("alpha/bin/alpha")) == "alpha-locked-v1")
      assert(Files.readString(appsDir.resolve("gamma/bin/gamma")) == "gamma-dynamic-locked-v1")
      val alphaMeta = NioInstalledMetadataStore.read(appsDir.resolve("alpha"))
        .getOrElse(abort("expected alpha metadata"))
      val gammaMeta = NioInstalledMetadataStore.read(appsDir.resolve("gamma"))
        .getOrElse(abort("expected gamma metadata"))
      assert(alphaMeta.version == "1.0.0")
      assert(alphaMeta.artifactSha256 == digest(alphaSha))
      assert(gammaMeta.version == "dynamic latest-url")
      assert(gammaMeta.artifactSha256 == digest(gammaSha))

      // 2) Second `--locked` apply skips both concrete and lock-pinned dynamic tools with 0 downloads.
      val run2 = makeService(Map(alphaUrl -> alphaBytes, gammaUrl -> gammaBytes))
      val res2 = run2.service.apply(lockedOptions)
      assert(res2.status == InstallerRunStatus.Succeeded)
      assert(res2.skippedTools == 2)
      assert(run2.downloaded.isEmpty)

      // 3) Rewriting gamma's on-disk artifactSha256 to a different digest forces reinstall of gamma
      //    while alpha remains skipped.
      val driftedArtifactSha = digest("0" * 64)
      Files.writeString(
        appsDir.resolve("gamma").resolve(InstalledMetadata.checksumFileName),
        InstalledMetadata.renderChecksumFile(
          driftedArtifactSha,
          gammaMeta.fileChecksums,
          gammaMeta.installSpecSha256
        )
      )
      val run3 = makeService(Map(alphaUrl -> alphaBytes, gammaUrl -> gammaBytes))
      val res3 = run3.service.apply(lockedOptions)
      assert(res3.status == InstallerRunStatus.Succeeded)
      assert(res3.skippedTools == 1)
      assert(run3.downloaded.size() == 1)
      assert(run3.downloaded.peek() == gammaUrl)
      assert(
        NioInstalledMetadataStore.read(appsDir.resolve("gamma")).map(_.artifactSha256).contains(
          digest(gammaSha)
        )
      )

      // 4) `--locked --force-installed` reinstalls both tools and still enforces locked digests.
      val run4 = makeService(Map(alphaUrl -> alphaBytes, gammaUrl -> gammaBytes))
      val res4 = run4.service.apply(lockedOptions.copy(forceInstalled = ForceInstalled.Enabled))
      assert(res4.status == InstallerRunStatus.Succeeded)
      assert(res4.skippedTools == 0)
      assert(run4.downloaded.size() == 2)

      val tamperedGamma = "tampered-gamma-bytes!!".getBytes(StandardCharsets.UTF_8)
      val run5          = makeService(Map(alphaUrl -> alphaBytes, gammaUrl -> tamperedGamma))
      val res5 = run5.service.apply(lockedOptions.copy(forceInstalled = ForceInstalled.Enabled))
      assert(res5.status == InstallerRunStatus.Failed)
      assert(res5.lines.exists(_.contains("checksum: sha256 expected")))
      assert(run5.downloaded.size() >= 1)
      assert(Files.readString(appsDir.resolve("gamma/bin/gamma")) == "gamma-dynamic-locked-v1")

    test(
      "GitHubReleaseVersions isolates NonFatal throws per repo and short-circuits empty candidates"
    ):
      val emptyPlan       = ResolvedPlan(ResolvedPolicy.restricted("/tmp/apps"), Vector.empty)
      val explodingClient = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          throw new RuntimeException(s"should not be called for $url")
      assert(GitHubReleaseVersions.versionStatusByTool(emptyPlan, explodingClient).isEmpty)

      val alpha = directTool(Path.of("/tmp/apps/alpha")).copy(
        name = toolName("alpha"),
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload(
          "https://github.com/org/alpha/releases/download/v1.0.0/alpha",
          "alpha",
          None,
          None
        )
      )
      val beta = directTool(Path.of("/tmp/apps/beta")).copy(
        name = toolName("beta"),
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload(
          "https://github.com/org/beta/releases/download/v1.0.0/beta",
          "beta",
          None,
          None
        )
      )
      val mixedClient = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          if url.contains("/org/alpha/") then throw new RuntimeException("simulated client throw")
          else Right(HttpTextResponse("""{"tag_name":"v2.0.0"}""", UrlProvenance.direct(url)))
      val statuses = GitHubReleaseVersions.versionStatusByTool(
        ResolvedPlan(ResolvedPolicy.restricted("/tmp/apps"), Vector(alpha, beta)),
        mixedClient
      )
      assert(statuses(toolName("alpha")) == NewerVersionStatus.Unknown)
      assert(statuses(toolName("beta")) == NewerVersionStatus.Available("v2.0.0"))

    test(
      "locked and discovered-checksum stateful apply reinstalls tools lacking on-disk metadata"
    ):
      val tempRoot   = tempDirectory("core-locked-state-metadata-required")
      val appsDir    = tempRoot.resolve("apps")
      val lockPath   = tempRoot.resolve("binstaller.lock.json")
      val stateFile  = "locked-meta.state.json"
      val alphaBytes = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val alphaSha   = sha256(alphaBytes)
      val alphaUrl   = "https://example.invalid/alpha-1.0.0"

      val lockedYaml = s"""apiVersion: binstaller.io/v1alpha1
                          |kind: BinaryDistributionProfile
                          |metadata:
                          |  name: locked-state-meta
                          |spec:
                          |  policy:
                          |    appsDir: "$appsDir"
                          |    stateFile: "$stateFile"
                          |    allowMissingChecksums: true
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
                          |          url: $alphaUrl
                          |          filename: alpha
                          |        executables:
                          |          - path: bin/alpha
                          |""".stripMargin
      val config     = writeConfig(tempRoot, lockedYaml)
      val metaClient = RoutingBinaryMetadataClient(Map(alphaUrl -> BinaryMetadata(
        Some(alphaBytes.length.toLong),
        UrlProvenance.direct(alphaUrl),
        Some(digest(alphaSha))
      )))
      val downloads = java.util.concurrent.atomic.AtomicInteger(0)
      val dlClient  = new BytesBinaryDownloadClient:
        protected def bytesFor(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadResult] =
          val _ = downloads.incrementAndGet()
          Right(BinaryDownloadResult(alphaBytes, UrlProvenance.direct(url)))
      val service = testResolvingService(
        FakeHttpTextClient(""),
        DirectBinaryInstaller(dlClient, InstallFileSystem.nio),
        ApplyStateStore.nio(tempRoot),
        metaClient,
        LockFileStore.nio
      )
      assert(service.lock(applyOptions(config), LockOptions(lockPath.toString)).status ==
        InstallerRunStatus.Succeeded)

      val lockedOpts = applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      )
      assert(service.apply(lockedOpts).status == InstallerRunStatus.Succeeded)
      assert(downloads.get() == 1)

      // Delete on-disk metadata files and tamper the binary while state still says Completed.
      val alphaDir = appsDir.resolve("alpha")
      Files.delete(alphaDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(alphaDir.resolve(InstalledMetadata.checksumFileName))
      Files.writeString(alphaDir.resolve("bin/alpha"), "tampered-legacy-bytes")

      // `--locked --state` MUST fail closed and reinstall instead of skipping unverified files.
      val lockedReapply = service.apply(lockedOpts)
      assert(lockedReapply.status == InstallerRunStatus.Succeeded)
      assert(lockedReapply.skippedTools == 0)
      assert(downloads.get() == 2)
      assert(Files.readString(alphaDir.resolve("bin/alpha")) == "alpha-v1")

      // Discovered-checksum stateful apply must also fail closed when metadata is absent.
      val discDir   = appsDir.resolve("disc")
      val discUrl   = "https://example.invalid/disc-1.0.0"
      val discSum   = "https://example.invalid/SHA256SUMS"
      val discState = "disc-meta.state.json"
      val discYaml  = s"""apiVersion: binstaller.io/v1alpha1
                         |kind: BinaryDistributionProfile
                         |metadata:
                         |  name: disc-state-meta
                         |spec:
                         |  policy:
                         |    appsDir: "$appsDir"
                         |    stateFile: "$discState"
                         |  vars: {}
                         |  versions:
                         |    disc: "1.0.0"
                         |  plan:
                         |    - name: disc
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: disc
                         |        installDir: "$discDir"
                         |        download:
                         |          url: $discUrl
                         |          filename: disc
                         |          checksum:
                         |            algorithm: sha256
                         |            discover:
                         |              type: sha256sum
                         |              url: $discSum
                         |        executables:
                         |          - path: bin/disc
                         |""".stripMargin
      val discConfig = tempRoot.resolve("disc.yaml")
      Files.writeString(discConfig, discYaml)
      val discDownloads = java.util.concurrent.atomic.AtomicInteger(0)
      val discService   = testResolvingService(
        new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Right(HttpTextResponse(s"$alphaSha  disc\n", UrlProvenance.direct(url)))
        ,
        DirectBinaryInstaller(
          new BytesBinaryDownloadClient:
            protected def bytesFor(
                url: String,
                progressObserver: BinaryDownloadProgressObserver
            ): Either[BinaryDownloadError, BinaryDownloadResult] =
              val _ = discDownloads.incrementAndGet()
              Right(BinaryDownloadResult(alphaBytes, UrlProvenance.direct(url)))
          ,
          InstallFileSystem.nio
        ),
        ApplyStateStore.nio(tempRoot),
        metaClient,
        LockFileStore.nio
      )
      assert(discService.apply(applyOptions(discConfig)).status == InstallerRunStatus.Succeeded)
      assert(discDownloads.get() == 1)
      Files.delete(discDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(discDir.resolve(InstalledMetadata.checksumFileName))
      Files.writeString(discDir.resolve("bin/disc"), "tampered-disc")
      val discReapply = discService.apply(applyOptions(discConfig))
      assert(discReapply.status == InstallerRunStatus.Succeeded)
      assert(discReapply.skippedTools == 0)
      assert(discDownloads.get() == 2)
      assert(Files.readString(discDir.resolve("bin/disc")) == "alpha-v1")

    test(
      "redirect provenance is included in http-text, checksum discovery, lock build, and locked apply errors"
    ):
      val tempRoot = tempDirectory("core-redirect-provenance-errors")
      val appsDir  = tempRoot.resolve("apps")
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      val alphaUrl = "https://example.invalid/downloads/alpha.bin"
      val cdnUrl   = "https://cdn.example.invalid/objects/alpha.bin?sig=secret-query"
      val verUrl   = "https://example.invalid/version.txt"
      val verCdn   = "https://cdn.example.invalid/version.txt?token=xyz"
      val sumUrl   = "https://example.invalid/SHA256SUMS"
      val sumCdn   = "https://cdn.example.invalid/SHA256SUMS?token=xyz"
      val verProv  = UrlProvenance(verUrl, verCdn, Vector(UrlRedirectHop(verUrl, verCdn, 302)))
      val sumProv  = UrlProvenance(sumUrl, sumCdn, Vector(UrlRedirectHop(sumUrl, sumCdn, 302)))
      val dlProv   = UrlProvenance(alphaUrl, cdnUrl, Vector(UrlRedirectHop(alphaUrl, cdnUrl, 302)))
      val alphaSha = sha256("alpha-v1".getBytes(StandardCharsets.UTF_8))
      val noopDownload = new BinaryDownloadClient:
        def downloadArtifactWithProvenance(
            url: String,
            progressObserver: BinaryDownloadProgressObserver
        ): Either[BinaryDownloadError, BinaryDownloadArtifact] =
          Left(BinaryDownloadError(url, "unused"))

      // 1) Redirected http-text version resolver failure includes sanitized redirect chain.
      val versionFailYaml = s"""apiVersion: binstaller.io/v1alpha1
                               |kind: BinaryDistributionProfile
                               |metadata:
                               |  name: ver-redirect-err
                               |spec:
                               |  policy:
                               |    appsDir: "$appsDir"
                               |  vars: {}
                               |  versions:
                               |    alpha:
                               |      resolver:
                               |        type: http-text
                               |        url: $verUrl
                               |  plan:
                               |    - name: alpha
                               |      kind: binary-tool
                               |      spec:
                               |        versionRef: alpha
                               |        installDir: "$appsDir/alpha"
                               |        download:
                               |          url: $alphaUrl
                               |          filename: alpha.bin
                               |          checksum:
                               |            algorithm: sha256
                               |            value: $alphaSha
                               |        executables:
                               |          - path: bin/alpha
                               |""".stripMargin
      val verFailService = testResolvingService(
        new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Left(HttpTextError(url, "HTTP 404", Some(verProv)))
        ,
        DirectBinaryInstaller(noopDownload, InstallFileSystem.nio),
        profileSource = ProfileSource.yamlText(versionFailYaml)
      )
      val verPlan = verFailService.plan(PlanRequest(ProfileInput.Yaml(versionFailYaml)))
      val verErr  = verPlan.left.getOrElse(abort("expected version resolution failure"))
      assert(verErr.toString.contains("HTTP 404"))
      assert(verErr.toString.contains("final url: https://cdn.example.invalid/version.txt"))
      assert(!verErr.toString.contains("token=xyz"))

      // 2) Redirected checksum discovery failure includes sanitized redirect chain.
      val sumFailYaml = s"""apiVersion: binstaller.io/v1alpha1
                           |kind: BinaryDistributionProfile
                           |metadata:
                           |  name: sum-redirect-err
                           |spec:
                           |  policy:
                           |    appsDir: "$appsDir"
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
                           |          url: $alphaUrl
                           |          filename: alpha.bin
                           |          checksum:
                           |            algorithm: sha256
                           |            discover:
                           |              type: sha256sum
                           |              url: $sumUrl
                           |        executables:
                           |          - path: bin/alpha
                           |""".stripMargin
      val sumFailService = testResolvingService(
        new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Left(HttpTextError(url, "HTTP 403", Some(sumProv)))
        ,
        DirectBinaryInstaller(noopDownload, InstallFileSystem.nio),
        profileSource = ProfileSource.yamlText(sumFailYaml)
      )
      val sumPlan = sumFailService.plan(PlanRequest(ProfileInput.Yaml(sumFailYaml)))
      val sumErr  = sumPlan.left.getOrElse(abort("expected checksum discovery failure"))
      assert(sumErr.toString.contains("HTTP 403"))
      assert(sumErr.toString.contains("final url: https://cdn.example.invalid/SHA256SUMS"))
      assert(!sumErr.toString.contains("token=xyz"))

      // 3) Redirected BinaryMetadataError includes sanitized redirect chain in both lock and --locked.
      val lockYaml = s"""apiVersion: binstaller.io/v1alpha1
                        |kind: BinaryDistributionProfile
                        |metadata:
                        |  name: meta-redirect-err
                        |spec:
                        |  policy:
                        |    appsDir: "$appsDir"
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
                        |          url: $alphaUrl
                        |          filename: alpha.bin
                        |          checksum:
                        |            algorithm: sha256
                        |            value: $alphaSha
                        |        executables:
                        |          - path: bin/alpha
                        |""".stripMargin
      val configPath = tempRoot.resolve("meta-redirect.yaml")
      Files.writeString(configPath, lockYaml)

      val failingMetaClient = new BinaryMetadataClient:
        def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] =
          Left(BinaryMetadataError(url, "HTTP 503", Some(dlProv)))

      val lockFailService = testResolvingService(
        new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Left(HttpTextError(url, "unused"))
        ,
        DirectBinaryInstaller(noopDownload, InstallFileSystem.nio),
        ApplyStateStore.nio(tempRoot),
        failingMetaClient,
        LockFileStore.nio
      )
      val lockFailRes =
        lockFailService.lock(applyOptions(configPath), LockOptions(lockPath.toString))
      assert(lockFailRes.status == InstallerRunStatus.Failed)
      assert(lockFailRes.lines.exists(line =>
        line.contains("HTTP 503") &&
          line.contains("final url: https://cdn.example.invalid/objects/alpha.bin") &&
          !line.contains("sig=secret-query")
      ))

      // Write a valid lock file first, then verify `--locked` failure surfaces redirect provenance.
      val okMetaClient = new BinaryMetadataClient:
        def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] = Right(
          BinaryMetadata(
            Some(8L),
            UrlProvenance.direct(url),
            Some(digest(alphaSha))
          )
        )
      val lockOkService = testResolvingService(
        new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Left(HttpTextError(url, "unused"))
        ,
        DirectBinaryInstaller(noopDownload, InstallFileSystem.nio),
        ApplyStateStore.nio(tempRoot),
        okMetaClient,
        LockFileStore.nio
      )
      assert(
        lockOkService.lock(applyOptions(configPath), LockOptions(lockPath.toString)).status ==
          InstallerRunStatus.Succeeded
      )
      val lockedFailRes = lockFailService.plan(
        applyOptions(configPath).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
      )
      assert(lockedFailRes.status == InstallerRunStatus.Failed)
      assert(lockedFailRes.lines.exists(line =>
        line.contains("HTTP 503") &&
          line.contains("final url: https://cdn.example.invalid/objects/alpha.bin") &&
          !line.contains("sig=secret-query")
      ))

    test(
      "LockFileStore rejects JSON null for root document, required fields, value types, and array elements"
    ):
      val tempRoot = tempDirectory("core-lock-json-nulls")
      val store    = LockFileStore.nio

      val malformedPayloads = Vector(
        "null",
        """{"schemaVersion":1,"profileName":null,"manifestFingerprint":"fp","tools":[]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":null,"tools":[]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":null}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[null]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":null,"resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":null,"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":null,"sizeBytes":null,"checksum":null,"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":{"algorithm":null,"value":"a","source":{"$type":"configured"}},"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":{"algorithm":"sha256","value":"a","source":null},"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":{"algorithm":"sha256","value":"a","source":{"$type":"discovered","url":null,"file":"f","provenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]}}},"dynamicSource":false}]}"""
      )
      malformedPayloads.zipWithIndex.foreach: (json, idx) =>
        val path = tempRoot.resolve(s"bad-$idx.lock.json")
        Files.writeString(path, json)
        assert(store.load(path) match
          case Left(_: LockFileError.DecodeFailed) => true
          case other => abort(s"expected DecodeFailed for payload $idx ($json), got $other"))

      // Optional fields with explicit JSON null still decode cleanly to None.
      val validOptionalNulls = tempRoot.resolve("valid-opt-nulls.lock.json")
      Files.writeString(
        validOptionalNulls,
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":null,"dynamicSource":false}]}"""
      )
      assert(store.load(validOptionalNulls) == Right(LockFile(
        schemaVersion = 1,
        profileName = "p",
        manifestFingerprint = "fp",
        tools = Vector(LockFileTool(
          name = toolName("alpha"),
          resolvedVersion = None,
          versionProvenance = None,
          downloadProvenance = UrlProvenance.direct("https://a"),
          sizeBytes = None,
          checksum = None,
          dynamicSource = false
        ))
      )))

    test(
      "plan and apply with --locked reject invalid or null lockPath before issuing http-text version fetches"
    ):
      val tempRoot  = tempDirectory("core-locked-early-path-check")
      val appsDir   = tempRoot.resolve("apps")
      val httpCalls = new java.util.concurrent.atomic.AtomicInteger(0)
      val yaml      = s"""apiVersion: binstaller.io/v1alpha1
                         |kind: BinaryDistributionProfile
                         |metadata:
                         |  name: locked-early
                         |spec:
                         |  policy:
                         |    appsDir: "$appsDir"
                         |    allowMissingChecksums: true
                         |  vars: {}
                         |  versions:
                         |    alpha:
                         |      resolver:
                         |        type: http-text
                         |        url: https://example.invalid/version.txt
                         |  plan:
                         |    - name: alpha
                         |      kind: binary-tool
                         |      spec:
                         |        versionRef: alpha
                         |        installDir: "$appsDir/alpha"
                         |        download:
                         |          url: https://example.invalid/alpha-$${version}
                         |          filename: alpha.bin
                         |        executables:
                         |          - path: bin/alpha
                         |""".stripMargin
      val configPath = writeConfig(tempRoot, yaml)
      val service    = testResolvingService(
        httpTextClient = new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            val _ = httpCalls.incrementAndGet()
            Right(HttpTextResponse("1.0.0", UrlProvenance.direct(url)))
        ,
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("must not download"),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot)
      )
      Vector(null, "bad\u0000.lock.json").foreach: badLockPath =>
        val opts = applyOptions(configPath).copy(
          lockedApply = LockedApplyMode.Enabled,
          lockPath = badLockPath
        )
        assert(service.plan(opts).status == InstallerRunStatus.Failed)
        assert(service.apply(opts).status == InstallerRunStatus.Failed)
      assert(httpCalls.get() == 0)

    test(
      "lock isolates NonFatal BinaryMetadataClient throws with redaction and lets InterruptedException propagate"
    ):
      val tempRoot = tempDirectory("core-lock-metadata-throws")
      val secret   = "secret-meta-token-9876"
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("throwing.lock.json")
      val redOpts  = testResolutionOptions.copy(
        redactions = SensitiveValueRedactions(Vector(secret))
      )

      def serviceWith(metadata: BinaryMetadataClient): BinaryInstaller = testResolvingService(
        httpTextClient = LockHttpTextClient("2.0.0", betaVersionProvenance),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("lock must not download"),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot),
        metadataClient = metadata,
        lockFileStore = LockFileStore.nio,
        resolutionOptions = redOpts
      )

      val exploding = RecordingBinaryMetadataClient: url =>
        if url.endsWith("alpha-1.0.0") then
          throw new IllegalStateException(s"metadata inspection boom ($secret)")
        else Right(BinaryMetadata(Some(1L), UrlProvenance.direct(url), Some(digest("a" * 64))))
      val failResult =
        serviceWith(exploding).lock(applyOptions(config), LockOptions(lockPath.toString))
      val failOutput = failResult.lines.mkString("\n")

      assert(failResult.status == InstallerRunStatus.Failed)
      assert(failOutput.contains("metadata inspection boom (<redacted>)"))
      assert(!failOutput.contains(secret))
      assert(exploding.urls == Vector("https://example.invalid/alpha-1.0.0"))
      assert(!Files.exists(lockPath))

      val nullMsgClient: BinaryMetadataClient = _ => throw new RuntimeException()
      val nullMsgResult                       =
        serviceWith(nullMsgClient).lock(applyOptions(config), LockOptions(lockPath.toString))
      val nullMsgOutput = nullMsgResult.lines.mkString("\n")
      assert(nullMsgResult.status == InstallerRunStatus.Failed)
      assert(nullMsgOutput.contains("java.lang.RuntimeException"))
      assert(!nullMsgOutput.contains(": null"))

      val interruptedService = serviceWith(_ => throw new InterruptedException("lock cancelled"))
      val lockOpts           = applyOptions(config)
      val lockTarget         = LockOptions(lockPath.toString)
      val interrupted        = assertThrows[InterruptedException]:
        val _ = interruptedService.lock(lockOpts, lockTarget)
      assert(interrupted.getMessage == "lock cancelled")

    test(
      "locked plan and apply isolate NonFatal BinaryMetadataClient throws and propagate InterruptedException"
    ):
      val tempRoot = tempDirectory("core-locked-metadata-throws")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      writeLock(lockPath, currentLockFile(config, dynamicSize = Some(33L)))
      val delegate = lockMetadataClient(Some(33L))
      val opts     = applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      )

      def serviceWith(metadata: BinaryMetadataClient): BinaryInstaller = testResolvingService(
        httpTextClient = LockHttpTextClient("2.0.0", betaVersionProvenance),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("locked failure must not download"),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot),
        metadataClient = metadata,
        lockFileStore = LockFileStore.nio
      )

      val throwingMeta: BinaryMetadataClient = url =>
        if url == betaDownloadProvenance.initialUrl then
          throw new IllegalStateException("metadata check boom")
        else delegate.metadata(url)
      val throwingService = serviceWith(throwingMeta)
      val planResult      = throwingService.plan(opts)
      val applyResult     = throwingService.apply(opts)

      assert(planResult.status == InstallerRunStatus.Failed)
      assert(planResult.lines.exists(line =>
        line.contains("tool 'beta' download metadata could not be verified") &&
          line.contains("metadata check boom")
      ))
      assert(applyResult.status == InstallerRunStatus.Failed)
      assert(applyResult.lines.exists(line =>
        line.contains("tool 'beta' download metadata could not be verified") &&
          line.contains("metadata check boom")
      ))
      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

      val nullMsgMeta: BinaryMetadataClient = url =>
        if url == betaDownloadProvenance.initialUrl then throw new RuntimeException()
        else delegate.metadata(url)
      val nullMsgResult = serviceWith(nullMsgMeta).plan(opts)
      val nullMsgOutput = nullMsgResult.lines.mkString("\n")
      assert(nullMsgResult.status == InstallerRunStatus.Failed)
      assert(nullMsgOutput.contains("java.lang.RuntimeException"))
      assert(!nullMsgOutput.contains(": null"))

      val interruptMeta: BinaryMetadataClient = url =>
        if url == betaDownloadProvenance.initialUrl then
          throw new InterruptedException("verify cancelled")
        else delegate.metadata(url)
      val interruptService = serviceWith(interruptMeta)
      val planInterrupted  = assertThrows[InterruptedException]:
        val _ = interruptService.plan(opts)
      assert(planInterrupted.getMessage == "verify cancelled")
      val applyInterrupted = assertThrows[InterruptedException]:
        val _ = interruptService.apply(opts)
      assert(applyInterrupted.getMessage == "verify cancelled")

    test(
      "LockedApplyValidator rejects all Stage-1 tamper and drift branches with zero metadataClient calls"
    ):
      val tempRoot = tempDirectory("core-locked-stage1-branches")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val baseline = currentLockFile(config, dynamicSize = Some(33L))
      val delegate = lockMetadataClient(Some(33L))

      def mapTool(name: String, update: LockFileTool => LockFileTool): LockFile =
        baseline.copy(tools = baseline.tools.map: tool =>
          if tool.name.value == name then update(tool) else tool)

      val alphaTool = baseline.tools.find(_.name.value == "alpha").getOrElse(abort("no alpha"))
      val betaTool  = baseline.tools.find(_.name.value == "beta").getOrElse(abort("no beta"))

      val cases: Vector[(String, LockFile, String)] = Vector(
        (
          "schema-mismatch",
          baseline.copy(schemaVersion = 99),
          s"expected schema version ${LockFile.schemaVersion}, found 99"
        ),
        (
          "profile-mismatch",
          baseline.copy(profileName = "other-profile"),
          "expected profile 'lock-profile', found 'other-profile'"
        ),
        (
          "duplicate-tools",
          baseline.copy(tools = baseline.tools ++ Vector(betaTool, alphaTool)),
          "duplicate lock entry for tool 'alpha'"
        ),
        (
          "concrete-missing-version",
          mapTool("alpha", _.copy(resolvedVersion = None)),
          "tool 'alpha' concrete lock has no resolved version"
        ),
        (
          "dynamic-with-version-provenance",
          mapTool("gamma", _.copy(versionProvenance = Some(betaVersionProvenance))),
          "tool 'gamma' dynamic lock has unexpected concrete version fields"
        ),
        (
          "blank-initial-url",
          mapTool(
            "alpha",
            tool => tool.copy(downloadProvenance = tool.downloadProvenance.copy(initialUrl = "   "))
          ),
          "tool 'alpha' has incomplete download provenance"
        ),
        (
          "blank-final-url",
          mapTool(
            "alpha",
            tool => tool.copy(downloadProvenance = tool.downloadProvenance.copy(finalUrl = ""))
          ),
          "tool 'alpha' has incomplete download provenance"
        ),
        (
          "concrete-tool-locked-dynamic",
          mapTool(
            "alpha",
            _.copy(dynamicSource = true, resolvedVersion = None, versionProvenance = None)
          ),
          "tool 'alpha' is missing locked resolved version '1.0.0'"
        ),
        (
          "dynamic-tool-locked-concrete",
          mapTool("gamma", _.copy(dynamicSource = false, resolvedVersion = Some("1.0.0"))),
          "tool 'gamma' lock is not marked as a dynamic source"
        ),
        (
          "concrete-version-drift",
          mapTool("alpha", _.copy(resolvedVersion = Some("0.9.0"))),
          "tool 'alpha' version changed: lock has '0.9.0', resolved '1.0.0'"
        ),
        (
          "version-provenance-drift",
          mapTool(
            "beta",
            _.copy(versionProvenance =
              Some(UrlProvenance.direct("https://example.invalid/other-version"))
            )
          ),
          "tool 'beta' version provenance changed"
        ),
        (
          "version-provenance-missing",
          mapTool("beta", _.copy(versionProvenance = None)),
          "tool 'beta' is missing locked version provenance"
        ),
        (
          "version-provenance-unexpected",
          mapTool("alpha", _.copy(versionProvenance = Some(betaVersionProvenance))),
          "tool 'alpha' lock has unexpected version provenance"
        ),
        (
          "locked-checksum-wrong-algorithm",
          mapTool("alpha", _.copy(checksum = Some(LockFileChecksum("sha512", "a" * 64)))),
          "tool 'alpha' has invalid locked checksum sha512"
        ),
        (
          "manifest-checksum-drift",
          mapTool("alpha", _.copy(checksum = Some(LockFileChecksum("sha256", "d" * 64)))),
          "tool 'alpha' checksum changed"
        ),
        (
          "download-url-drift",
          mapTool(
            "alpha",
            _.copy(downloadProvenance = UrlProvenance.direct("https://example.invalid/alpha-other"))
          ),
          "tool 'alpha' download URL changed"
        )
      )

      cases.foreach: (label, lockFile, expectedMessage) =>
        val lockPath = tempRoot.resolve(s"$label.lock.json")
        writeLock(lockPath, lockFile)
        val metadata = RecordingBinaryMetadataClient(delegate.metadata)
        val service  = testResolvingService(
          httpTextClient = LockHttpTextClient("2.0.0", betaVersionProvenance),
          installer = DirectBinaryInstaller(
            FakeBinaryDownloadClient.failure("Stage-1 failure must not download"),
            InstallFileSystem.nio
          ),
          stateStore = ApplyStateStore.nio(tempRoot),
          metadataClient = metadata,
          lockFileStore = LockFileStore.nio
        )
        val opts = applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        )
        val result = service.apply(opts)
        val output = result.lines.mkString("\n")
        assert(result.status == InstallerRunStatus.Failed)
        assert(output.contains(expectedMessage))
        assert(metadata.urls.isEmpty)

      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test(
      "LockedApplyValidator rejects Stage-2 size drift, SHA-256 drift, and missing metadata SHA-256"
    ):
      val tempRoot = tempDirectory("core-locked-stage2-drift")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("binstaller.lock.json")
      writeLock(lockPath, currentLockFile(config, dynamicSize = Some(33L)))
      val delegate = lockMetadataClient(Some(33L))
      val opts     = applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      )

      def verifyStage2Failure(
          mutateBeta: BinaryMetadata => BinaryMetadata,
          expectedMessage: String
      ): Unit =
        val metadata = RecordingBinaryMetadataClient: url =>
          delegate.metadata(url).map: current =>
            if url == betaDownloadProvenance.initialUrl then mutateBeta(current) else current
        val service = testResolvingService(
          httpTextClient = LockHttpTextClient("2.0.0", betaVersionProvenance),
          installer = DirectBinaryInstaller(
            FakeBinaryDownloadClient.failure("Stage-2 failure must not download"),
            InstallFileSystem.nio
          ),
          stateStore = ApplyStateStore.nio(tempRoot),
          metadataClient = metadata,
          lockFileStore = LockFileStore.nio
        )
        val planRes  = service.plan(opts)
        val applyRes = service.apply(opts)
        assert(planRes.status == InstallerRunStatus.Failed)
        assert(planRes.lines.mkString("\n").contains(expectedMessage))
        assert(applyRes.status == InstallerRunStatus.Failed)
        assert(applyRes.lines.mkString("\n").contains(expectedMessage))
        assert(metadata.urls.contains(betaDownloadProvenance.initialUrl))

      verifyStage2Failure(
        _.copy(sizeBytes = Some(999L)),
        "tool 'beta' size changed: lock has 22 bytes, current is 999 bytes"
      )
      verifyStage2Failure(
        _.copy(sha256 = Some(digest("f" * 64))),
        s"tool 'beta' sha256 changed: lock has ${"b" * 64}, current GET has ${"f" * 64}"
      )
      verifyStage2Failure(
        _.copy(sha256 = None),
        "tool 'beta' metadata verification returned no sha256"
      )
      assert(!Files.exists(tempRoot.resolve("apps")))
      assert(!Files.exists(tempRoot.resolve("lock.state.json")))

    test(
      "NioLockFileStore.save returns Left(WriteFailed) instead of throwing on malformed null-field LockFile"
    ):
      val tempRoot   = tempDirectory("core-lock-save-malformed")
      val lockPath   = tempRoot.resolve("malformed.lock.json")
      val normalized = lockPath.toAbsolutePath.normalize()
      val malformed  = Vector(
        LockFile(LockFile.schemaVersion, "profile", "fp", null),
        LockFile(LockFile.schemaVersion, "profile", "fp", Vector(null)),
        LockFile(
          LockFile.schemaVersion,
          "profile",
          "fp",
          Vector(LockFileTool(
            name = null,
            resolvedVersion = Some("1.0.0"),
            versionProvenance = None,
            downloadProvenance = UrlProvenance.direct("https://example.invalid/alpha"),
            sizeBytes = Some(1L),
            checksum = None,
            dynamicSource = false
          ))
        ),
        LockFile(
          LockFile.schemaVersion,
          "profile",
          "fp",
          Vector(LockFileTool(
            name = toolName("alpha"),
            resolvedVersion = Some("1.0.0"),
            versionProvenance = None,
            downloadProvenance = null,
            sizeBytes = Some(1L),
            checksum = None,
            dynamicSource = false
          ))
        )
      )

      malformed.foreach: badLock =>
        LockFileStore.nio.save(lockPath, badLock) match
          case Left(LockFileError.WriteFailed(path, message)) =>
            assert(path == normalized)
            assert(message.nonEmpty && message != "null")
          case other => abort(s"expected WriteFailed, got $other")

      assert(!Files.exists(lockPath))

    test(
      "throwing LockFileStore load and save are isolated as typed errors while InterruptedException propagates"
    ):
      val tempRoot = tempDirectory("core-lock-store-throws")
      val config   = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath = tempRoot.resolve("store-throws.lock.json")
      val metadata = lockMetadataClient(Some(33L))

      def serviceWith(store: LockFileStore): BinaryInstaller = testResolvingService(
        httpTextClient = LockHttpTextClient("2.0.0", betaVersionProvenance),
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("must not download"),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot),
        metadataClient = metadata,
        lockFileStore = store
      )

      val saved             = java.util.concurrent.atomic.AtomicReference[LockFile]()
      val throwingLoadStore = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] =
          throw new IllegalStateException("existing lock boom")
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
          saved.set(lockFile)
          Right(())

      // Best-effort merge during lock treats throwing load as unreadable and still writes the new lock.
      val lockRequest = LockRequest(ProfileInput.File(config), lockPath)
      val writeReport = serviceWith(throwingLoadStore).lock(lockRequest)
      writeReport match
        case Right(report) =>
          assert(report.keptEntries == 0)
          assert(saved.get() == report.lockFile)
        case Left(other) => abort(s"expected lock write success, got $other")

      // During --locked plan/apply, throwing load returns ReadFailed and emits Summary.
      val lockedOpts = applyOptions(config).copy(
        lockPath = lockPath.toString,
        lockedApply = LockedApplyMode.Enabled
      )
      val planObserver  = RecordingInstallerEventObserver()
      val applyObserver = RecordingInstallerEventObserver()
      val lockedPlan    = serviceWith(throwingLoadStore).planWithEvents(lockedOpts, planObserver)
      val lockedApply   = serviceWith(throwingLoadStore).applyWithEvents(lockedOpts, applyObserver)
      assert(lockedPlan.status == InstallerRunStatus.Failed)
      assert(lockedPlan.lines.exists(_.contains("existing lock boom")))
      assert(planObserver.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)
      assert(lockedApply.status == InstallerRunStatus.Failed)
      assert(lockedApply.lines.exists(_.contains("existing lock boom")))
      assert(applyObserver.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)

      val throwingSaveStore = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] = Left(LockFileError.Missing(path))
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
          throw new IllegalStateException("lock save boom")

      val saveService = serviceWith(throwingSaveStore)
      saveService.lock(lockRequest) match
        case Left(LockCommandError.SaveFailed(LockFileError.WriteFailed(_, msg))) =>
          assert(msg.contains("lock save boom"))
        case other => abort(s"expected SaveFailed(WriteFailed), got $other")
      val cliLockResult = saveService.lock(applyOptions(config), LockOptions(lockPath.toString))
      assert(cliLockResult.status == InstallerRunStatus.Failed)
      assert(cliLockResult.lines.exists(_.contains("lock save boom")))

      val interruptLoadStore = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] =
          throw new InterruptedException("lock load interrupted")
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] = Right(())

      val interruptLoadService = serviceWith(interruptLoadStore)
      val loadIntLock          = assertThrows[InterruptedException]:
        val _ = interruptLoadService.lock(lockRequest)
      assert(loadIntLock.getMessage == "lock load interrupted")
      val loadIntPlan = assertThrows[InterruptedException]:
        val _ = interruptLoadService.plan(lockedOpts)
      assert(loadIntPlan.getMessage == "lock load interrupted")

      val interruptSaveStore = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] = Left(LockFileError.Missing(path))
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
          throw new InterruptedException("lock save interrupted")

      val interruptSaveService = serviceWith(interruptSaveStore)
      val saveIntReq           = assertThrows[InterruptedException]:
        val _ = interruptSaveService.lock(lockRequest)
      assert(saveIntReq.getMessage == "lock save interrupted")
      val cliOpts    = applyOptions(config)
      val lockOpts   = LockOptions(lockPath.toString)
      val saveIntCli = assertThrows[InterruptedException]:
        val _ = interruptSaveService.lock(cliOpts, lockOpts)
      assert(saveIntCli.getMessage == "lock save interrupted")

    test(
      "throwing ProfileSource is isolated across plan, lock, versions, and applyWithEvents while InterruptedException propagates"
    ):
      val tempRoot = tempDirectory("core-profile-source-throws")
      val config   = tempRoot.resolve("profile.yaml")
      val lockPath = tempRoot.resolve("out.lock.json")

      val throwingSource: ProfileSource = _ => throw new IllegalStateException("profile boom")
      val service                       = testResolvingService(
        stateStore = ApplyStateStore.nio(tempRoot),
        profileSource = throwingSource
      )

      service.plan(PlanRequest(ProfileInput.File(config))) match
        case Left(ResolvePlanError.ConfigLoadFailed(ConfigLoadError.ReadFailed(path, msg))) =>
          assert(path == config)
          assert(msg.contains("profile boom"))
        case other => abort(s"expected ReadFailed for File input, got $other")

      service.plan(PlanRequest(ProfileInput.File(null))) match
        case Left(ResolvePlanError.ConfigLoadFailed(ConfigLoadError.ParseFailed(msg))) =>
          assert(msg.contains("profile boom"))
        case other => abort(s"expected ParseFailed for null File path, got $other")

      service.plan(PlanRequest(ProfileInput.Yaml("kind: BinaryDistributionProfile"))) match
        case Left(ResolvePlanError.ConfigLoadFailed(ConfigLoadError.ParseFailed(msg))) =>
          assert(msg.contains("profile boom"))
        case other => abort(s"expected ParseFailed for Yaml input, got $other")

      service.lock(LockRequest(ProfileInput.File(config), lockPath)) match
        case Left(LockCommandError.ResolutionFailed(
              ResolvePlanError.ConfigLoadFailed(ConfigLoadError.ReadFailed(path, msg))
            )) =>
          assert(path == config)
          assert(msg.contains("profile boom"))
        case other => abort(s"expected ResolutionFailed(ReadFailed), got $other")

      val opts        = applyOptions(config)
      val cliLock     = service.lock(opts, LockOptions(lockPath.toString))
      val cliVersions = service.versions(opts)
      assert(cliLock.status == InstallerRunStatus.Failed)
      assert(cliLock.lines.exists(line =>
        line.contains("config read failed") && line.contains("profile boom")
      ))
      assert(cliVersions.status == InstallerRunStatus.Failed)
      assert(cliVersions.lines.exists(line =>
        line.contains("config read failed") && line.contains("profile boom")
      ))

      val planObserver  = RecordingInstallerEventObserver()
      val applyObserver = RecordingInstallerEventObserver()
      val planResult    = service.planWithEvents(opts, planObserver)
      val applyResult   = service.applyWithEvents(opts, applyObserver)
      assert(planResult.status == InstallerRunStatus.Failed)
      assert(planResult.lines.exists(_.contains("profile boom")))
      assert(planObserver.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)
      assert(applyResult.status == InstallerRunStatus.Failed)
      assert(applyResult.lines.exists(_.contains("profile boom")))
      assert(applyObserver.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Failed, 0, 0, 0, None, _, _) => true
        case _                                                                      => false)

      val throwingStringSource = new ProfileSource:
        override def load(configPath: String) = throw new IllegalStateException("string load boom")
        def load(input: ProfileInput)         = throw new IllegalStateException("input load boom")
      val badPathService = testResolvingService(
        stateStore = ApplyStateStore.nio(tempRoot),
        profileSource = throwingStringSource
      )
      val badPathRes = badPathService.versions(opts.copy(configPath = "bad\u0000path"))
      assert(badPathRes.status == InstallerRunStatus.Failed)
      assert(badPathRes.lines.exists(line =>
        line.contains("config parse failed") && line.contains("string load boom")
      ))

      val interruptSource: ProfileSource = _ =>
        throw new InterruptedException("profile interrupted")
      val interruptService = testResolvingService(
        stateStore = ApplyStateStore.nio(tempRoot),
        profileSource = interruptSource
      )
      val planRequest = PlanRequest(ProfileInput.File(config))
      val lockRequest = LockRequest(ProfileInput.File(config), lockPath)
      val planInt     = assertThrows[InterruptedException]:
        val _ = interruptService.plan(planRequest)
      assert(planInt.getMessage == "profile interrupted")
      val lockInt = assertThrows[InterruptedException]:
        val _ = interruptService.lock(lockRequest)
      assert(lockInt.getMessage == "profile interrupted")
      val versionsInt = assertThrows[InterruptedException]:
        val _ = interruptService.versions(opts)
      assert(versionsInt.getMessage == "profile interrupted")
      val applyInt = assertThrows[InterruptedException]:
        val _ = interruptService.applyWithEvents(opts, InstallerEventObserver.none)
      assert(applyInt.getMessage == "profile interrupted")

    test(
      "LockFileStore rejects [null] JSON and programmatic Some(null) for optional LockFileTool fields"
    ):
      val tempRoot   = tempDirectory("core-lock-option-nulls")
      val store      = LockFileStore.nio
      val lockPath   = tempRoot.resolve("some-null.lock.json")
      val normalized = lockPath.toAbsolutePath.normalize()

      val tamperedPayloads = Vector(
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":[null],"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":null,"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":[null],"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":null,"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":[null],"checksum":null,"dynamicSource":false}]}""",
        """{"schemaVersion":1,"profileName":"p","manifestFingerprint":"fp","tools":[{"name":"alpha","resolvedVersion":null,"versionProvenance":null,"downloadProvenance":{"initialUrl":"https://a","finalUrl":"https://a","redirects":[]},"sizeBytes":null,"checksum":[null],"dynamicSource":false}]}"""
      )
      tamperedPayloads.zipWithIndex.foreach: (json, idx) =>
        val path = tempRoot.resolve(s"bad-opt-$idx.lock.json")
        Files.writeString(path, json)
        assert(store.load(path) match
          case Left(_: LockFileError.DecodeFailed) => true
          case other => abort(s"expected DecodeFailed for payload $idx ($json), got $other"))

      val baseTool = LockFileTool(
        name = toolName("alpha"),
        resolvedVersion = Some("1.0.0"),
        versionProvenance = None,
        downloadProvenance = UrlProvenance.direct("https://example.invalid/alpha"),
        sizeBytes = Some(0L),
        checksum = None,
        dynamicSource = false
      )
      val someNullCases = Vector(
        "resolvedVersion"   -> baseTool.copy(resolvedVersion = Some(null)),
        "versionProvenance" -> baseTool.copy(versionProvenance = Some(null)),
        "sizeBytes"         -> baseTool.copy(sizeBytes = Some(null).asInstanceOf[Option[Long]]),
        "checksum"          -> baseTool.copy(checksum = Some(null))
      )
      someNullCases.foreach: (fieldName, badTool) =>
        val badLock = LockFile(LockFile.schemaVersion, "profile", "fp", Vector(badTool))
        store.save(lockPath, badLock) match
          case Left(LockFileError.WriteFailed(path, message)) =>
            assert(path == normalized)
            assert(message.contains(s"field '$fieldName' must not contain null"))
          case other => abort(s"expected WriteFailed for $fieldName, got $other")

      val nullOptionLock = LockFile(
        LockFile.schemaVersion,
        "profile",
        "fp",
        Vector(baseTool.copy(sizeBytes = null))
      )
      store.save(lockPath, nullOptionLock) match
        case Left(LockFileError.WriteFailed(path, message)) =>
          assert(path == normalized)
          assert(message.contains("field 'sizeBytes' must not be null"))
        case other => abort(s"expected WriteFailed for null sizeBytes, got $other")

      assert(!Files.exists(lockPath))

      val validLock = LockFile(LockFile.schemaVersion, "profile", "fp", Vector(baseTool))
      assert(store.save(lockPath, validLock) == Right(()))
      assert(store.load(lockPath) == Right(validLock))

    test(
      "non-file and directory lock paths fail offline with zero network calls and zero writes outside CWD"
    ):
      val tempRoot      = tempDirectory("core-lock-nonfile-paths")
      val config        = writeConfig(tempRoot, lockYaml(tempRoot))
      val httpCalls     = java.util.concurrent.atomic.AtomicInteger(0)
      val metadataCalls = java.util.concurrent.atomic.AtomicInteger(0)
      val storeLoads    = java.util.concurrent.atomic.AtomicInteger(0)
      val storeSaves    = java.util.concurrent.atomic.AtomicInteger(0)
      val httpClient    = new HttpTextClient:
        def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
          val _ = httpCalls.incrementAndGet()
          Left(HttpTextError(url, "must not make HTTP calls"))
      val metadataClient = new BinaryMetadataClient:
        def metadata(url: String): Either[BinaryMetadataError, BinaryMetadata] =
          val _ = metadataCalls.incrementAndGet()
          Left(BinaryMetadataError(url, "must not inspect metadata"))
      val recordingStore = new LockFileStore:
        def load(path: Path): Either[LockFileError, LockFile] =
          val _ = storeLoads.incrementAndGet()
          Left(LockFileError.Missing(path))
        def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
          val _ = storeSaves.incrementAndGet()
          Right(())
      val service = testResolvingService(
        httpTextClient = httpClient,
        installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.failure("must not download"),
          InstallFileSystem.nio
        ),
        stateStore = ApplyStateStore.nio(tempRoot),
        metadataClient = metadataClient,
        lockFileStore = recordingStore
      )

      val badRawPaths = Vector("", ".", "./.", "..", "/", "dir/.", "foo/..", "/tmp/..")
      badRawPaths.foreach: badPath =>
        service.lock(LockRequest(ProfileInput.File(config), Path.of(badPath))) match
          case Left(LockCommandError.InvalidPath(_, msg)) => assert(msg == "path must name a file")
          case other => abort(s"expected InvalidPath for typed lock '$badPath', got $other")

        val cliLock = service.lock(applyOptions(config), LockOptions(badPath))
        assert(cliLock.status == InstallerRunStatus.Failed)
        assert(cliLock.lines.exists(_.contains("path must name a file")))

        val lockedOpts = applyOptions(config).copy(
          lockPath = badPath,
          lockedApply = LockedApplyMode.Enabled
        )
        val planRes  = service.plan(lockedOpts)
        val applyRes = service.apply(lockedOpts)
        assert(planRes.status == InstallerRunStatus.Failed)
        assert(planRes.lines.exists(_.contains("path must name a file")))
        assert(applyRes.status == InstallerRunStatus.Failed)
        assert(applyRes.lines.exists(_.contains("path must name a file")))

      assert(httpCalls.get() == 0)
      assert(metadataCalls.get() == 0)
      assert(storeLoads.get() == 0)
      assert(storeSaves.get() == 0)
      assert(!Files.exists(tempRoot.resolve("apps")))

      // Valid relative, dotfile, and parent-traversing file paths remain accepted.
      Vector(
        "./valid.lock.json",
        "../valid.lock.json",
        "dir/../valid.lock.json",
        ".binstaller.lock.json"
      )
        .foreach: goodPath =>
          assert(LockFileBuilder.parseOutputPath(goodPath).isRight)

      // NioLockFileStore.save directly rejects non-file paths without creating temp files in CWD or parent.
      val sampleLock   = LockFile(LockFile.schemaVersion, "profile", "fp", Vector.empty)
      val subDir       = Files.createDirectory(tempRoot.resolve("isolated-sub"))
      val tempCheckDir = Files.createDirectory(subDir.resolve("nested"))
      val badNioPaths  = badRawPaths.map(Path.of(_)) ++ Vector(
        tempCheckDir.resolve("."),
        tempCheckDir.resolve("..")
      )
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

      badNioPaths.foreach: badPath =>
        val expectedNormalized = badPath.toAbsolutePath.normalize()
        LockFileStore.nio.save(badPath, sampleLock) match
          case Left(LockFileError.WriteFailed(path, msg)) =>
            assert(path == expectedNormalized)
            assert(msg == "path must name a file")
          case other =>
            abort(s"expected WriteFailed for NioLockFileStore.save '$badPath', got $other")

      assert((tempFiles(cwd) -- beforeCwdTemps).isEmpty)
      beforeParent.foreach((parent, before) => assert((tempFiles(parent) -- before).isEmpty))
      assert(listEntries(subDir) == java.util.Set.of(tempCheckDir))
      assert(listEntries(tempCheckDir).isEmpty)

    test(
      "GitHub latest-release tag parsing trims ASCII whitespace and rejects C0 control characters"
    ):
      val plan = resolve(sameRepoGitHubYaml)
      def statusesForTag(rawTag: String): Map[binstaller.config.ToolName, NewerVersionStatus] =
        val json   = ujson.Obj("tag_name" -> rawTag).render()
        val client = new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Right(HttpTextResponse(json, UrlProvenance.direct(url)))
        GitHubReleaseVersions.versionStatusByTool(plan, client)

      Vector("v0.41.0", " v0.41.0\n", "\tv0.41.0\r\n", " \t v0.41.0 \r\n ").foreach: validTag =>
        assert(statusesForTag(validTag) == Map(
          toolName("jujutsu")     -> NewerVersionStatus.Available("v0.41.0"),
          toolName("jujutsu-alt") -> NewerVersionStatus.Available("v0.41.0")
        ))

      Vector(
        " \t\r\n ",
        "\u001bv0.41.0",
        "v0.41.0\u001b",
        "\u0000v0.41.0",
        "v0.41.0\u0000",
        "\u0007v0.41.0",
        "v0.41.0\u0008",
        "\u000bv0.41.0",
        "v0.41.0\u000c",
        " \u001bv0.41.0\r\n",
        "v0.41.0\u001b[2J"
      ).foreach: rejectedTag =>
        assert(statusesForTag(rejectedTag) == Map(
          toolName("jujutsu")     -> NewerVersionStatus.Unknown,
          toolName("jujutsu-alt") -> NewerVersionStatus.Unknown
        ))

    test(
      "LockFileMerge.merge enforces compatibility gates and preserves manifest and custom order"
    ):
      def planEntry(name: String): PlanEntry = PlanEntry(
        name = toolName(name),
        kind = PlanKind.BinaryTool,
        description = None,
        when = None,
        spec = BinaryToolSpec(
          versionRef = name,
          installDir = s"/tmp/apps/$name",
          createDirectories = Vector.empty,
          download = DownloadSpec(s"https://example.invalid/$name", name, None, None),
          executables = Vector.empty,
          symlinks = Vector.empty
        )
      )

      def lockTool(name: String, version: String): LockFileTool = LockFileTool(
        name = toolName(name),
        resolvedVersion = Some(version),
        versionProvenance = None,
        downloadProvenance = UrlProvenance.direct(s"https://example.invalid/$name-$version"),
        sizeBytes = Some(10L),
        checksum = None,
        dynamicSource = false
      )

      val plan    = Vector(planEntry("alpha"), planEntry("beta"), planEntry("gamma"))
      val written = LockFile(
        LockFile.schemaVersion,
        "workstation",
        "fp-1",
        Vector(lockTool("beta", "2.1.0"))
      )

      // Compatible merge restores manifest order when existing entries are out of order.
      val outOfOrderExisting = LockFile(
        LockFile.schemaVersion,
        "workstation",
        "fp-1",
        Vector(
          lockTool("gamma", "3.0.0"),
          lockTool("beta", "2.0.0"),
          lockTool("alpha", "1.0.0")
        )
      )
      val reordered = LockFileMerge.merge(written, Some(outOfOrderExisting), plan)
      assert(reordered.keptEntries == 2)
      assert(reordered.lockFile.tools.map(t => t.name.value -> t.resolvedVersion) == Vector(
        "alpha" -> Some("1.0.0"),
        "beta"  -> Some("2.1.0"),
        "gamma" -> Some("3.0.0")
      ))

      // Hand-edited entries absent from the manifest stay in their original relative order at the end.
      val withHandEdited = outOfOrderExisting.copy(tools =
        Vector(
          lockTool("custom-z", "9.0.0"),
          lockTool("gamma", "3.0.0"),
          lockTool("beta", "2.0.0"),
          lockTool("custom-a", "8.0.0"),
          lockTool("alpha", "1.0.0")
        )
      )
      val mergedCustom = LockFileMerge.merge(written, Some(withHandEdited), plan)
      assert(mergedCustom.keptEntries == 4)
      assert(mergedCustom.lockFile.tools.map(t => t.name.value -> t.resolvedVersion) == Vector(
        "alpha"    -> Some("1.0.0"),
        "beta"     -> Some("2.1.0"),
        "gamma"    -> Some("3.0.0"),
        "custom-z" -> Some("9.0.0"),
        "custom-a" -> Some("8.0.0")
      ))

      // Incompatible or absent existing locks are replaced without keeping entries.
      val nonMergingInputs = Vector(
        None,
        Some(outOfOrderExisting.copy(schemaVersion = LockFile.schemaVersion + 1)),
        Some(outOfOrderExisting.copy(profileName = "other-profile")),
        Some(outOfOrderExisting.copy(manifestFingerprint = "fp-other"))
      )
      nonMergingInputs.foreach: existingOpt =>
        assert(LockFileMerge.merge(written, existingOpt, plan) == MergedLockFile(written, 0))

    test("LockFileBuilder.parseOutputPath preserves null, empty, and invalid-path errors"):
      assert(
        LockFileBuilder.parseOutputPath(null) ==
          Left(LockCommandError.InvalidPath("<null>", "path must not be null"))
      )
      assert(
        LockFileBuilder.parseOutputPath("") ==
          Left(LockCommandError.InvalidPath("", "path must name a file"))
      )
      LockFileBuilder.parseOutputPath("bad\u0000lock") match
        case Left(LockCommandError.InvalidPath(path, message)) =>
          assert(path == "bad\u0000lock")
          assert(message.nonEmpty)
        case other => abort(s"expected InvalidPath for NUL path, got $other")
      Vector(".", "..", "sub/.", "/").foreach: nonFile =>
        assert(
          LockFileBuilder.parseOutputPath(nonFile) ==
            Left(LockCommandError.InvalidPath(nonFile, "path must name a file"))
        )
      val validRel = "dir/../binstaller.lock.json"
      assert(
        LockFileBuilder.parseOutputPath(validRel) ==
          Right(Path.of(validRel).toAbsolutePath.normalize())
      )

    test(
      "injected BinaryMetadataClient and LockFileStore null Either returns map to typed Left errors"
    ):
      val tempRoot  = tempDirectory("core-lock-null-either")
      val config    = writeConfig(tempRoot, lockYaml(tempRoot))
      val lockPath  = tempRoot.resolve("null-either.lock.json")
      val sampleUrl = "https://example.invalid/alpha-1.0.0"

      // 1) BinaryMetadataClient returning null, Left(null), or Right(null)
      val metadataNullCases = Vector(
        "null"      -> (() => null.asInstanceOf[Either[BinaryMetadataError, BinaryMetadata]]),
        "left-null" ->
          (() =>
            Left(null.asInstanceOf[BinaryMetadataError]): Either[
              BinaryMetadataError,
              BinaryMetadata
            ]
          ),
        "right-null" ->
          (() =>
            Right(null.asInstanceOf[BinaryMetadata]): Either[BinaryMetadataError, BinaryMetadata]
          )
      )
      metadataNullCases.foreach: (label, produce) =>
        val client: BinaryMetadataClient = _ => produce()
        LockFileBuilder.inspectMetadata(client, sampleUrl) match
          case Left(BinaryMetadataError(url, message, None)) =>
            assert(url == sampleUrl)
            assert(message.contains("null"))
          case other => abort(s"expected BinaryMetadataError for metadata $label, got $other")

        val service = testResolvingService(
          LockHttpTextClient("2.0.0", betaVersionProvenance),
          DirectBinaryInstaller(
            FakeBinaryDownloadClient.failure("lock must not download"),
            InstallFileSystem.nio
          ),
          ApplyStateStore.nio(tempRoot),
          client,
          LockFileStore.nio
        )
        service.lock(LockRequest(ProfileInput.File(config), lockPath)) match
          case Left(LockCommandError.InspectionFailed(tool, message)) =>
            assert(tool == toolName("alpha"))
            assert(message.contains("null"))
          case other => abort(s"expected InspectionFailed for metadata $label, got $other")

      // 2) LockFileStore.load returning null, Left(null), or Right(null)
      val loadNullCases = Vector(
        "null"      -> (() => null.asInstanceOf[Either[LockFileError, LockFile]]),
        "left-null" ->
          (() => Left(null.asInstanceOf[LockFileError]): Either[LockFileError, LockFile]),
        "right-null" -> (() => Right(null.asInstanceOf[LockFile]): Either[LockFileError, LockFile])
      )
      val normalizedLockPath = lockPath.toAbsolutePath.normalize()
      loadNullCases.foreach: (label, produce) =>
        val store = new LockFileStore:
          def load(path: Path): Either[LockFileError, LockFile]                 = produce()
          def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] = Right(())
        LockFileStoreOps.load(store, normalizedLockPath) match
          case Left(LockFileError.ReadFailed(path, message)) =>
            assert(path == normalizedLockPath)
            assert(message.contains("null"))
          case other => abort(s"expected ReadFailed for store.load $label, got $other")

        val service = testResolvingService(
          LockHttpTextClient("2.0.0", betaVersionProvenance),
          DirectBinaryInstaller(
            FakeBinaryDownloadClient.failure("plan must not download"),
            InstallFileSystem.nio
          ),
          ApplyStateStore.nio(tempRoot),
          lockMetadataClient(Some(33L)),
          store
        )
        val planResult = service.plan(applyOptions(config).copy(
          lockPath = lockPath.toString,
          lockedApply = LockedApplyMode.Enabled
        ))
        assert(planResult.status == InstallerRunStatus.Failed)
        assert(planResult.lines.exists(line =>
          line.contains("lock read failed") && line.contains("null")
        ))

      // 3) LockFileStore.save returning null, Left(null), or Right(null)
      val sampleLock    = LockFile(LockFile.schemaVersion, "profile", "fp", Vector.empty)
      val saveNullCases = Vector(
        "null"       -> (() => null.asInstanceOf[Either[LockFileError, Unit]]),
        "left-null"  -> (() => Left(null.asInstanceOf[LockFileError]): Either[LockFileError, Unit]),
        "right-null" -> (() => Right(null).asInstanceOf[Either[LockFileError, Unit]])
      )
      saveNullCases.foreach: (label, produce) =>
        val store = new LockFileStore:
          def load(path: Path): Either[LockFileError, LockFile] = Left(LockFileError.Missing(path))
          def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] = produce()
        LockFileStoreOps.save(store, normalizedLockPath, sampleLock) match
          case Left(LockFileError.WriteFailed(path, message)) =>
            assert(path == normalizedLockPath)
            assert(message.contains("null"))
          case other => abort(s"expected WriteFailed for store.save $label, got $other")

        val service = testResolvingService(
          LockHttpTextClient("2.0.0", betaVersionProvenance),
          DirectBinaryInstaller(
            FakeBinaryDownloadClient.failure("lock must not download"),
            InstallFileSystem.nio
          ),
          ApplyStateStore.nio(tempRoot),
          lockMetadataClient(Some(33L)),
          store
        )
        service.lock(LockRequest(ProfileInput.File(config), lockPath)) match
          case Left(LockCommandError.SaveFailed(LockFileError.WriteFailed(path, message))) =>
            assert(path == normalizedLockPath)
            assert(message.contains("null"))
          case other => abort(s"expected SaveFailed for store.save $label, got $other")

    test(
      "GitHubReleaseVersions normalizes null HttpTextClient returns and VersionsReportRenderer renders purely"
    ):
      val tempRoot = tempDirectory("core-github-null-client")
      val yaml     = githubReleaseYaml(tempRoot, "0.40.0")
      val config   = writeConfig(tempRoot, yaml)
      val plan     = resolve(yaml)
      val repo     = GitHubRepo("jj-vcs", "jj")

      val directGetTextCases: Vector[(String, String => Either[HttpTextError, String], String)] =
        Vector(
          (
            "getText null",
            _ => null.asInstanceOf[Either[HttpTextError, String]],
            "HTTP text client returned null"
          ),
          (
            "getText Left(null)",
            _ => Left(null.asInstanceOf[HttpTextError]),
            "HTTP text client returned null error"
          ),
          (
            "getText Left(HttpTextError(_, null, None))",
            url => Left(HttpTextError(url, null, None)),
            "HTTP text client returned null error message"
          ),
          (
            "getText Right(null)",
            _ => Right(null.asInstanceOf[String]),
            "HTTP text client returned null text"
          )
        )

      directGetTextCases.foreach: (label, produce, expectedMessage) =>
        val client = new HttpTextClient:
          override def getText(url: String): Either[HttpTextError, String] = produce(url)

          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            Left(HttpTextError(url, "unused"))

        GitHubReleaseVersions.latestTag(repo, client) match
          case Left(message) => assert(message == expectedMessage)
          case Right(tag)    => abort(s"expected Left for $label, got Right($tag)")
        assert(
          GitHubReleaseVersions.versionStatusByTool(plan, client) ==
            Map(toolName("jujutsu") -> NewerVersionStatus.Unknown)
        )
        val result = testResolvingService(httpTextClient = client).versions(applyOptions(config))
        assert(result.status == InstallerRunStatus.Succeeded)
        assert(versionSummaryRowExists(result.lines, "jujutsu", "0.40.0", "?"))

      val provenanceNullCases
          : Vector[(String, String => Either[HttpTextError, HttpTextResponse])] = Vector(
        "provenance null" -> (_ => null.asInstanceOf[Either[HttpTextError, HttpTextResponse]]),
        "provenance Left(null)" -> (_ => Left(null.asInstanceOf[HttpTextError])),
        "provenance Left(HttpTextError(null, null, null))" ->
          (_ => Left(HttpTextError(null, null, null))),
        "provenance Right(null)" -> (_ => Right(null.asInstanceOf[HttpTextResponse])),
        "provenance Right(HttpTextResponse(null, _))" ->
          (url => Right(HttpTextResponse(null, UrlProvenance.direct(url))))
      )

      provenanceNullCases.foreach: (label, produce) =>
        val client = new HttpTextClient:
          def getTextWithProvenance(url: String): Either[HttpTextError, HttpTextResponse] =
            produce(url)

        GitHubReleaseVersions.latestTag(repo, client) match
          case Left(message) =>
            assert(message != null)
            assert(message.nonEmpty)
            assert(!message.contains("invalid GitHub release JSON"))
          case Right(tag) => abort(s"expected Left for $label, got Right($tag)")
        assert(
          GitHubReleaseVersions.versionStatusByTool(plan, client) ==
            Map(toolName("jujutsu") -> NewerVersionStatus.Unknown)
        )

      // Pure rendering with precomputed statuses requires no HTTP client.
      val rendered = VersionsReportRenderer.render(
        plan,
        Map(toolName("jujutsu") -> NewerVersionStatus.Available("v0.41.0"))
      )
      assert(rendered.status == InstallerRunStatus.Succeeded)
      assert(versionSummaryRowExists(rendered.lines, "jujutsu", "0.40.0", "v0.41.0"))
      assert(rendered.versionRows == Vector(
        VersionSummaryRow("jujutsu", "0.40.0", NewerVersionStatus.Available("v0.41.0"))
      ))
