package binstaller.core

import binstaller.config.ArchiveType
import binstaller.config.ChecksumAlgorithm
import binstaller.config.Sha256Digest
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Installed version/checksum metadata, idempotent skip behavior, and ForceInstalled policy. */
object InstalledMetadataAndSkipTest extends TestSuite with CoreTestSupport:

  private final class CountingDownloadClient(
      payloadFor: String => Either[String, Array[Byte]]
  ) extends BytesBinaryDownloadClient:
    private val count = AtomicInteger(0)

    def downloadCount: Int = count.get()

    protected def bytesFor(
        url: String,
        progressObserver: BinaryDownloadProgressObserver
    ): Either[BinaryDownloadError, BinaryDownloadResult] =
      val _ = count.incrementAndGet()
      payloadFor(url)
        .left.map(message => BinaryDownloadError(url, message))
        .map(bytes => BinaryDownloadResult(bytes, UrlProvenance.direct(url)))

  /** Every regular file under `installDir`, by relative path, with its content. */
  private def installedFiles(installDir: Path): Map[String, String] =
    Using.resource(Files.walk(installDir)): paths =>
      paths.iterator().asScala
        .filter(path => Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        .map(path => installDir.relativize(path).toString -> Files.readString(path))
        .toMap

  val tests: Tests = Tests:
    test("direct binary install writes version and checksum metadata files"):
      val tempRoot   = tempDirectory("meta-direct")
      val installDir = tempRoot.resolve("alpha")
      val bytes      = "alpha-binary-v1".getBytes(StandardCharsets.UTF_8)
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(bytes),
        InstallFileSystem.nio
      )

      val result = installer.installTool(directTool(installDir))

      assertInstallSuccess(result, installDir.toString)
      val versionPath  = installDir.resolve(InstalledMetadata.versionFileName)
      val checksumPath = installDir.resolve(InstalledMetadata.checksumFileName)
      assert(Files.isRegularFile(versionPath, LinkOption.NOFOLLOW_LINKS))
      assert(Files.isRegularFile(checksumPath, LinkOption.NOFOLLOW_LINKS))
      assert(Files.readString(versionPath) == "1.0.0\n")

      val expectedDigest = digest(sha256(bytes))
      val metadata       =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected metadata"))
      assert(metadata.version == "1.0.0")
      assert(metadata.artifactSha256 == expectedDigest)
      assert(metadata.fileChecksums == Vector(InstalledFileChecksum("bin/alpha", expectedDigest)))
      assert(NioInstalledMetadataStore.verifyChecksums(installDir, metadata))

    test("archive install writes version and checksum metadata for all extracted regular files"):
      val tempRoot   = tempDirectory("meta-archive")
      val installDir = tempRoot.resolve("alpha")
      val archive    = tarGzArchive(Vector(
        "pkg/alpha"      -> "alpha-exec",
        "pkg/share/doc"  -> "readme-text",
        "pkg/share/data" -> "data-text"
      ))
      val result = installArchive(
        installDir,
        archive,
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha"),
        directories = Vector("pkg/share" -> "share")
      )

      assertInstallSuccess(result, installDir.toString)
      val metadata =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected metadata"))
      assert(metadata.version == "1.0.0")
      assert(metadata.artifactSha256 == digest(sha256(archive)))
      assert(metadata.fileChecksums == Vector(
        InstalledFileChecksum(
          "bin/alpha",
          digest(sha256("alpha-exec".getBytes(StandardCharsets.UTF_8)))
        ),
        InstalledFileChecksum(
          "share/data",
          digest(sha256("data-text".getBytes(StandardCharsets.UTF_8)))
        ),
        InstalledFileChecksum(
          "share/doc",
          digest(sha256("readme-text".getBytes(StandardCharsets.UTF_8)))
        )
      ))
      assert(NioInstalledMetadataStore.verifyChecksums(installDir, metadata))

    test("InstalledMetadata renders, round-trips, and rejects malformed or unsafe inputs"):
      assert(InstalledMetadata.renderVersionFile("1.2.3") == "1.2.3\n")
      assert(InstalledMetadata.parseVersionFile("1.2.3\n").contains("1.2.3"))
      assert(InstalledMetadata.parseVersionFile("  1.2.3  \r\n").contains("1.2.3"))
      assert(
        InstalledMetadata.parseVersionFile("dynamic latest-url\n").contains("dynamic latest-url")
      )
      assert(InstalledMetadata.parseVersionFile("").isEmpty)
      assert(InstalledMetadata.parseVersionFile("   \n").isEmpty)
      assert(InstalledMetadata.parseVersionFile("1.0.0\n2.0.0\n").isEmpty)
      assert(InstalledMetadata.parseVersionFile("1.0.0\u0000").isEmpty)
      assert(InstalledMetadata.parseVersionFile("\u001b[31m1.0.0\n").isEmpty)

      val artifact = digest("a" * 64)
      val bDigest  = digest("b" * 64)
      val cDigest  = digest("c" * 64)
      val rendered = InstalledMetadata.renderChecksumFile(
        artifact,
        Vector(
          InstalledFileChecksum("share/z.txt", cDigest),
          InstalledFileChecksum("bin/alpha", bDigest)
        )
      )
      assert(rendered ==
        s"""# binstaller-checksum v1
           |# artifact-sha256: ${"a" * 64}
           |${"b" * 64}  bin/alpha
           |${"c" * 64}  share/z.txt
           |""".stripMargin)
      assert(InstalledMetadata.parseChecksumFile(rendered).contains(
        artifact -> Vector(
          InstalledFileChecksum("bin/alpha", bDigest),
          InstalledFileChecksum("share/z.txt", cDigest)
        )
      ))

      // GNU coreutils escaping when special characters appear in a path.
      val escapedRender = InstalledMetadata.renderChecksumFile(
        artifact,
        Vector(InstalledFileChecksum("dir\\name\nline\rcr", bDigest))
      )
      assert(escapedRender.contains(s"\\${"b" * 64}  dir\\\\name\\nline\\rcr\n"))

      // Missing artifact header
      assert(InstalledMetadata.parseChecksumFile(s"${"b" * 64}  bin/alpha\n").isEmpty)
      // Duplicate artifact header
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n# artifact-sha256: ${"a" * 64}\n${"b" * 64}  bin/alpha\n"
      ).isEmpty)
      // Invalid artifact digest
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: not-a-digest\n${"b" * 64}  bin/alpha\n"
      ).isEmpty)
      // Zero file checksum lines
      assert(InstalledMetadata.parseChecksumFile(
        s"# binstaller-checksum v1\n# artifact-sha256: ${"a" * 64}\n"
      ).isEmpty)
      // Traversal path
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  ../escape\n"
      ).isEmpty)
      // Absolute path
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  /etc/passwd\n"
      ).isEmpty)
      // Current directory
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  .\n"
      ).isEmpty)
      // Duplicate paths (exact and normalized)
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  bin/alpha\n${"b" * 64}  bin/alpha\n"
      ).isEmpty)
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  bin/alpha\n${"c" * 64}  bin/./alpha\n"
      ).isEmpty)
      // Malformed line
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  bin/alpha\nnot-a-valid-line\n"
      ).isEmpty)
      // Single space separator instead of two spaces
      assert(InstalledMetadata.parseChecksumFile(
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64} bin/alpha\n"
      ).isEmpty)

    test("apply twice without a state file skips the second run with zero downloads"):
      val tempRoot  = tempDirectory("meta-idempotent-no-state")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val config    = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      val firstResult = service.apply(applyOptions(config))
      assert(firstResult.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      assert(firstResult.skippedTools == 0)

      val observer     = RecordingInstallerEventObserver()
      val secondResult = service.applyWithEvents(applyOptions(config), observer)

      assert(secondResult.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      assert(secondResult.skippedTools == 1)
      assert(secondResult.terminalResults.isEmpty)
      assert(secondResult.lines == Vector(
        "skipped alpha: already installed (1.0.0, checksum unchanged)"
      ))
      assert(observer.events.exists:
        case InstallerEvent.ToolSkipped(
              named("alpha"),
              "already installed (1.0.0, checksum unchanged)",
              None,
              _
            ) => true
        case _ => false)
      assert(observer.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Succeeded, 0, 0, 1, None, _, _) => true
        case _                                                                         => false)

    test("apply with reset-state skips already-installed matching version and checksum"):
      val tempRoot = tempDirectory("meta-reset-state-skip")
      val bytes    = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val config   = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", Some(sha256(bytes)), stateFile = Some("run.state.json"))
      )
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      val observer    = RecordingInstallerEventObserver()
      val resetResult = service.applyWithEvents(
        applyOptions(config).copy(resetState = ResetState.Enabled),
        observer
      )

      assert(resetResult.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      assert(resetResult.skippedTools == 1)
      assert(resetResult.lines == Vector(
        "skipped alpha: already installed (1.0.0, checksum unchanged)"
      ))
      assert(observer.events.exists:
        case InstallerEvent.ToolSkipped(
              named("alpha"),
              "already installed (1.0.0, checksum unchanged)",
              Some(path),
              _
            ) => path.endsWith("run.state.json")
        case _ => false)

    test(
      "tampering with installed binary invalidates checksum and triggers reinstall without state"
    ):
      val tempRoot  = tempDirectory("meta-tamper-no-state")
      val bytes     = "clean-binary".getBytes(StandardCharsets.UTF_8)
      val config    = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      val binary = tempRoot.resolve("apps/alpha/bin/alpha")
      Files.writeString(binary, "tampered-binary")

      val second = service.apply(applyOptions(config))

      assert(second.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(second.skippedTools == 0)
      assert(Files.readString(binary) == "clean-binary")

    test("tampering with installed binary invalidates state-file skip and triggers reinstall"):
      val tempRoot = tempDirectory("meta-tamper-state")
      val bytes    = "clean-binary".getBytes(StandardCharsets.UTF_8)
      val config   = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("tamper.state.json"))
      )
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      val binary = tempRoot.resolve("apps/alpha/bin/alpha")
      Files.writeString(binary, "tampered-binary")

      val second = service.apply(applyOptions(config))

      assert(second.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(second.skippedTools == 0)
      assert(second.lines.exists(_.contains("installed alpha")))
      assert(Files.readString(binary) == "clean-binary")

    test("changing version in manifest triggers reinstall and updates metadata files"):
      val tempRoot  = tempDirectory("meta-version-upgrade")
      val v1Bytes   = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val v2Bytes   = "alpha-v2".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient:
        case "https://example.invalid/alpha-1.0.0" => Right(v1Bytes)
        case "https://example.invalid/alpha-2.0.0" => Right(v2Bytes)
        case other                                 => Left(s"unexpected $other")
      val service = statefulService(tempRoot, downloads)

      val configV1 = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      assert(service.apply(applyOptions(configV1)).status == InstallerRunStatus.Succeeded)

      val configV2 = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "2.0.0"))
      val upgrade  = service.apply(applyOptions(configV2))

      assert(upgrade.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(upgrade.skippedTools == 0)
      val installDir = tempRoot.resolve("apps/alpha")
      assert(Files.readString(installDir.resolve("bin/alpha")) == "alpha-v2")
      assert(Files.readString(installDir.resolve(InstalledMetadata.versionFileName)) == "2.0.0\n")
      val updated =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected updated metadata"))
      assert(updated.version == "2.0.0")
      assert(updated.artifactSha256 == digest(sha256(v2Bytes)))
      assert(NioInstalledMetadataStore.verifyChecksums(installDir, updated))

    test("changing configured checksum triggers reinstall even when version string is unchanged"):
      val tempRoot  = tempDirectory("meta-checksum-change")
      val v1Bytes   = "payload-one".getBytes(StandardCharsets.UTF_8)
      val v2Bytes   = "payload-two".getBytes(StandardCharsets.UTF_8)
      var current   = v1Bytes
      val downloads = CountingDownloadClient(_ => Right(current))
      val service   = statefulService(tempRoot, downloads)
      val configOne =
        writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0", Some(sha256(v1Bytes))))

      assert(service.apply(applyOptions(configOne)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      current = v2Bytes
      val configTwo =
        writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0", Some(sha256(v2Bytes))))
      val second = service.apply(applyOptions(configTwo))

      assert(second.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(second.skippedTools == 0)
      val installDir = tempRoot.resolve("apps/alpha")
      assert(Files.readString(installDir.resolve("bin/alpha")) == "payload-two")
      val updated =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected updated metadata"))
      assert(updated.artifactSha256 == digest(sha256(v2Bytes)))

    test(
      "DynamicLatestUrl without checksum skips replacement when unchanged and updates when bytes change"
    ):
      val tempRoot  = tempDirectory("meta-dynamic-latest")
      val v1Bytes   = "dynamic-v1".getBytes(StandardCharsets.UTF_8)
      val v2Bytes   = "dynamic-v2".getBytes(StandardCharsets.UTF_8)
      var current   = v1Bytes
      val downloads = CountingDownloadClient(_ => Right(current))
      val service   = statefulService(tempRoot, downloads)
      val config    = writeConfig(tempRoot, dynamicLatestYaml(tempRoot))

      val first = service.apply(applyOptions(config))
      assert(first.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      val installDir = tempRoot.resolve("apps/beta")
      val marker     = installDir.resolve(".untouched-marker")
      Files.writeString(marker, "keep")

      val observer = RecordingInstallerEventObserver()
      val second   = service.applyWithEvents(applyOptions(config), observer)

      assert(second.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(second.skippedTools == 1)
      assert(second.terminalResults.isEmpty)
      assert(Files.exists(marker))
      assert(second.lines == Vector(
        "skipped beta: already installed (dynamic latest-url, checksum unchanged)"
      ))
      assert(observer.events.exists:
        case InstallerEvent.ToolSkipped(
              named("beta"),
              "already installed (dynamic latest-url, checksum unchanged)",
              None,
              _
            ) => true
        case _ => false)
      assert(observer.events.exists:
        case InstallerEvent.Summary(InstallerRunStatus.Succeeded, 0, 0, 1, None, _, _) => true
        case _                                                                         => false)

      current = v2Bytes
      val third = service.apply(applyOptions(config))

      assert(third.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 3)
      assert(third.skippedTools == 0)
      assert(!Files.exists(marker))
      assert(Files.readString(installDir.resolve("bin/beta")) == "dynamic-v2")
      val updated =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected updated metadata"))
      assert(updated.artifactSha256 == digest(sha256(v2Bytes)))

    test("ForceInstalled.Enabled bypasses both on-disk metadata skip and state-file skip"):
      val tempRoot  = tempDirectory("meta-force-installed")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      // Without state file: ForceInstalled.Enabled bypasses on-disk version/checksum skip.
      val noStateConfig = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      assert(service.apply(applyOptions(noStateConfig)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      val forcedNoState = service.apply(
        applyOptions(noStateConfig).copy(forceInstalled = ForceInstalled.Enabled)
      )
      assert(forcedNoState.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(forcedNoState.skippedTools == 0)
      assert(forcedNoState.terminalResults.size == 1)

      // With state file: ForceInstalled.Enabled bypasses state-file skip AND on-disk skip.
      val stateConfig = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("force.state.json"))
      )
      assert(service.apply(applyOptions(stateConfig)).status == InstallerRunStatus.Succeeded)
      val beforeForce = downloads.downloadCount
      val forcedState = service.apply(
        applyOptions(stateConfig).copy(forceInstalled = ForceInstalled.Enabled)
      )
      assert(forcedState.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == beforeForce + 1)
      assert(forcedState.skippedTools == 0)
      assert(forcedState.lines.exists(_.contains("installed alpha")))
      assert(ForceInstalled.fromFlag(true) == ForceInstalled.Enabled)
      assert(ForceInstalled.fromFlag(false) == ForceInstalled.Disabled)

    test("symlinked version or checksum metadata files are refused and trigger clean reinstall"):
      val tempRoot   = tempDirectory("meta-symlink-refuse")
      val stagingDir = Files.createDirectory(tempRoot.resolve("staging"))
      val outside    = tempRoot.resolve("outside-file")
      Files.writeString(outside, "1.0.0\n")
      Files.writeString(stagingDir.resolve("bin-file"), "content")

      // writeToStagingDir refuses symlinked .binstaller-version
      val symVersion = stagingDir.resolve(InstalledMetadata.versionFileName)
      Files.createSymbolicLink(symVersion, outside)
      assert(NioInstalledMetadataStore.writeToStagingDir(
        stagingDir,
        "1.0.0",
        Sha256Digest.trusted("a" * 64),
        Sha256Digest.trusted("b" * 64)
      ).isLeft)
      Files.delete(symVersion)

      // writeToStagingDir refuses symlinked .binstaller-checksum
      val symChecksum = stagingDir.resolve(InstalledMetadata.checksumFileName)
      Files.createSymbolicLink(symChecksum, outside)
      assert(NioInstalledMetadataStore.writeToStagingDir(
        stagingDir,
        "1.0.0",
        Sha256Digest.trusted("a" * 64),
        Sha256Digest.trusted("b" * 64)
      ).isLeft)
      Files.delete(symChecksum)

      // Integration: symlinked metadata in live installDir triggers clean reinstall (with state).
      val bytes     = "alpha-clean".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)
      val config    = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("symlink-meta.state.json"))
      )
      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      val installDir = tempRoot.resolve("apps/alpha")
      val liveVer    = installDir.resolve(InstalledMetadata.versionFileName)
      Files.delete(liveVer)
      Files.createSymbolicLink(liveVer, outside)
      assert(NioInstalledMetadataStore.readVersion(installDir).isEmpty)
      assert(NioInstalledMetadataStore.read(installDir).isEmpty)

      val reinstallAfterVerSymlink = service.apply(applyOptions(config))
      assert(reinstallAfterVerSymlink.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(reinstallAfterVerSymlink.skippedTools == 0)
      assert(!Files.isSymbolicLink(liveVer))
      assert(Files.isRegularFile(liveVer, LinkOption.NOFOLLOW_LINKS))

      // Same check for symlinked .binstaller-checksum
      val liveSum     = installDir.resolve(InstalledMetadata.checksumFileName)
      val realSumCopy = tempRoot.resolve("copied-checksum")
      Files.copy(liveSum, realSumCopy)
      Files.delete(liveSum)
      Files.createSymbolicLink(liveSum, realSumCopy)
      assert(NioInstalledMetadataStore.read(installDir).isEmpty)

      val reinstallAfterSumSymlink = service.apply(applyOptions(config))
      assert(reinstallAfterSumSymlink.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 3)
      assert(reinstallAfterSumSymlink.skippedTools == 0)
      assert(!Files.isSymbolicLink(liveSum))
      assert(Files.isRegularFile(liveSum, LinkOption.NOFOLLOW_LINKS))

    test(
      "dangling symlinks at metadata paths fail closed under stateful resume and trigger clean reinstall"
    ):
      val tempRoot  = tempDirectory("meta-dangling-symlink")
      val bytes     = "alpha-clean".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)
      val yaml   = pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("dangling-meta.state.json"))
      val config = writeConfig(tempRoot, yaml)
      val tool   = onlyTool(resolve(yaml))

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      val installDir = tempRoot.resolve("apps/alpha")

      // 1) Dangling symlink at .binstaller-version must be detected (NOFOLLOW_LINKS), must not
      //    take the legacy no-metadata skip branch, and must reinstall cleanly.
      val liveVer          = installDir.resolve(InstalledMetadata.versionFileName)
      val missingVerTarget = tempRoot.resolve("nonexistent-version-target")
      assert(!Files.exists(missingVerTarget, LinkOption.NOFOLLOW_LINKS))
      Files.delete(liveVer)
      Files.createSymbolicLink(liveVer, missingVerTarget)
      assert(Files.isSymbolicLink(liveVer))
      assert(!Files.exists(liveVer))
      assert(NioInstalledMetadataStore.hasAnyMetadataFile(installDir))
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))

      val afterVerDangling = service.apply(applyOptions(config))
      assert(afterVerDangling.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(afterVerDangling.skippedTools == 0)
      assert(!Files.isSymbolicLink(liveVer))
      assert(Files.isRegularFile(liveVer, LinkOption.NOFOLLOW_LINKS))

      // 2) Dangling symlink at .binstaller-checksum must likewise fail closed and reinstall cleanly.
      val liveSum          = installDir.resolve(InstalledMetadata.checksumFileName)
      val missingSumTarget = tempRoot.resolve("nonexistent-checksum-target")
      assert(!Files.exists(missingSumTarget, LinkOption.NOFOLLOW_LINKS))
      Files.delete(liveSum)
      Files.createSymbolicLink(liveSum, missingSumTarget)
      assert(Files.isSymbolicLink(liveSum))
      assert(!Files.exists(liveSum))
      assert(NioInstalledMetadataStore.hasAnyMetadataFile(installDir))
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))

      val afterSumDangling = service.apply(applyOptions(config))
      assert(afterSumDangling.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 3)
      assert(afterSumDangling.skippedTools == 0)
      assert(!Files.isSymbolicLink(liveSum))
      assert(Files.isRegularFile(liveSum, LinkOption.NOFOLLOW_LINKS))

      // 3) Once regular metadata is restored, the next stateful apply skips cleanly.
      val resumed = service.apply(applyOptions(config))
      assert(resumed.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 3)
      assert(resumed.skippedTools == 1)

    test("streaming checksum reader round-trips checksum files larger than 1 MiB"):
      val tempRoot   = tempDirectory("meta-large-checksum")
      val installDir = Files.createDirectory(tempRoot.resolve("zig"))
      val artifact   = Sha256Digest.trusted("a" * 64)
      val entryHash  = Sha256Digest.trusted("b" * 64)
      // 12,000 entries * ~100 bytes each ≈ 1.2 MiB (> previous 1 MiB cap)
      val entries = (0 until 12_000).map: idx =>
        InstalledFileChecksum(f"lib/std/module/submodule/file_$idx%06d.zig", entryHash)
      .toVector
      val rendered = InstalledMetadata.renderChecksumFile(artifact, entries)
      assert(rendered.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024)
      Files.writeString(
        installDir.resolve(InstalledMetadata.versionFileName),
        InstalledMetadata.renderVersionFile("0.15.2")
      )
      Files.writeString(installDir.resolve(InstalledMetadata.checksumFileName), rendered)

      val loaded =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected >1 MiB metadata"))
      assert(loaded.version == "0.15.2")
      assert(loaded.artifactSha256 == artifact)
      assert(loaded.fileChecksums.size == 12_000)

    test(
      "installed verification rejects symlinked installDir, symlinked executables, and uncovered executables"
    ):
      val tempRoot  = tempDirectory("meta-symlink-coverage")
      val realDir   = Files.createDirectory(tempRoot.resolve("real-alpha"))
      val binDir    = Files.createDirectory(realDir.resolve("bin"))
      val execFile  = Files.writeString(binDir.resolve("alpha"), "real-binary")
      val extraFile = Files.writeString(binDir.resolve("extra"), "extra-file")
      val artifact  = Sha256Digest.trusted("a" * 64)
      val tool      = directTool(realDir)
      val _         = seedInstalledMetadata(realDir, tool, artifact)

      // 1) Symlinked installDir itself is refused by NioInstalledMetadataStore.read/readVersion/verifyChecksums.
      val symDir = tempRoot.resolve("sym-alpha")
      Files.createSymbolicLink(symDir, realDir)
      assert(NioInstalledMetadataStore.readVersion(symDir).isEmpty)
      assert(NioInstalledMetadataStore.read(symDir).isEmpty)
      val realMeta =
        NioInstalledMetadataStore.read(realDir).getOrElse(abort("expected real metadata"))
      assert(!NioInstalledMetadataStore.verifyChecksums(symDir, realMeta))

      // 2) Symlinked executable is rejected by InstallFileSystem.isRegularFile & verifyExecutablesUnder.
      val outsideBin = Files.writeString(tempRoot.resolve("outside-bin"), "outside")
      Files.delete(execFile)
      Files.createSymbolicLink(execFile, outsideBin)
      assert(!InstallFileSystem.nio.isRegularFile(execFile))
      assert(InstalledToolProbe.verifyExecutablesUnder(tool, realDir, InstallFileSystem.nio).isLeft)

      // 3) Restoring real executable but omitting it from .binstaller-checksum fails pre-download skip.
      Files.delete(execFile)
      Files.writeString(execFile, "real-binary")
      assert(InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))
      val onlyExtraChecksum = InstalledMetadata.renderChecksumFile(
        artifact,
        Vector(InstalledFileChecksum(
          "bin/extra",
          Sha256Digest.trusted(sha256(Files.readAllBytes(extraFile)))
        )),
        Some(InstalledMetadata.installSpecSha256For(tool))
      )
      Files.writeString(realDir.resolve(InstalledMetadata.checksumFileName), onlyExtraChecksum)
      assert(!InstalledToolProbe.isPreDownloadUpToDate(tool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))

    test("Sha256.digestStream supports custom limit-exceeded messages"):
      val res = Sha256.digestStream(
        java.io.ByteArrayInputStream("12345".getBytes(StandardCharsets.UTF_8)),
        maxBytes = 4L,
        onLimitExceeded =
          (actual, limit) => s"installed file size $actual exceeds max allowed $limit bytes"
      )
      assert(res == Left("installed file size 5 exceeds max allowed 4 bytes"))

    test(
      "verifyChecksums rejects symlinked binary, symlinked parent dir, and file replaced by dir"
    ):
      val tempRoot  = tempDirectory("meta-verify-adversarial")
      val bytes     = "alpha-same-hash".getBytes(StandardCharsets.UTF_8)
      val config    = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      val installDir = tempRoot.resolve("apps/alpha")
      val binDir     = installDir.resolve("bin")
      val binary     = binDir.resolve("alpha")
      val metadata   =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected metadata"))

      // 1) Replace bin/alpha with a symlink pointing to an external file with identical SHA-256.
      val externalCopy = tempRoot.resolve("external-alpha")
      Files.write(externalCopy, bytes)
      Files.delete(binary)
      Files.createSymbolicLink(binary, externalCopy)
      assert(!NioInstalledMetadataStore.verifyChecksums(installDir, metadata))
      val afterFileSymlink = service.apply(applyOptions(config))
      assert(afterFileSymlink.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(afterFileSymlink.skippedTools == 0)
      assert(Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS))

      // 2) Replace bin/ with a symlink to an external directory holding a same-SHA256 binary.
      val externalBinDir = Files.createDirectory(tempRoot.resolve("external-bin"))
      Files.write(externalBinDir.resolve("alpha"), bytes)
      val _ = SafePaths.deleteRecursively(binDir)
      Files.createSymbolicLink(binDir, externalBinDir)
      val refreshedMeta =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected metadata"))
      assert(!NioInstalledMetadataStore.verifyChecksums(installDir, refreshedMeta))
      val afterDirSymlink = service.apply(applyOptions(config))
      assert(afterDirSymlink.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 3)
      assert(afterDirSymlink.skippedTools == 0)
      assert(!Files.isSymbolicLink(binDir))
      assert(Files.isDirectory(binDir, LinkOption.NOFOLLOW_LINKS))
      assert(Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS))

      // 3) Replace tracked regular file bin/alpha with a directory.
      Files.delete(binary)
      Files.createDirectory(binary)
      val latestMeta =
        NioInstalledMetadataStore.read(installDir).getOrElse(abort("expected metadata"))
      assert(!NioInstalledMetadataStore.verifyChecksums(installDir, latestMeta))
      val afterReplacedByDir = service.apply(applyOptions(config))
      assert(afterReplacedByDir.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 4)
      assert(afterReplacedByDir.skippedTools == 0)
      assert(Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS))

    test("oversized and invalid UTF-8 metadata files are rejected and trigger reinstall"):
      val tempRoot  = tempDirectory("meta-size-and-utf8")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val config    = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      val installDir   = tempRoot.resolve("apps/alpha")
      val versionFile  = installDir.resolve(InstalledMetadata.versionFileName)
      val checksumFile = installDir.resolve(InstalledMetadata.checksumFileName)

      // Oversized .binstaller-version (> 64 KiB)
      Files.write(versionFile, Array.fill[Byte](64 * 1024 + 1)('1'.toByte))
      assert(NioInstalledMetadataStore.readVersion(installDir).isEmpty)
      assert(NioInstalledMetadataStore.read(installDir).isEmpty)
      assert(service.apply(applyOptions(config)).skippedTools == 0)
      assert(downloads.downloadCount == 2)

      // Invalid UTF-8 in .binstaller-version
      Files.write(versionFile, Array[Byte](0xff.toByte, 0xfe.toByte, '\n'.toByte))
      assert(NioInstalledMetadataStore.readVersion(installDir).isEmpty)
      assert(NioInstalledMetadataStore.read(installDir).isEmpty)
      assert(service.apply(applyOptions(config)).skippedTools == 0)
      assert(downloads.downloadCount == 3)

      // Invalid UTF-8 in .binstaller-checksum
      val invalidUtf8Checksum =
        s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  bin/".getBytes(StandardCharsets.UTF_8) ++
          Array[Byte](0xff.toByte, 0xfe.toByte, '\n'.toByte)
      Files.write(checksumFile, invalidUtf8Checksum)
      assert(NioInstalledMetadataStore.read(installDir).isEmpty)
      assert(service.apply(applyOptions(config)).skippedTools == 0)
      assert(downloads.downloadCount == 4)

      // Oversized .binstaller-checksum (> 16 MiB)
      val oversizedDir = Files.createDirectory(tempRoot.resolve("oversized-checksum"))
      Files.writeString(oversizedDir.resolve(InstalledMetadata.versionFileName), "1.0.0\n")
      val oversizedChecksum = oversizedDir.resolve(InstalledMetadata.checksumFileName)
      scala.util.Using.resource(Files.newOutputStream(oversizedChecksum)): out =>
        out.write(s"# binstaller-checksum v1\n# artifact-sha256: ${"a" * 64}\n".getBytes(
          StandardCharsets.UTF_8
        ))
        val commentChunk = ("#" + ("x" * 1022) + "\n").getBytes(StandardCharsets.UTF_8)
        var written      = 0L
        while written <= 16L * 1024L * 1024L do
          out.write(commentChunk)
          written += commentChunk.length.toLong
        out.write(s"${"b" * 64}  bin/alpha\n".getBytes(StandardCharsets.UTF_8))
      assert(NioInstalledMetadataStore.read(oversizedDir).isEmpty)

    test("parseChecksumFile handles binary mode, escaped lines, and rejects malformed escapes"):
      val aHex = "a" * 64
      val bHex = "b" * 64
      val a    = digest(aHex)
      val b    = digest(bHex)

      // Binary mode ' *' separator
      assert(
        InstalledMetadata.parseChecksumFile(s"# artifact-sha256: $aHex\n$bHex *bin/alpha\n") ==
          Some(a -> Vector(InstalledFileChecksum("bin/alpha", b)))
      )
      // Valid '\'-prefixed line with text and binary separators
      assert(
        InstalledMetadata.parseChecksumFile(s"# artifact-sha256: $aHex\n\\$bHex  bin/alpha\n") ==
          Some(a -> Vector(InstalledFileChecksum("bin/alpha", b)))
      )
      assert(
        InstalledMetadata.parseChecksumFile(s"# artifact-sha256: $aHex\n\\$bHex *bin/alpha\n") ==
          Some(a -> Vector(InstalledFileChecksum("bin/alpha", b)))
      )
      // Rendered lines containing backslashes/control chars are rejected by RelativeInstallPath
      val escapedSpecial = InstalledMetadata.renderChecksumFile(
        a,
        Vector(InstalledFileChecksum("dir\\name\nline\rcr", b))
      )
      assert(InstalledMetadata.parseChecksumFile(escapedSpecial).isEmpty)
      // Malformed escape sequence (\x) and trailing backslash
      assert(
        InstalledMetadata.parseChecksumFile(s"# artifact-sha256: $aHex\n\\$bHex  bin/\\xalpha\n")
          .isEmpty
      )
      assert(
        InstalledMetadata.parseChecksumFile(s"# artifact-sha256: $aHex\n\\$bHex  bin/alpha\\\n")
          .isEmpty
      )
      // Missing space after '# artifact-sha256:'
      assert(
        InstalledMetadata.parseChecksumFile(s"# artifact-sha256:$aHex\n$bHex  bin/alpha\n").isEmpty
      )

    test("metadata skip verifies local symlinks, accepts relative targets, and repairs drift"):
      val tempRoot  = tempDirectory("meta-symlink-drift")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)
      val config    = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", symlinks = Vector("bin/a" -> "bin/alpha"))
      )

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      val installDir = tempRoot.resolve("apps/alpha")
      val linkPath   = installDir.resolve("bin/a")
      assert(Files.isSymbolicLink(linkPath))

      // Intact symlink skips with 0 downloads.
      val second = service.apply(applyOptions(config))
      assert(second.status == InstallerRunStatus.Succeeded)
      assert(second.skippedTools == 1)
      assert(downloads.downloadCount == 1)

      // Relative symlink resolving to the same target still counts as up-to-date.
      Files.delete(linkPath)
      Files.createSymbolicLink(linkPath, Path.of("alpha"))
      val withRelative = service.apply(applyOptions(config))
      assert(withRelative.status == InstallerRunStatus.Succeeded)
      assert(withRelative.skippedTools == 1)
      assert(downloads.downloadCount == 1)

      // Missing symlink triggers reinstall and restores the link.
      Files.delete(linkPath)
      val afterDelete = service.apply(applyOptions(config))
      assert(afterDelete.status == InstallerRunStatus.Succeeded)
      assert(afterDelete.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.isSymbolicLink(linkPath))

      // Drifted symlink target triggers reinstall and restores the expected target.
      Files.delete(linkPath)
      Files.createSymbolicLink(linkPath, installDir.resolve("bin/other"))
      val afterDrift = service.apply(applyOptions(config))
      assert(afterDrift.status == InstallerRunStatus.Succeeded)
      assert(afterDrift.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(Files.readSymbolicLink(linkPath) == installDir.toAbsolutePath.normalize().resolve(
        "bin/alpha"
      ))

      // Post-download dynamic skip also repairs a missing symlink rather than skipping.
      val dynBytes     = "beta-dyn".getBytes(StandardCharsets.UTF_8)
      val dynDownloads = CountingDownloadClient(_ => Right(dynBytes))
      val dynService   = statefulService(tempRoot, dynDownloads)
      val dynConfig    = tempRoot.resolve("dynamic-symlink.yaml")
      Files.writeString(
        dynConfig,
        dynamicLatestYaml(tempRoot, symlinks = Vector("bin/b" -> "bin/beta"))
      )
      assert(dynService.apply(applyOptions(dynConfig)).status == InstallerRunStatus.Succeeded)
      val dynLink = tempRoot.resolve("apps/beta/bin/b")
      assert(Files.isSymbolicLink(dynLink))
      assert(dynService.apply(applyOptions(dynConfig)).skippedTools == 1)
      Files.delete(dynLink)
      val dynRepair = dynService.apply(applyOptions(dynConfig))
      assert(dynRepair.status == InstallerRunStatus.Succeeded)
      assert(dynRepair.skippedTools == 0)
      assert(Files.isSymbolicLink(dynLink))

    test("checksummed DynamicLatestUrl skips pre-download and ForceInstalled replaces dynamic"):
      val tempRoot  = tempDirectory("meta-dynamic-checksum-force")
      val bytes     = "dynamic-pinned-bytes".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      // DynamicLatestUrl with configured checksum skips pre-download with 0 downloads.
      val checksummedConfig = writeConfig(
        tempRoot,
        dynamicLatestYaml(tempRoot, checksumHex = Some(sha256(bytes)))
      )
      assert(service.apply(applyOptions(checksummedConfig)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      val preSkipped = service.apply(applyOptions(checksummedConfig))
      assert(preSkipped.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      assert(preSkipped.skippedTools == 1)
      assert(preSkipped.lines == Vector(
        "skipped beta: already installed (dynamic latest-url, checksum unchanged)"
      ))

      // ForceInstalled.Enabled bypasses post-download skip for an unchanged unchecksummed dynamic tool.
      val unchecksummedConfig = tempRoot.resolve("dynamic-unchecksummed.yaml")
      Files.writeString(unchecksummedConfig, dynamicLatestYaml(tempRoot))
      val marker = tempRoot.resolve("apps/beta/.untouched-marker")
      Files.writeString(marker, "keep")
      val forced = service.apply(
        applyOptions(unchecksummedConfig).copy(forceInstalled = ForceInstalled.Enabled)
      )
      assert(forced.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(forced.skippedTools == 0)
      assert(forced.terminalResults.size == 1)
      assert(!Files.exists(marker))

    test(
      "state resume preserves legacy no-metadata skip but reinstalls on partial or corrupt metadata"
    ):
      val tempRoot  = tempDirectory("meta-state-legacy-partial")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)
      val config    = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("legacy.state.json"))
      )

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      val installDir   = tempRoot.resolve("apps/alpha")
      val versionFile  = installDir.resolve(InstalledMetadata.versionFileName)
      val checksumFile = installDir.resolve(InstalledMetadata.checksumFileName)

      // 1) Legacy install lacking both metadata files keeps state-resume skip.
      Files.delete(versionFile)
      Files.delete(checksumFile)
      val legacySkip = service.apply(applyOptions(config))
      assert(legacySkip.status == InstallerRunStatus.Succeeded)
      assert(legacySkip.skippedTools == 1)
      assert(downloads.downloadCount == 1)

      // 2) Only .binstaller-version present (partial metadata) invalidates state skip.
      Files.writeString(versionFile, "1.0.0\n")
      val partialVerOnly = service.apply(applyOptions(config))
      assert(partialVerOnly.status == InstallerRunStatus.Succeeded)
      assert(partialVerOnly.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.isRegularFile(checksumFile, LinkOption.NOFOLLOW_LINKS))

      // 3) Only .binstaller-checksum present (partial metadata) invalidates state skip.
      Files.delete(versionFile)
      val partialSumOnly = service.apply(applyOptions(config))
      assert(partialSumOnly.status == InstallerRunStatus.Succeeded)
      assert(partialSumOnly.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(Files.isRegularFile(versionFile, LinkOption.NOFOLLOW_LINKS))

      // 4) Corrupted .binstaller-checksum under state resume triggers reinstall.
      Files.writeString(checksumFile, "corrupted-checksum-contents\n")
      val corruptSum = service.apply(applyOptions(config))
      assert(corruptSum.status == InstallerRunStatus.Succeeded)
      assert(corruptSum.skippedTools == 0)
      assert(downloads.downloadCount == 4)
      assert(NioInstalledMetadataStore.read(installDir).isDefined)

    test(
      "SafePaths memoized hasSymlinkParent never walks above normalizedRoot when resolved == root"
    ):
      val tempRoot = tempDirectory("safe-paths-root-eq")
      val realDir  = Files.createDirectory(tempRoot.resolve("real"))
      val linkDir  = Files.createSymbolicLink(tempRoot.resolve("link-parent"), realDir)
      val root  = Files.createDirectory(linkDir.resolve("install-root")).toAbsolutePath.normalize()
      val cache = scala.collection.mutable.HashSet.empty[Path]
      assert(!SafePaths.hasSymlinkSegment(root, root))
      assert(!SafePaths.hasSymlinkParent(root, root, cache))
      assert(cache.isEmpty)

    test(
      "InstalledToolProbe rejects symlinked installDir, unreadable symlinks, and symlinked local-symlink parents"
    ):
      val tempRoot = tempDirectory("probe-symlinks")
      val realDir  = Files.createDirectory(tempRoot.resolve("real-target"))
      val realBin  = realDir.resolve("bin/alpha")
      Files.createDirectories(realBin.getParent)
      Files.writeString(realBin, "bin")

      // 1) Symlinked installDir is rejected by verifyExecutablesUnder and metadataConsistentIfPresent.
      val symlinkInstallDir = Files.createSymbolicLink(tempRoot.resolve("apps-alpha"), realDir)
      val toolAtSymlink     = directTool(symlinkInstallDir)
      assert(InstalledToolProbe.verifyExecutablesUnder(
        toolAtSymlink,
        symlinkInstallDir,
        InstallFileSystem.nio
      ).isLeft)
      assert(!InstalledToolProbe.metadataConsistentIfPresent(toolAtSymlink, InstallFileSystem.nio))

      // 2) Unreadable symlink segment (isSymbolicLink == true, symlinkTarget == None) fails closed.
      val dirWithLink = Files.createDirectory(tempRoot.resolve("unreadable-link"))
      val binDir      = Files.createDirectory(dirWithLink.resolve("bin"))
      Files.writeString(binDir.resolve("alpha"), "bin")
      val unreadableFs = new NioInstallFileSystemImpl(_ => ()):
        override def isSymbolicLink(path: Path): Boolean = path.toAbsolutePath.normalize() ==
          binDir.toAbsolutePath.normalize()
        override def symlinkTarget(path: Path): Option[Path] = None
      assert(InstalledToolProbe.verifyExecutablesUnder(
        directTool(dirWithLink),
        dirWithLink,
        unreadableFs
      ).isLeft)

      // 3) Symlinked parent for a local symlink fails symlinksMatch even when target matches.
      val localRoot = Files.createDirectory(tempRoot.resolve("local-root"))
      val realSub   = Files.createDirectory(localRoot.resolve("real-sub"))
      Files.writeString(realSub.resolve("alpha"), "bin")
      val symSub = Files.createSymbolicLink(localRoot.resolve("sym-sub"), realSub)
      Files.createSymbolicLink(
        realSub.resolve("alias"),
        realSub.resolve("alpha").toAbsolutePath.normalize()
      )
      val symTool = directTool(
        localRoot,
        symlinks = Vector(ResolvedSymlink(
          "sym-sub/alias",
          "real-sub/alpha",
          binstaller.config.SymlinkPrivilege.User
        ))
      )
      assert(!InstalledToolProbe.symlinksMatch(symTool, InstallFileSystem.nio))
      assert(symSub.toAbsolutePath.normalize().startsWith(localRoot.toAbsolutePath.normalize()))

    test("InstalledToolProbe checks declared archive.extract.files for metadata coverage"):
      val tempRoot   = tempDirectory("probe-archive-files")
      val installDir = Files.createDirectory(tempRoot.resolve("apps-archive"))
      val binFile    = installDir.resolve("bin/alpha")
      Files.createDirectories(binFile.getParent)
      Files.writeString(binFile, "bin")
      val _ = Files.setPosixFilePermissions(binFile, PosixFilePermissions.fromString("rwxr-xr-x"))
      val artifactSha = Sha256Digest.trusted("a" * 64)
      val archive     = ResolvedArchive(
        binstaller.config.ArchiveSpec(
          binstaller.config.ArchiveType.Zip,
          binstaller.config.ArchiveExtract(
            Vector(
              binstaller.config.ExtractMapping("pkg/alpha", "bin/alpha"),
              binstaller.config.ExtractMapping("pkg/extra.conf", "share/extra.conf")
            ),
            Vector.empty
          )
        ),
        Vector(
          ResolvedExtractMapping("pkg/alpha", "bin/alpha"),
          ResolvedExtractMapping("pkg/extra.conf", "share/extra.conf")
        ),
        Vector.empty
      )
      val tool = directTool(installDir).copy(
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload(
          "https://example.invalid/alpha.zip",
          "alpha.zip",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          Some(archive)
        )
      )
      val _         = seedInstalledMetadata(installDir, tool, artifactSha)
      val extraConf = installDir.resolve("share/extra.conf")
      Files.createDirectories(extraConf.getParent)
      Files.writeString(extraConf, "conf")
      // share/extra.conf is declared in archive.extract.files but missing from metadata -> must not skip.
      assert(!InstalledToolProbe.isPreDownloadUpToDate(tool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.isPostDownloadUpToDate(tool, artifactSha, InstallFileSystem.nio))

      // Control: once the metadata covers share/extra.conf, the same tool skips.
      Files.delete(installDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(installDir.resolve(InstalledMetadata.checksumFileName))
      val _ = seedInstalledMetadata(installDir, tool, artifactSha)
      assert(InstalledToolProbe.isPreDownloadUpToDate(tool, InstallFileSystem.nio))

    test(
      "StagedReplacement isolates throwing onWarning, skips symlink mtime, and normalizes local symlink path"
    ):
      val tempRoot = tempDirectory("fs-hardening")
      val appsDir  = Files.createDirectory(tempRoot.resolve("apps"))
      val external = Files.createDirectory(tempRoot.resolve("external-target"))
      val oldMtime =
        java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z"))
      Files.setLastModifiedTime(external, oldMtime)
      val installDir = Files.createSymbolicLink(appsDir.resolve("alpha"), external)
      val stagingDir = Files.createDirectory(appsDir.resolve(".alpha.stage-1"))
      Files.createDirectories(stagingDir.resolve("bin"))
      Files.writeString(stagingDir.resolve("bin/alpha"), "new")

      val warningInvoked = java.util.concurrent.atomic.AtomicBoolean(false)
      val throwingFs     = NioInstallFileSystemImpl: _ =>
        warningInvoked.set(true)
        throw new IllegalStateException("warning sink broke")
      assert(throwingFs.replaceInstall(StagedInstall(stagingDir, installDir)) == Right(()))
      // resetAge must not follow the moved backup symlink to touch external's mtime.
      assert(Files.getLastModifiedTime(external) == oldMtime)

      // Trigger real backup residue so onWarning is actually invoked and its throw is isolated.
      val realInstallDir = appsDir.resolve("beta")
      val oldLocked      = Files.createDirectories(realInstallDir.resolve("locked"))
      val _              = Files.writeString(oldLocked.resolve("keep"), "data")
      val betaStaging    = Files.createDirectory(appsDir.resolve(".beta.stage-1"))
      val _              = Files.writeString(betaStaging.resolve("newfile"), "ok")
      assert(oldLocked.toFile.setWritable(false))
      try
        val cleanupBlocked = !Files.isWritable(oldLocked)
        assert(throwingFs.replaceInstall(StagedInstall(betaStaging, realInstallDir)) == Right(()))
        if cleanupBlocked then assert(warningInvoked.get())
        else
          notVerified(
            "StagedReplacement isolates throwing onWarning",
            "privileged user unlinks inside a read-only directory, so onWarning is not triggered"
          )
      finally
        val _ = oldLocked.toFile.setWritable(true)
        backupsOf(realInstallDir).foreach: dir =>
          val _ = dir.resolve("locked").toFile.setWritable(true)
          val _ = SafePaths.deleteRecursively(dir)

      // createLocalSymlink normalizes path and rejects escaping paths.
      val escape = throwingFs.createLocalSymlink(
        installDir,
        installDir.resolve("bin/../../outside-link"),
        installDir.resolve("bin/alpha")
      )
      assert(escape.isLeft)
      assert(!Files.exists(appsDir.resolve("outside-link"), LinkOption.NOFOLLOW_LINKS))

    test(
      "streaming checksum file writer matches renderChecksumFile and probe handles non-canonical entries"
    ):
      val tempRoot   = tempDirectory("meta-stream-writer")
      val installDir = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      Files.createDirectories(installDir.resolve("bin"))
      Files.createDirectories(installDir.resolve("share"))
      val alphaBin = installDir.resolve("bin/alpha")
      Files.writeString(alphaBin, "alpha-bin")
      val _ = Files.setPosixFilePermissions(alphaBin, PosixFilePermissions.fromString("rwxr-xr-x"))
      Files.writeString(installDir.resolve("share/readme.txt"), "hello")
      val artifactSha = Sha256Digest.trusted("c" * 64)
      val tool        = directTool(installDir).copy(
        version = ResolvedVersion.Concrete("1.2.3"),
        download = directTool(installDir).download.copy(checksum =
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          ))
        )
      )

      val written  = seedInstalledMetadata(installDir, tool, artifactSha)
      val onDisk   = Files.readString(installDir.resolve(InstalledMetadata.checksumFileName))
      val rendered = InstalledMetadata.renderChecksumFile(
        artifactSha,
        written.fileChecksums,
        written.installSpecSha256
      )
      assert(onDisk == rendered)

      // Rewrite checksum file with non-canonical `./bin/alpha` path to verify slow-path matching.
      val binHash      = written.fileChecksums.find(_.relativePath == "bin/alpha").get.sha256
      val nonCanonical = InstalledMetadata.renderChecksumFile(
        artifactSha,
        Vector(InstalledFileChecksum("./bin/alpha", binHash)),
        Some(InstalledMetadata.installSpecSha256For(tool))
      )
      Files.writeString(installDir.resolve(InstalledMetadata.checksumFileName), nonCanonical)
      assert(InstalledToolProbe.isPreDownloadUpToDate(tool, InstallFileSystem.nio))

    test(
      "tampering or deleting a non-executable archive file triggers reinstall and restores content"
    ):
      val tempRoot = tempDirectory("meta-archive-nonexec-tamper")
      val archive  = tarGzArchive(Vector(
        "pkg/alpha"     -> "alpha-exec",
        "pkg/share/doc" -> "original-doc"
      ))
      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: archive-tamper
                    |spec:
                    |  policy:
                    |    appsDir: "$tempRoot/apps"
                    |  vars: {}
                    |  versions:
                    |    alpha: "1.0.0"
                    |  plan:
                    |    - name: alpha
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: alpha
                    |        installDir: "$tempRoot/apps/alpha"
                    |        download:
                    |          url: https://example.invalid/alpha-1.0.0.tar.gz
                    |          filename: alpha-1.0.0.tar.gz
                    |          archive:
                    |            type: tar.gz
                    |            extract:
                    |              files:
                    |                - from: pkg/alpha
                    |                  to: bin/alpha
                    |              directories:
                    |                - from: pkg/share
                    |                  to: share
                    |        executables:
                    |          - path: bin/alpha
                    |""".stripMargin
      val config    = writeConfig(tempRoot, yaml)
      val downloads = CountingDownloadClient(_ => Right(archive))
      val service   = statefulService(tempRoot, downloads)
      val docFile   = tempRoot.resolve("apps/alpha/share/doc")

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      assert(Files.readString(docFile) == "original-doc")

      // Unchanged archive install skips without downloading again.
      val skipped = service.apply(applyOptions(config))
      assert(skipped.status == InstallerRunStatus.Succeeded)
      assert(skipped.skippedTools == 1)
      assert(downloads.downloadCount == 1)

      // 1) Tampering with the non-executable file triggers reinstall and restores it.
      Files.writeString(docFile, "tampered-doc")
      val afterTamper = service.apply(applyOptions(config))
      assert(afterTamper.status == InstallerRunStatus.Succeeded)
      assert(afterTamper.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.readString(docFile) == "original-doc")

      // 2) Deleting the non-executable file triggers reinstall and restores it.
      Files.delete(docFile)
      val afterDelete = service.apply(applyOptions(config))
      assert(afterDelete.status == InstallerRunStatus.Succeeded)
      assert(afterDelete.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(Files.readString(docFile) == "original-doc")

    test(
      "InstalledMetadata rejects symlinked stagingDir, invalid versions, and directories at metadata paths"
    ):
      val tempRoot    = tempDirectory("meta-dir-and-staging-guards")
      val realStage   = Files.createDirectories(tempRoot.resolve("real-stage"))
      val binDir      = Files.createDirectories(realStage.resolve("bin"))
      val _           = Files.writeString(binDir.resolve("alpha"), "bin")
      val symStage    = Files.createSymbolicLink(tempRoot.resolve("sym-stage"), realStage)
      val artifactSha = Sha256Digest.trusted("d" * 64)
      val specSha     = Sha256Digest.trusted("e" * 64)

      // 1) writeToStagingDir rejects symlinked stagingDir.
      val symStageRes =
        NioInstalledMetadataStore.writeToStagingDir(symStage, "1.0.0", artifactSha, specSha)
      assert(symStageRes.left.exists(_.contains("non-symlink directory")))

      // 2) writeToStagingDir rejects invalid versions (blank, newline, NUL).
      Vector("", "   ", "1.0.0\n2.0.0", "1.0.0\u0000").foreach: badVersion =>
        val invalidRes =
          NioInstalledMetadataStore.writeToStagingDir(realStage, badVersion, artifactSha, specSha)
        assert(invalidRes.left.exists(_.contains("invalid version value")))

      // 3) read and readVersion reject directories placed at .binstaller-version / .binstaller-checksum.
      val dirVersionInstall = Files.createDirectories(tempRoot.resolve("dir-version"))
      Files.createDirectory(dirVersionInstall.resolve(InstalledMetadata.versionFileName))
      Files.writeString(
        dirVersionInstall.resolve(InstalledMetadata.checksumFileName),
        InstalledMetadata.renderChecksumFile(
          artifactSha,
          Vector(InstalledFileChecksum("bin/alpha", artifactSha))
        )
      )
      assert(NioInstalledMetadataStore.readVersion(dirVersionInstall).isEmpty)
      assert(NioInstalledMetadataStore.read(dirVersionInstall).isEmpty)

      val dirChecksumInstall = Files.createDirectories(tempRoot.resolve("dir-checksum"))
      Files.writeString(
        dirChecksumInstall.resolve(InstalledMetadata.versionFileName),
        InstalledMetadata.renderVersionFile("1.0.0")
      )
      Files.createDirectory(dirChecksumInstall.resolve(InstalledMetadata.checksumFileName))
      assert(NioInstalledMetadataStore.readVersion(dirChecksumInstall).contains("1.0.0"))
      assert(NioInstalledMetadataStore.read(dirChecksumInstall).isEmpty)

      // 4) writeToStagingDir ignores symlinked files and symlinked directories inside stagingDir
      //    without following them outside.
      val externalDir  = Files.createDirectories(tempRoot.resolve("external-secret-dir"))
      val externalFile = Files.writeString(tempRoot.resolve("external-secret.txt"), "secret-file")
      val _            = Files.writeString(externalDir.resolve("nested.txt"), "secret-dir-file")
      val linkStage    = Files.createDirectories(tempRoot.resolve("stage-with-links"))
      val _            = Files.createDirectories(linkStage.resolve("bin"))
      val _            = Files.writeString(linkStage.resolve("bin/alpha"), "real-alpha")
      val _            = Files.createSymbolicLink(linkStage.resolve("bin/link-file"), externalFile)
      val _            = Files.createSymbolicLink(linkStage.resolve("link-dir"), externalDir)
      val writtenLinks =
        NioInstalledMetadataStore.writeToStagingDir(linkStage, "1.0.0", artifactSha, specSha)
          .getOrElse(abort("expected writeToStagingDir with internal symlinks to succeed"))
      assert(writtenLinks.fileChecksums.map(_.relativePath) == Vector("bin/alpha"))

      // 5) verifyChecksums rejects empty fileChecksums and escaping relative paths even if the
      //    outside target exists with a matching digest.
      assert(!NioInstalledMetadataStore.verifyChecksums(
        linkStage,
        InstalledMetadata("1.0.0", artifactSha, Vector.empty)
      ))
      val externalDigest = digest(sha256("secret-file".getBytes(StandardCharsets.UTF_8)))
      assert(!NioInstalledMetadataStore.verifyChecksums(
        linkStage,
        InstalledMetadata(
          "1.0.0",
          artifactSha,
          Vector(InstalledFileChecksum("../external-secret.txt", externalDigest))
        )
      ))

    test(
      "InstalledToolProbe detects newly added archive.extract.directories and missing or added createDirectories"
    ):
      val tempRoot = tempDirectory("meta-probe-dirs")
      val archive  = tarGzArchive(Vector(
        "pkg/alpha"      -> "alpha-exec",
        "pkg/share/help" -> "help-text"
      ))
      val archiveSha = sha256(archive)

      def manifestYaml(
          extraDirMapping: Boolean,
          createDirs: Vector[String],
          stateFile: Option[String]
      ): String =
        val dirSection =
          if extraDirMapping then
            """              directories:
              |                - from: pkg/share
              |                  to: share""".stripMargin
          else ""
        val createDirsSection =
          if createDirs.isEmpty then ""
          else
            "        createDirectories:\n" +
              createDirs.map(d => s"          - $d").mkString("\n")
        val stateLine = stateFile.map(s => s"    stateFile: \"$s\"").getOrElse("")
        s"""apiVersion: binstaller.io/v1alpha1
           |kind: BinaryDistributionProfile
           |metadata:
           |  name: probe-dirs
           |spec:
           |  policy:
           |    appsDir: "$tempRoot/apps"
           |$stateLine
           |  vars: {}
           |  versions:
           |    alpha: "1.0.0"
           |  plan:
           |    - name: alpha
           |      kind: binary-tool
           |      spec:
           |        versionRef: alpha
           |        installDir: "$tempRoot/apps/alpha"
           |$createDirsSection
           |        download:
           |          url: https://example.invalid/alpha-1.0.0.tar.gz
           |          filename: alpha-1.0.0.tar.gz
           |          checksum:
           |            algorithm: sha256
           |            value: $archiveSha
           |          archive:
           |            type: tar.gz
           |            extract:
           |              files:
           |                - from: pkg/alpha
           |                  to: bin/alpha
           |$dirSection
           |        executables:
           |          - path: bin/alpha
           |""".stripMargin

      val downloads = CountingDownloadClient(_ => Right(archive))
      val service   = statefulService(tempRoot, downloads)

      // 1) Initial install without archive.extract.directories or createDirectories.
      val cfgInitial = writeConfig(tempRoot, manifestYaml(false, Vector.empty, None))
      assert(service.apply(applyOptions(cfgInitial)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      assert(!Files.exists(tempRoot.resolve("apps/alpha/share/help")))

      // 2) Adding archive.extract.directories with unchanged version/checksum must NOT skip.
      val cfgWithArchiveDir = writeConfig(tempRoot, manifestYaml(true, Vector.empty, None))
      val resArchiveDir     = service.apply(applyOptions(cfgWithArchiveDir))
      assert(resArchiveDir.status == InstallerRunStatus.Succeeded)
      assert(resArchiveDir.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.readString(tempRoot.resolve("apps/alpha/share/help")) == "help-text")

      // 3) Adding createDirectories must NOT skip, and deleting a created dir invalidates skip + state resume.
      val stateFile     = "probe-dirs.state.json"
      val cfgWithCreate =
        writeConfig(tempRoot, manifestYaml(true, Vector("var/cache"), Some(stateFile)))
      val resCreate = service.apply(applyOptions(cfgWithCreate))
      assert(resCreate.status == InstallerRunStatus.Succeeded)
      assert(resCreate.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      val cacheDir = tempRoot.resolve("apps/alpha/var/cache")
      assert(Files.isDirectory(cacheDir))

      // Intact -> skips via state resume.
      val resSkip = service.apply(applyOptions(cfgWithCreate))
      assert(resSkip.status == InstallerRunStatus.Succeeded)
      assert(resSkip.skippedTools == 1)
      assert(downloads.downloadCount == 3)

      // Delete created directory -> state resume detects missing createDirectories and reinstalls.
      Files.delete(cacheDir)
      val resReinstall = service.apply(applyOptions(cfgWithCreate))
      assert(resReinstall.status == InstallerRunStatus.Succeeded)
      assert(resReinstall.skippedTools == 0)
      assert(downloads.downloadCount == 4)
      assert(Files.isDirectory(cacheDir))

      // 4) Adversarial createDirectories drift: regular file, direct symlink, and symlinked parent
      //    all invalidate skip and trigger a clean reinstall.
      Files.delete(cacheDir)
      Files.writeString(cacheDir, "not-a-directory")
      val resFileDrift = service.apply(applyOptions(cfgWithCreate))
      assert(resFileDrift.status == InstallerRunStatus.Succeeded)
      assert(resFileDrift.skippedTools == 0)
      assert(downloads.downloadCount == 5)
      assert(Files.isDirectory(cacheDir, LinkOption.NOFOLLOW_LINKS))

      val externalCache = Files.createDirectory(tempRoot.resolve("external-cache"))
      Files.delete(cacheDir)
      Files.createSymbolicLink(cacheDir, externalCache)
      val resSymlinkDir = service.apply(applyOptions(cfgWithCreate))
      assert(resSymlinkDir.status == InstallerRunStatus.Succeeded)
      assert(resSymlinkDir.skippedTools == 0)
      assert(downloads.downloadCount == 6)
      assert(!Files.isSymbolicLink(cacheDir))
      assert(Files.isDirectory(cacheDir, LinkOption.NOFOLLOW_LINKS))

      val externalVar = Files.createDirectories(tempRoot.resolve("external-var/cache")).getParent
      val varDir      = tempRoot.resolve("apps/alpha/var")
      val _           = SafePaths.deleteRecursively(varDir)
      Files.createSymbolicLink(varDir, externalVar)
      val resSymlinkParent = service.apply(applyOptions(cfgWithCreate))
      assert(resSymlinkParent.status == InstallerRunStatus.Succeeded)
      assert(resSymlinkParent.skippedTools == 0)
      assert(downloads.downloadCount == 7)
      assert(!Files.isSymbolicLink(varDir))
      assert(!Files.isSymbolicLink(cacheDir))
      assert(Files.isDirectory(cacheDir, LinkOption.NOFOLLOW_LINKS))

    test(
      "InstalledToolProbe enforces root-mapped archive directories and trailing-slash prefix boundaries"
    ):
      val tempRoot   = tempDirectory("probe-root-and-prefix")
      val installDir = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val binDir     = Files.createDirectories(installDir.resolve("bin"))
      val alphaBin   = binDir.resolve("alpha")
      Files.writeString(alphaBin, "alpha-bin")
      val _ = Files.setPosixFilePermissions(alphaBin, PosixFilePermissions.fromString("rwxr-xr-x"))
      val extraDir = Files.createDirectories(installDir.resolve("share-extra"))
      Files.writeString(extraDir.resolve("file"), "unrelated-prefix")

      val artifactSha = Sha256Digest.trusted("d" * 64)
      val binSha      = digest(sha256("alpha-bin".getBytes(StandardCharsets.UTF_8)))
      val extraSha    = digest(sha256("unrelated-prefix".getBytes(StandardCharsets.UTF_8)))

      // 1) Root-mapped directory (`to: "."`) requires at least one extracted file checksum entry.
      val rootArchive = ResolvedArchive(
        binstaller.config.ArchiveSpec(
          binstaller.config.ArchiveType.TarGz,
          binstaller.config.ArchiveExtract(
            Vector.empty,
            Vector(binstaller.config.ExtractMapping("pkg", "."))
          )
        ),
        Vector.empty,
        Vector(ResolvedExtractMapping("pkg", "."))
      )
      val rootTool = directTool(installDir).copy(
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload(
          "https://example.invalid/alpha.tar.gz",
          "alpha.tar.gz",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          Some(rootArchive)
        ),
        executables = Vector.empty
      )
      // Empty fileChecksums -> fails coverage check even with matching version and artifact digest.
      Files.writeString(
        installDir.resolve(InstalledMetadata.versionFileName),
        InstalledMetadata.renderVersionFile("1.0.0")
      )
      Files.writeString(
        installDir.resolve(InstalledMetadata.checksumFileName),
        InstalledMetadata.renderChecksumFile(
          artifactSha,
          Vector.empty,
          Some(InstalledMetadata.installSpecSha256For(rootTool))
        )
      )
      assert(!InstalledToolProbe.isPreDownloadUpToDate(rootTool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.isPostDownloadUpToDate(
        rootTool,
        artifactSha,
        InstallFileSystem.nio
      ))

      // Non-empty fileChecksums matching on-disk files -> skips cleanly.
      Files.writeString(
        installDir.resolve(InstalledMetadata.checksumFileName),
        InstalledMetadata.renderChecksumFile(
          artifactSha,
          Vector(InstalledFileChecksum("bin/alpha", binSha)),
          Some(InstalledMetadata.installSpecSha256For(rootTool))
        )
      )
      assert(InstalledToolProbe.isPreDownloadUpToDate(rootTool, InstallFileSystem.nio))
      assert(InstalledToolProbe.isPostDownloadUpToDate(
        rootTool,
        artifactSha,
        InstallFileSystem.nio
      ))

      // 2) Directory mapping `to: share` must NOT be satisfied by `share-extra/file`.
      val shareArchive = ResolvedArchive(
        binstaller.config.ArchiveSpec(
          binstaller.config.ArchiveType.TarGz,
          binstaller.config.ArchiveExtract(
            Vector(binstaller.config.ExtractMapping("pkg/alpha", "bin/alpha")),
            Vector(binstaller.config.ExtractMapping("pkg/share", "share"))
          )
        ),
        Vector(ResolvedExtractMapping("pkg/alpha", "bin/alpha")),
        Vector(ResolvedExtractMapping("pkg/share", "share"))
      )
      val shareTool = directTool(installDir).copy(
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload(
          "https://example.invalid/alpha.tar.gz",
          "alpha.tar.gz",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          Some(shareArchive)
        ),
        executables = Vector(ResolvedExecutable("bin/alpha", None))
      )
      Files.writeString(
        installDir.resolve(InstalledMetadata.checksumFileName),
        InstalledMetadata.renderChecksumFile(
          artifactSha,
          Vector(
            InstalledFileChecksum("bin/alpha", binSha),
            InstalledFileChecksum("share-extra/file", extraSha)
          ),
          Some(InstalledMetadata.installSpecSha256For(shareTool))
        )
      )
      assert(!InstalledToolProbe.isPreDownloadUpToDate(shareTool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.isPostDownloadUpToDate(
        shareTool,
        artifactSha,
        InstallFileSystem.nio
      ))

      // Adding an actual file under `share/` satisfies the `share/` directory prefix.
      val shareDir = Files.createDirectories(installDir.resolve("share"))
      Files.writeString(shareDir.resolve("help"), "help-body")
      val helpSha = digest(sha256("help-body".getBytes(StandardCharsets.UTF_8)))
      Files.writeString(
        installDir.resolve(InstalledMetadata.checksumFileName),
        InstalledMetadata.renderChecksumFile(
          artifactSha,
          Vector(
            InstalledFileChecksum("bin/alpha", binSha),
            InstalledFileChecksum("share-extra/file", extraSha),
            InstalledFileChecksum("share/help", helpSha)
          ),
          Some(InstalledMetadata.installSpecSha256For(shareTool))
        )
      )
      assert(InstalledToolProbe.isPreDownloadUpToDate(shareTool, InstallFileSystem.nio))
      assert(InstalledToolProbe.isPostDownloadUpToDate(
        shareTool,
        artifactSha,
        InstallFileSystem.nio
      ))

    test(
      "InstalledToolProbe short-circuits dynamic tools, version mismatches, and missing artifacts before reading or hashing checksums"
    ):
      val tempRoot   = tempDirectory("probe-short-circuit")
      val installDir = tempRoot.resolve("apps/alpha")

      var metadataReads  = 0
      var checksumChecks = 0
      var versionReads   = 0
      var installedVer   = Option("1.0.0")
      var fileExists     = true

      val probeFs = new StubInstallFileSystem:
        override def isRegularFile(path: Path): Boolean              = fileExists
        override def isDirectory(path: Path): Boolean                = true
        override def existsNonSymlink(path: Path): Boolean           = fileExists
        override def readInstalledVersion(dir: Path): Option[String] =
          versionReads += 1
          installedVer
        override def readInstalledMetadata(dir: Path): Option[InstalledMetadata] =
          metadataReads += 1
          None
        override def verifyInstalledChecksums(dir: Path, metadata: InstalledMetadata): Boolean =
          checksumChecks += 1
          true
        override def hasInstalledMetadata(dir: Path): Boolean = true

      // 1) Unchecksummed dynamic latest-URL tool returns false with zero disk I/O.
      val dynamicTool = directTool(installDir).copy(
        version = ResolvedVersion.DynamicLatestUrl(None),
        download = ResolvedDownload("https://example.invalid/alpha", "alpha", None, None)
      )
      assert(!InstalledToolProbe.isPreDownloadUpToDate(dynamicTool, probeFs))
      assert(versionReads == 0 && metadataReads == 0 && checksumChecks == 0)

      // 2) Version mismatch short-circuits on readInstalledVersion without reading checksums.
      installedVer = Some("0.9.0")
      assert(!InstalledToolProbe.isPreDownloadUpToDate(directTool(installDir), probeFs))
      assert(versionReads == 1 && metadataReads == 0 && checksumChecks == 0)

      // 3) Missing executable short-circuits before reading/hashing checksums (pre & post).
      installedVer = Some("1.0.0")
      fileExists = false
      assert(!InstalledToolProbe.isPreDownloadUpToDate(directTool(installDir), probeFs))
      assert(!InstalledToolProbe.isPostDownloadUpToDate(
        directTool(installDir),
        digest("a" * 64),
        probeFs
      ))
      assert(metadataReads == 0 && checksumChecks == 0)

    test(
      "sudo-symlink tool skips without downloading or invoking sudo when intact, and repairs missing or drifted symlinks"
    ):
      val tempRoot   = tempDirectory("meta-sudo-skip-drift")
      val appsDir    = tempRoot.resolve("apps")
      val sudoBinDir = Files.createDirectories(tempRoot.resolve("sudo-bin"))
      val sudoLink   = sudoBinDir.resolve("alpha")
      val installDir = appsDir.resolve("alpha")
      val payload    = "alpha-sudo-bin".getBytes(StandardCharsets.UTF_8)
      val payloadSha = sha256(payload)
      val yaml       = s"""apiVersion: binstaller.io/v1alpha1
                          |kind: BinaryDistributionProfile
                          |metadata:
                          |  name: sudo-skip-drift
                          |spec:
                          |  policy:
                          |    appsDir: "$appsDir"
                          |    allowSudoSymlinks: true
                          |  vars: {}
                          |  versions:
                          |    alpha: "1.0.0"
                          |  plan:
                          |    - name: alpha
                          |      kind: binary-tool
                          |      spec:
                          |        versionRef: alpha
                          |        installDir: "$installDir"
                          |        download:
                          |          url: https://example.invalid/alpha
                          |          filename: alpha
                          |          checksum:
                          |            algorithm: sha256
                          |            value: $payloadSha
                          |        executables:
                          |          - path: bin/alpha
                          |        symlinks:
                          |          - path: "$sudoLink"
                          |            target: bin/alpha
                          |            sudo: true
                          |""".stripMargin
      val config      = writeConfig(tempRoot, yaml)
      val downloads   = CountingDownloadClient(_ => Right(payload))
      val commands    = java.util.concurrent.ConcurrentLinkedQueue[Vector[String]]()
      val credentials = RecordingSudoCredentialProvider(Right(SudoPassword.fromString("secret")))
      val executor    = new CommandExecutor:
        def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
          val _ = commands.add(spec.argv)
          if spec.argv == Vector("sudo", "-n", "true") then
            Left(CommandExecutionError(spec, "password required", Some(1)))
          else
            val targetPath = Path.of(spec.argv(spec.argv.length - 2))
            val linkPath   = Path.of(spec.argv.last)
            val _          = Files.deleteIfExists(linkPath)
            val _          = Files.createSymbolicLink(linkPath, targetPath)
            Right(())
      val service = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(downloads, InstallFileSystem.nio, executor, credentials),
        stateStore = ApplyStateStore.nio(tempRoot)
      )

      // 1) Initial install downloads once, prompts sudo credentials, and creates the sudo symlink.
      val initial = service.apply(applyOptions(config))
      assert(initial.status == InstallerRunStatus.Succeeded)
      assert(initial.skippedTools == 0)
      assert(downloads.downloadCount == 1)
      assert(commands.size() == 2)
      assert(credentials.requests.size == 1)
      assert(Files.readSymbolicLink(sudoLink) ==
        installDir.resolve("bin/alpha").toAbsolutePath.normalize())

      // 2) Second apply skips pre-download with zero downloads, zero sudo commands, and zero prompts.
      val commandsBeforeSkip = commands.size()
      val promptsBeforeSkip  = credentials.requests.size
      val skipped            = service.apply(applyOptions(config))
      assert(skipped.status == InstallerRunStatus.Succeeded)
      assert(skipped.skippedTools == 1)
      assert(downloads.downloadCount == 1)
      assert(commands.size() == commandsBeforeSkip)
      assert(credentials.requests.size == promptsBeforeSkip)

      // 3) Deleting the sudo symlink triggers reinstall and re-invokes sudo ln.
      Files.delete(sudoLink)
      val afterDelete = service.apply(applyOptions(config))
      assert(afterDelete.status == InstallerRunStatus.Succeeded)
      assert(afterDelete.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(commands.size() == commandsBeforeSkip + 2)
      assert(Files.readSymbolicLink(sudoLink) ==
        installDir.resolve("bin/alpha").toAbsolutePath.normalize())

      // 4) Drifting the sudo symlink to a different target triggers reinstall and repairs it.
      val driftedTarget = Files.writeString(tempRoot.resolve("other-bin"), "other")
      Files.delete(sudoLink)
      Files.createSymbolicLink(sudoLink, driftedTarget)
      val afterDrift = service.apply(applyOptions(config))
      assert(afterDrift.status == InstallerRunStatus.Succeeded)
      assert(afterDrift.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(commands.size() == commandsBeforeSkip + 4)
      assert(Files.readSymbolicLink(sudoLink) ==
        installDir.resolve("bin/alpha").toAbsolutePath.normalize())

    test(
      "InstalledToolProbe rejects unvalidated traversal paths from custom InstalledMetadataPort"
    ):
      val tempRoot   = tempDirectory("probe-traversal-bypass")
      val installDir = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val binDir     = Files.createDirectories(installDir.resolve("bin"))
      Files.writeString(binDir.resolve("alpha"), "ok")
      val artifactSha = Sha256Digest.trusted("a" * 64)
      val archive     = ResolvedArchive(
        binstaller.config.ArchiveSpec(
          binstaller.config.ArchiveType.Zip,
          binstaller.config.ArchiveExtract(
            Vector(binstaller.config.ExtractMapping("pkg/alpha", "bin/alpha")),
            Vector(binstaller.config.ExtractMapping("pkg/lib", "lib"))
          )
        ),
        Vector(ResolvedExtractMapping("pkg/alpha", "bin/alpha")),
        Vector(ResolvedExtractMapping("pkg/lib", "lib"))
      )
      val tool = directTool(installDir).copy(
        version = ResolvedVersion.Concrete("1.0.0"),
        download = ResolvedDownload(
          "https://example.invalid/alpha.zip",
          "alpha.zip",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          Some(archive)
        )
      )
      val fakeMeta = InstalledMetadata(
        version = "1.0.0",
        artifactSha256 = artifactSha,
        fileChecksums = Vector(
          InstalledFileChecksum("bin/alpha", artifactSha),
          InstalledFileChecksum("lib/../escape", artifactSha)
        ),
        installSpecSha256 = Some(InstalledMetadata.installSpecSha256For(tool))
      )
      def portReporting(meta: InstalledMetadata): InstallFileSystem =
        new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def hasInstalledMetadata(dir: Path): Boolean                    = true
          override def readInstalledVersion(dir: Path): Option[String]             = Some("1.0.0")
          override def readInstalledMetadata(dir: Path): Option[InstalledMetadata] = Some(meta)
          override def verifyInstalledChecksums(dir: Path, meta: InstalledMetadata): Boolean = true

      assert(!InstalledToolProbe.isPreDownloadUpToDate(tool, portReporting(fakeMeta)))
      assert(!InstalledToolProbe.metadataConsistent(tool, portReporting(fakeMeta)))

      // Control: the same port reporting an entry inside lib/ instead is consistent.
      val insideMeta = fakeMeta.copy(fileChecksums =
        Vector(
          InstalledFileChecksum("bin/alpha", artifactSha),
          InstalledFileChecksum("lib/inside", artifactSha)
        )
      )
      assert(InstalledToolProbe.metadataConsistent(tool, portReporting(insideMeta)))

    test("NioInstalledMetadataStore and Sha256.digestStream respond promptly to interruption"):
      val tempRoot = tempDirectory("metadata-interrupt")
      Files.writeString(tempRoot.resolve("file.bin"), "hello world")

      assertInterruptedOnWorker():
        val _ = NioInstalledMetadataStore.computeFileChecksums(tempRoot)

      assertInterruptedOnWorker():
        val _ = Sha256.digestStream(
          java.io.ByteArrayInputStream("hello world".getBytes(StandardCharsets.UTF_8)),
          1024L
        )

    test("InstalledToolProbe passes normalized installDir paths consistently across probe methods"):
      val tempRoot     = tempDirectory("probe-normalized-path")
      val realDir      = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val unnormalized = s"${tempRoot.toString}/apps/./sub/../alpha"
      val expectedNorm = realDir.toAbsolutePath.normalize()
      val binFile      = Files.createDirectories(realDir.resolve("bin")).resolve("alpha")
      val payloadBytes = "alpha-norm".getBytes(StandardCharsets.UTF_8)
      Files.write(binFile, payloadBytes)
      val _ = Files.setPosixFilePermissions(binFile, PosixFilePermissions.fromString("rwxr-xr-x"))
      val artifactSha = digest(sha256(payloadBytes))
      val tool        = directTool(Path.of(unnormalized)).copy(
        installDir = unnormalized,
        download = ResolvedDownload(
          "https://example.invalid/alpha",
          "alpha",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          None
        )
      )
      val written = seedInstalledMetadata(realDir, tool, artifactSha)

      val observedDirs = scala.collection.mutable.ArrayBuffer.empty[Path]
      val recordingFs  = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def readInstalledVersion(dir: Path): Option[String] =
          val _ = observedDirs += dir
          super.readInstalledVersion(dir)
        override def readInstalledMetadata(dir: Path): Option[InstalledMetadata] =
          val _ = observedDirs += dir
          super.readInstalledMetadata(dir)
        override def verifyInstalledChecksums(dir: Path, meta: InstalledMetadata): Boolean =
          val _ = observedDirs += dir
          super.verifyInstalledChecksums(dir, meta)

      assert(written.version == "1.0.0")
      assert(InstalledToolProbe.isPreDownloadUpToDate(tool, recordingFs))
      assert(InstalledToolProbe.isPostDownloadUpToDate(tool, artifactSha, recordingFs))
      assert(InstalledToolProbe.metadataConsistent(tool, recordingFs))
      assert(InstalledToolProbe.metadataConsistentIfPresent(tool, recordingFs))
      assert(observedDirs.nonEmpty)
      assert(observedDirs.forall(_ == expectedNorm))

    test(
      "InstalledToolProbe.isStatefulInstallPresent short-circuits before full-tree checksum verification when an executable is missing"
    ):
      val tempRoot     = tempDirectory("probe-stateful-short-circuit")
      val installDir   = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val binDir       = Files.createDirectories(installDir.resolve("bin"))
      val exePath      = binDir.resolve("alpha")
      val payloadBytes = "alpha-bin".getBytes(StandardCharsets.UTF_8)
      Files.write(exePath, payloadBytes)
      val artifactSha = digest(sha256(payloadBytes))
      val tool        = directTool(installDir)
      val _           = seedInstalledMetadata(installDir, tool, artifactSha)
      // Delete the executable so artifactsAndLinksPresent fails immediately.
      Files.delete(exePath)

      var metadataReads  = 0
      var checksumChecks = 0
      val countingFs     = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def readInstalledMetadata(dir: Path): Option[InstalledMetadata] =
          metadataReads += 1
          super.readInstalledMetadata(dir)
        override def verifyInstalledChecksums(dir: Path, meta: InstalledMetadata): Boolean =
          checksumChecks += 1
          super.verifyInstalledChecksums(dir, meta)

      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        countingFs,
        InstalledToolProbe.MetadataVerification.Required
      ))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        countingFs,
        InstalledToolProbe.MetadataVerification.IfPresent
      ))
      assert(metadataReads == 0)
      assert(checksumChecks == 0)

    test(
      "executable POSIX mode tightening, damaged permissions, and newly declared archive executables prevent false skips"
    ):
      val tempRoot  = tempDirectory("meta-posix-mode-skip")
      val bytes     = "alpha-mode-bin".getBytes(StandardCharsets.UTF_8)
      val bytesSha  = sha256(bytes)
      val mode0755  = PosixFilePermissions.fromString("rwxr-xr-x")
      val mode0700  = PosixFilePermissions.fromString("rwx------")
      val mode0644  = PosixFilePermissions.fromString("rw-r--r--")
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      def directModeYaml(modeLine: Option[String], stateFile: Option[String]): String =
        val stateEntry = stateFile.map(s => s"    stateFile: \"$s\"").getOrElse("")
        val modeEntry  = modeLine.map(m => s"            mode: \"$m\"").getOrElse("")
        s"""apiVersion: binstaller.io/v1alpha1
           |kind: BinaryDistributionProfile
           |metadata:
           |  name: posix-mode-skip
           |spec:
           |  policy:
           |    appsDir: "$tempRoot/apps"
           |$stateEntry
           |  vars: {}
           |  versions:
           |    alpha: "1.0.0"
           |  plan:
           |    - name: alpha
           |      kind: binary-tool
           |      spec:
           |        versionRef: alpha
           |        installDir: "$tempRoot/apps/alpha"
           |        download:
           |          url: https://example.invalid/alpha-1.0.0
           |          filename: alpha
           |          checksum:
           |            algorithm: sha256
           |            value: $bytesSha
           |        executables:
           |          - path: bin/alpha
           |$modeEntry
           |""".stripMargin

      // 1) Initial install gets default 0755 and skips when unchanged.
      val defaultConfig = writeConfig(tempRoot, directModeYaml(None, None))
      val initial       = service.apply(applyOptions(defaultConfig))
      assert(initial.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      val binary = tempRoot.resolve("apps/alpha/bin/alpha")
      assert(Files.getPosixFilePermissions(binary) == mode0755)
      assert(service.apply(applyOptions(defaultConfig)).skippedTools == 1)
      assert(downloads.downloadCount == 1)

      // 2) Tightening manifest mode from 0755 to 0700 prevents false skip and applies 0700.
      val tightenedConfig = writeConfig(tempRoot, directModeYaml(Some("0700"), None))
      val tightened       = service.apply(applyOptions(tightenedConfig))
      assert(tightened.status == InstallerRunStatus.Succeeded)
      assert(tightened.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.getPosixFilePermissions(binary) == mode0700)
      assert(service.apply(applyOptions(tightenedConfig)).skippedTools == 1)
      assert(downloads.downloadCount == 2)

      // 3) Stripping execute bits (chmod 0644) prevents false skip and restores 0700.
      val _        = Files.setPosixFilePermissions(binary, mode0644)
      val repaired = service.apply(applyOptions(tightenedConfig))
      assert(repaired.status == InstallerRunStatus.Succeeded)
      assert(repaired.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(Files.getPosixFilePermissions(binary) == mode0700)

      // 4) State-resume skip also rejects damaged permissions (chmod 0644) and restores 0755.
      val stateConfig = writeConfig(tempRoot, directModeYaml(None, Some("mode.state.json")))
      val stateFirst  = service.apply(applyOptions(stateConfig))
      assert(stateFirst.status == InstallerRunStatus.Succeeded)
      assert(stateFirst.skippedTools == 0)
      assert(Files.getPosixFilePermissions(binary) == mode0755)
      assert(service.apply(applyOptions(stateConfig)).skippedTools == 1)
      val _           = Files.setPosixFilePermissions(binary, mode0644)
      val stateRepair = service.apply(applyOptions(stateConfig))
      assert(stateRepair.status == InstallerRunStatus.Succeeded)
      assert(stateRepair.skippedTools == 0)
      assert(Files.getPosixFilePermissions(binary) == mode0755)

      // 5) Newly declaring an already-extracted 0644 archive file as executable prevents skip.
      val archive = tarGzArchive(Vector(
        "pkg/alpha"        -> "alpha-exec",
        "pkg/share/helper" -> "helper-script"
      ))
      val archiveSha       = sha256(archive)
      val archiveDownloads = CountingDownloadClient(_ => Right(archive))
      val archiveService   = statefulService(tempRoot, archiveDownloads)
      def archiveModeYaml(declareHelperExecutable: Boolean): String =
        val helperExec =
          if declareHelperExecutable then "          - path: share/helper"
          else ""
        s"""apiVersion: binstaller.io/v1alpha1
           |kind: BinaryDistributionProfile
           |metadata:
           |  name: archive-mode-skip
           |spec:
           |  policy:
           |    appsDir: "$tempRoot/archive-apps"
           |  vars: {}
           |  versions:
           |    alpha: "1.0.0"
           |  plan:
           |    - name: alpha
           |      kind: binary-tool
           |      spec:
           |        versionRef: alpha
           |        installDir: "$tempRoot/archive-apps/alpha"
           |        download:
           |          url: https://example.invalid/alpha-1.0.0.tar.gz
           |          filename: alpha-1.0.0.tar.gz
           |          checksum:
           |            algorithm: sha256
           |            value: $archiveSha
           |          archive:
           |            type: tar.gz
           |            extract:
           |              files:
           |                - from: pkg/alpha
           |                  to: bin/alpha
           |              directories:
           |                - from: pkg/share
           |                  to: share
           |        executables:
           |          - path: bin/alpha
           |$helperExec
           |""".stripMargin

      val archCfg1 = tempRoot.resolve("archive-mode-1.yaml")
      Files.writeString(archCfg1, archiveModeYaml(declareHelperExecutable = false))
      assert(archiveService.apply(applyOptions(archCfg1)).status == InstallerRunStatus.Succeeded)
      assert(archiveDownloads.downloadCount == 1)
      val helperPath = tempRoot.resolve("archive-apps/alpha/share/helper")
      val _          = Files.setPosixFilePermissions(helperPath, mode0644)

      val archCfg2 = tempRoot.resolve("archive-mode-2.yaml")
      Files.writeString(archCfg2, archiveModeYaml(declareHelperExecutable = true))
      val archReinstall = archiveService.apply(applyOptions(archCfg2))
      assert(archReinstall.status == InstallerRunStatus.Succeeded)
      assert(archReinstall.skippedTools == 0)
      assert(archiveDownloads.downloadCount == 2)
      assert(Files.getPosixFilePermissions(helperPath) == mode0755)
      assert(archiveService.apply(applyOptions(archCfg2)).skippedTools == 1)
      assert(archiveDownloads.downloadCount == 2)

      // 6) Non-POSIX / virtual InstallFileSystem returning None from posixPermissions still skips.
      val nonPosixFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def posixPermissions(path: Path): Option[Set[PosixFilePermission]] = None
      val _ = Files.setPosixFilePermissions(binary, mode0644)
      // The tool apps/alpha was last installed from, so only the file mode differs.
      val directWithSha = onlyTool(resolve(directModeYaml(None, Some("mode.state.json"))))
      assert(!InstalledToolProbe.isPreDownloadUpToDate(directWithSha, InstallFileSystem.nio))
      assert(InstalledToolProbe.isPreDownloadUpToDate(directWithSha, nonPosixFs))

    test(
      "SafePaths.hasIntermediateSymlinkUnder and InstalledToolProbe reject intermediate symlinks under appsDir while allowing symlinked appsDir root"
    ):
      val tempRoot   = tempDirectory("probe-intermediate-symlink")
      val appsDir    = Files.createDirectory(tempRoot.resolve("apps"))
      val realGroup  = Files.createDirectory(tempRoot.resolve("real-group"))
      val linkGroup  = Files.createSymbolicLink(appsDir.resolve("group"), realGroup)
      val installDir = Files.createDirectories(linkGroup.resolve("alpha"))
      val binFile    = Files.createDirectories(installDir.resolve("bin")).resolve("alpha")
      val bytes      = "alpha-sym-parent".getBytes(StandardCharsets.UTF_8)
      Files.write(binFile, bytes)
      val _ = Files.setPosixFilePermissions(binFile, PosixFilePermissions.fromString("rwxr-xr-x"))
      val artifactSha = digest(sha256(bytes))
      val nestedTool  = directTool(installDir).copy(
        download = ResolvedDownload(
          "https://example.invalid/alpha-1.0.0",
          "alpha",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          None
        )
      )
      val _ = seedInstalledMetadata(installDir, nestedTool, artifactSha)

      assert(SafePaths.hasIntermediateSymlinkUnder(appsDir, installDir, Files.isSymbolicLink))
      assert(!InstalledToolProbe.isPreDownloadUpToDate(
        nestedTool,
        InstallFileSystem.nio,
        appsDir = Some(appsDir)
      ))
      assert(!InstalledToolProbe.isPostDownloadUpToDate(
        nestedTool,
        artifactSha,
        InstallFileSystem.nio,
        appsDir = Some(appsDir)
      ))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        nestedTool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.Required,
        appsDir = Some(appsDir)
      ))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        nestedTool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        appsDir = Some(appsDir)
      ))

      // Symlinked appsDir root itself remains allowed when no intermediate segment beneath it is a symlink.
      val realApps       = Files.createDirectory(tempRoot.resolve("real-apps"))
      val symApps        = Files.createSymbolicLink(tempRoot.resolve("sym-apps"), realApps)
      val rootInstallDir = Files.createDirectories(symApps.resolve("alpha"))
      val rootBin        = Files.createDirectories(rootInstallDir.resolve("bin")).resolve("alpha")
      Files.write(rootBin, bytes)
      val _ = Files.setPosixFilePermissions(rootBin, PosixFilePermissions.fromString("rwxr-xr-x"))
      val rootTool = nestedTool.copy(installDir = rootInstallDir.toString)
      val _        = seedInstalledMetadata(rootInstallDir, rootTool, artifactSha)

      assert(!SafePaths.hasIntermediateSymlinkUnder(symApps, rootInstallDir, Files.isSymbolicLink))
      assert(InstalledToolProbe.isPreDownloadUpToDate(
        rootTool,
        InstallFileSystem.nio,
        appsDir = Some(symApps)
      ))
      assert(InstalledToolProbe.isPostDownloadUpToDate(
        rootTool,
        artifactSha,
        InstallFileSystem.nio,
        appsDir = Some(symApps)
      ))
      assert(InstalledToolProbe.isStatefulInstallPresent(
        rootTool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.Required,
        appsDir = Some(symApps)
      ))

      // Verify SafePaths.hasSymlinkParent caches non-symlink parents and catches symlink parents.
      val cacheRoot =
        Files.createDirectory(tempRoot.resolve("cache-root")).toAbsolutePath.normalize()
      val cleanChild = Files.createDirectories(cacheRoot.resolve("a/b"))
      val cleanLeaf  = cleanChild.resolve("file").toAbsolutePath.normalize()
      val cache      = scala.collection.mutable.HashSet.empty[Path]
      assert(!SafePaths.hasSymlinkParent(cacheRoot, cleanLeaf, cache))
      assert(cache.contains(cleanChild.toAbsolutePath.normalize()))
      assert(!SafePaths.hasSymlinkParent(cacheRoot, cleanLeaf, cache))
      val symParent = Files.createSymbolicLink(cacheRoot.resolve("linked"), cleanChild)
      assert(SafePaths.hasSymlinkParent(
        cacheRoot,
        symParent.resolve("file").toAbsolutePath.normalize(),
        cache
      ))

    test(
      "throwing read-only InstallFileSystem probes fail closed in InstalledToolProbe and VersionTransition while InterruptedException propagates"
    ):
      val tempRoot    = tempDirectory("probe-throwing-fs")
      val appsDir     = Files.createDirectory(tempRoot.resolve("apps"))
      val installDir  = Files.createDirectories(appsDir.resolve("alpha"))
      val artifactSha = Sha256Digest.trusted("a" * 64)
      val tool        = directTool(installDir).copy(
        download = ResolvedDownload(
          "https://example.invalid/alpha-1.0.0",
          "alpha",
          Some(ResolvedChecksum(
            binstaller.config.ChecksumAlgorithm.Sha256,
            artifactSha,
            ResolvedChecksumSource.Configured
          )),
          None
        )
      )

      def throwingFs(makeError: () => Throwable): InstallFileSystem =
        new DelegatingInstallFileSystem(InstallFileSystem.nio):
          override def isSymbolicLink(path: Path): Boolean                    = throw makeError()
          override def isRegularFile(path: Path): Boolean                     = throw makeError()
          override def hasInstalledMetadata(installDir: Path): Boolean        = throw makeError()
          override def readInstalledVersion(installDir: Path): Option[String] = throw makeError()
          override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
            throw makeError()
          override def verifyInstalledChecksums(
              installDir: Path,
              metadata: InstalledMetadata
          ): Boolean = throw makeError()

      val nonFatalFs = throwingFs(() => new IllegalStateException("probe boom"))
      assert(!InstalledToolProbe.isPreDownloadUpToDate(tool, nonFatalFs, Some(appsDir)))
      assert(!InstalledToolProbe.isPostDownloadUpToDate(
        tool,
        artifactSha,
        nonFatalFs,
        Some(appsDir)
      ))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        nonFatalFs,
        InstalledToolProbe.MetadataVerification.Required,
        Some(appsDir)
      ))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        nonFatalFs,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      assert(VersionTransition.readPreviousVersion(
        tool,
        nonFatalFs,
        SensitiveValueRedactions.empty
      ).isEmpty)

      val interruptFs = throwingFs(() => new InterruptedException("probe interrupted"))
      val preInt      = assertThrows[InterruptedException]:
        val _ = InstalledToolProbe.isPreDownloadUpToDate(tool, interruptFs, Some(appsDir))
      assert(preInt.getMessage == "probe interrupted")

      val postInt = assertThrows[InterruptedException]:
        val _ =
          InstalledToolProbe.isPostDownloadUpToDate(tool, artifactSha, interruptFs, Some(appsDir))
      assert(postInt.getMessage == "probe interrupted")

      val statefulInt = assertThrows[InterruptedException]:
        val _ = InstalledToolProbe.isStatefulInstallPresent(
          tool,
          interruptFs,
          InstalledToolProbe.MetadataVerification.Required,
          Some(appsDir)
        )
      assert(statefulInt.getMessage == "probe interrupted")

      val versionInt = assertThrows[InterruptedException]:
        val _ = VersionTransition.readPreviousVersion(
          tool,
          interruptFs,
          SensitiveValueRedactions.empty
        )
      assert(versionInt.getMessage == "probe interrupted")

    test(
      "pre-download and post-download skip paths refuse an install beneath an intermediate symlink inside appsDir"
    ):
      val tempRoot   = tempDirectory("meta-intermediate-symlink-e2e")
      val preAppsDir = tempRoot.resolve("pre-apps")
      val preYaml    = s"""apiVersion: binstaller.io/v1alpha1
                          |kind: BinaryDistributionProfile
                          |metadata:
                          |  name: nested-symlink-pre-skip
                          |spec:
                          |  policy:
                          |    appsDir: "$preAppsDir"
                          |  vars: {}
                          |  versions:
                          |    alpha: "1.0.0"
                          |  plan:
                          |    - name: alpha
                          |      kind: binary-tool
                          |      spec:
                          |        versionRef: alpha
                          |        installDir: "$preAppsDir/group/alpha"
                          |        download:
                          |          url: https://example.invalid/alpha-1.0.0
                          |          filename: alpha
                          |        executables:
                          |          - path: bin/alpha
                          |""".stripMargin
      val preConfig    = Files.writeString(tempRoot.resolve("pre-skip.yaml"), preYaml)
      val preBytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val preDownloads = CountingDownloadClient(_ => Right(preBytes))
      val preService   = statefulService(tempRoot, preDownloads)

      assert(preService.apply(applyOptions(preConfig)).status == InstallerRunStatus.Succeeded)
      assert(preDownloads.downloadCount == 1)
      val preCleanSkip = preService.apply(applyOptions(preConfig))
      assert(preCleanSkip.status == InstallerRunStatus.Succeeded)
      assert(preCleanSkip.skippedTools == 1)
      assert(preDownloads.downloadCount == 1)

      val preExternalGroup = tempRoot.resolve("pre-external-group")
      val _                = Files.move(preAppsDir.resolve("group"), preExternalGroup)
      val _                = Files.createSymbolicLink(preAppsDir.resolve("group"), preExternalGroup)

      val preSymlinkResult = preService.apply(applyOptions(preConfig))
      assert(preSymlinkResult.status == InstallerRunStatus.Failed)
      assert(preSymlinkResult.skippedTools == 0)
      assert(preDownloads.downloadCount == 2)
      assert(preSymlinkResult.lines.exists(_.contains(
        "install directory parent traverses a symbolic link inside appsDir"
      )))

      val postAppsDir = tempRoot.resolve("post-apps")
      val postYaml    = s"""apiVersion: binstaller.io/v1alpha1
                           |kind: BinaryDistributionProfile
                           |metadata:
                           |  name: nested-symlink-post-skip
                           |spec:
                           |  policy:
                           |    appsDir: "$postAppsDir"
                           |  vars: {}
                           |  versions:
                           |    beta:
                           |      dynamic:
                           |        type: latest-url
                           |        note: upstream latest
                           |  plan:
                           |    - name: beta
                           |      kind: binary-tool
                           |      spec:
                           |        versionRef: beta
                           |        installDir: "$postAppsDir/group/beta"
                           |        download:
                           |          url: https://example.invalid/latest/beta
                           |          filename: beta
                           |        executables:
                           |          - path: bin/beta
                           |""".stripMargin
      val postConfig    = Files.writeString(tempRoot.resolve("post-skip.yaml"), postYaml)
      val postBytes     = "beta-latest".getBytes(StandardCharsets.UTF_8)
      val postDownloads = CountingDownloadClient(_ => Right(postBytes))
      val postService   = statefulService(tempRoot, postDownloads)

      assert(postService.apply(applyOptions(postConfig)).status == InstallerRunStatus.Succeeded)
      assert(postDownloads.downloadCount == 1)
      val postCleanSkip = postService.apply(applyOptions(postConfig))
      assert(postCleanSkip.status == InstallerRunStatus.Succeeded)
      assert(postCleanSkip.skippedTools == 1)
      assert(postDownloads.downloadCount == 2)

      val postExternalGroup = tempRoot.resolve("post-external-group")
      val _                 = Files.move(postAppsDir.resolve("group"), postExternalGroup)
      val _ = Files.createSymbolicLink(postAppsDir.resolve("group"), postExternalGroup)

      val postSymlinkResult = postService.apply(applyOptions(postConfig))
      assert(postSymlinkResult.status == InstallerRunStatus.Failed)
      assert(postSymlinkResult.skippedTools == 0)
      assert(postDownloads.downloadCount == 3)
      assert(postSymlinkResult.lines.exists(_.contains(
        "install directory parent traverses a symbolic link inside appsDir"
      )))

    test(
      "stateful resume rejects deleted, regular-file, dangling-symlink, or damaged archive bundles with executables: []"
    ):
      val tempRoot   = tempDirectory("meta-empty-execs-archive-resume")
      val appsDir    = tempRoot.resolve("apps")
      val installDir = appsDir.resolve("bundle")
      val archive    = tarGzArchive(Vector(
        "pkg/README.txt"    -> "bundle-readme",
        "pkg/share/data.db" -> "bundle-data"
      ))
      val yaml = s"""apiVersion: binstaller.io/v1alpha1
                    |kind: BinaryDistributionProfile
                    |metadata:
                    |  name: archive-bundle-resume
                    |spec:
                    |  policy:
                    |    appsDir: "$appsDir"
                    |    stateFile: "bundle.state.json"
                    |    allowMissingChecksums: true
                    |  vars: {}
                    |  versions:
                    |    bundle: "1.0.0"
                    |  plan:
                    |    - name: bundle
                    |      kind: binary-tool
                    |      spec:
                    |        versionRef: bundle
                    |        installDir: "$installDir"
                    |        download:
                    |          url: https://example.invalid/bundle-1.0.0.tar.gz
                    |          filename: bundle-1.0.0.tar.gz
                    |          archive:
                    |            type: tar.gz
                    |            extract:
                    |              files:
                    |                - from: pkg/README.txt
                    |                  to: docs/README.txt
                    |              directories:
                    |                - from: pkg/share
                    |                  to: share
                    |        executables: []
                    |""".stripMargin
      val config    = writeConfig(tempRoot, yaml)
      val tool      = onlyTool(resolve(yaml))
      val downloads = CountingDownloadClient(_ => Right(archive))
      val service   = statefulService(tempRoot, downloads)

      // Initial install succeeds and subsequent clean stateful resume skips without downloading.
      val initial = service.apply(applyOptions(config))
      assert(initial.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)
      val cleanResume = service.apply(applyOptions(config))
      assert(cleanResume.status == InstallerRunStatus.Succeeded)
      assert(cleanResume.skippedTools == 1)
      assert(downloads.downloadCount == 1)

      // 1) Deleted installDir must not false-skip (including IfPresent probe and e2e resume).
      val _ = SafePaths.deleteRecursively(installDir)
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      val afterDelete = service.apply(applyOptions(config))
      assert(afterDelete.status == InstallerRunStatus.Succeeded)
      assert(afterDelete.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.isRegularFile(installDir.resolve("docs/README.txt"), LinkOption.NOFOLLOW_LINKS))

      // 2) Regular file at installDir must fail closed and reinstall cleanly.
      val _ = SafePaths.deleteRecursively(installDir)
      Files.writeString(installDir, "not-a-directory")
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      val afterRegularFile = service.apply(applyOptions(config))
      assert(afterRegularFile.status == InstallerRunStatus.Succeeded)
      assert(afterRegularFile.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(Files.isDirectory(installDir, LinkOption.NOFOLLOW_LINKS))

      // 3) Dangling symlink at installDir must fail closed and reinstall cleanly.
      val _             = SafePaths.deleteRecursively(installDir)
      val missingTarget = tempRoot.resolve("missing-bundle-target")
      Files.createSymbolicLink(installDir, missingTarget)
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, InstallFileSystem.nio))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      // Even a custom InstallPathProbe whose isDirectory follows links must fail closed on symlinks.
      val realExternalDir = Files.createDirectory(tempRoot.resolve("external-bundle"))
      Files.delete(installDir)
      Files.createSymbolicLink(installDir, realExternalDir)
      val linkFollowingDirFs = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def isDirectory(path: Path): Boolean = Files.isDirectory(path)
      assert(!InstalledToolProbe.metadataConsistentIfPresent(tool, linkFollowingDirFs))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        linkFollowingDirFs,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      Files.delete(installDir)
      Files.createSymbolicLink(installDir, missingTarget)
      val afterDanglingSymlink = service.apply(applyOptions(config))
      assert(afterDanglingSymlink.status == InstallerRunStatus.Succeeded)
      assert(afterDanglingSymlink.skippedTools == 0)
      assert(downloads.downloadCount == 4)
      assert(!Files.isSymbolicLink(installDir))
      assert(Files.isDirectory(installDir, LinkOption.NOFOLLOW_LINKS))

      // 4) Legacy no-metadata install missing declared archive.files target must not false-skip.
      Files.delete(installDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(installDir.resolve(InstalledMetadata.checksumFileName))
      assert(InstalledToolProbe.isStatefulInstallPresent(
        tool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      Files.delete(installDir.resolve("docs/README.txt"))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      val afterMissingArchiveFile = service.apply(applyOptions(config))
      assert(afterMissingArchiveFile.status == InstallerRunStatus.Succeeded)
      assert(afterMissingArchiveFile.skippedTools == 0)
      assert(downloads.downloadCount == 5)
      assert(Files.isRegularFile(installDir.resolve("docs/README.txt"), LinkOption.NOFOLLOW_LINKS))

      // 5) Legacy no-metadata install missing declared archive.directories target must not false-skip.
      Files.delete(installDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(installDir.resolve(InstalledMetadata.checksumFileName))
      val _ = SafePaths.deleteRecursively(installDir.resolve("share"))
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        tool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))
      val afterMissingArchiveDir = service.apply(applyOptions(config))
      assert(afterMissingArchiveDir.status == InstallerRunStatus.Succeeded)
      assert(afterMissingArchiveDir.skippedTools == 0)
      assert(downloads.downloadCount == 6)
      assert(Files.isDirectory(installDir.resolve("share"), LinkOption.NOFOLLOW_LINKS))

      // 6) Root-mapped archive.directories (`to: "."`) succeeds when installDir is a directory
      //    and fails closed when installDir is deleted or replaced by a file.
      val dotArchive = ResolvedArchive(
        binstaller.config.ArchiveSpec(
          ArchiveType.TarGz,
          binstaller.config.ArchiveExtract(
            Vector.empty,
            Vector(binstaller.config.ExtractMapping("pkg", "."))
          )
        ),
        Vector.empty,
        Vector(ResolvedExtractMapping("pkg", "."))
      )
      val dotTool = tool.copy(download = tool.download.copy(archive = Some(dotArchive)))
      // The tree was installed from `tool`, whose mappings differ, so its recorded spec digest
      // does not vouch for dotTool.
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        dotTool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.Required,
        Some(appsDir)
      ))
      Files.delete(installDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(installDir.resolve(InstalledMetadata.checksumFileName))
      val _ = seedInstalledMetadata(installDir, dotTool, digest(sha256(archive)))
      assert(InstalledToolProbe.isStatefulInstallPresent(
        dotTool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.Required,
        Some(appsDir)
      ))
      val _ = SafePaths.deleteRecursively(installDir)
      assert(!InstalledToolProbe.isStatefulInstallPresent(
        dotTool,
        InstallFileSystem.nio,
        InstalledToolProbe.MetadataVerification.IfPresent,
        Some(appsDir)
      ))

    test(
      "NioInstalledMetadataStore streaming checksum cap accepts exact limit, rejects limit+1 without over-read, and rejects mid-UTF-8 truncation"
    ):
      val tempRoot     = tempDirectory("meta-stream-cap")
      val artifact     = Sha256Digest.trusted("a" * 64)
      val entrySha     = Sha256Digest.trusted("b" * 64)
      val validContent = InstalledMetadata.renderChecksumFile(
        artifact,
        Vector(InstalledFileChecksum("bin/alpha", entrySha))
      )
      val validBytes = validContent.getBytes(StandardCharsets.UTF_8)
      val exactLimit = validBytes.length.toLong

      // 1) File streaming: exact limit succeeds, limit+1 returns None.
      val checksumPath = tempRoot.resolve(InstalledMetadata.checksumFileName)
      Files.write(checksumPath, validBytes)
      assert(
        NioInstalledMetadataStore.readChecksumFileStreaming(checksumPath, exactLimit) ==
          Some(ChecksumFileContents(
            artifact,
            None,
            Vector(InstalledFileChecksum("bin/alpha", entrySha))
          ))
      )
      assert(
        NioInstalledMetadataStore.readChecksumFileStreaming(checksumPath, exactLimit - 1L).isEmpty
      )

      // 2) Stream-level TOCTOU cap (bypassing pre-open lstat): exact limit succeeds,
      //    valid payload + 1 extra trailing byte returns None and never reads past maxBytes + 1.
      final class CountingBytesInputStream(bytes: Array[Byte]) extends java.io.InputStream:
        private var pos = 0
        var bytesRead   = 0L

        override def read(): Int =
          if pos >= bytes.length then -1
          else
            val next = bytes(pos) & 0xff
            pos += 1
            bytesRead += 1L
            next

        override def read(buf: Array[Byte], off: Int, len: Int): Int =
          if len == 0 then 0
          else if pos >= bytes.length then -1
          else
            val count = math.min(len, bytes.length - pos)
            System.arraycopy(bytes, pos, buf, off, count)
            pos += count
            bytesRead += count.toLong
            count

      val exactStream = CountingBytesInputStream(validBytes)
      assert(
        NioInstalledMetadataStore.parseBoundedChecksumStream(exactStream, exactLimit) ==
          Some(ChecksumFileContents(
            artifact,
            None,
            Vector(InstalledFileChecksum("bin/alpha", entrySha))
          ))
      )
      assert(exactStream.bytesRead == exactLimit)

      // Append a huge trailing comment well past maxBytes to prove reads stop at maxBytes + 1.
      val oversizedBytes =
        validBytes ++ ("#" + ("x" * 16_384) + "\n").getBytes(StandardCharsets.UTF_8)
      val oversizedStream = CountingBytesInputStream(oversizedBytes)
      assert(
        NioInstalledMetadataStore.parseBoundedChecksumStream(oversizedStream, exactLimit).isEmpty
      )
      assert(oversizedStream.bytesRead == exactLimit + 1L)

      // 3) Mid-UTF-8 multi-byte sequence truncated right at maxBytes returns None.
      val utf8Header = s"# artifact-sha256: ${"a" * 64}\n${"b" * 64}  bin/".getBytes(
        StandardCharsets.UTF_8
      )
      val multiByte = "é".getBytes(StandardCharsets.UTF_8) // 2 bytes: 0xC3 0xA9
      assert(multiByte.length == 2)
      val truncatedUtf8 = utf8Header ++ Array(multiByte(0))
      assert(
        NioInstalledMetadataStore
          .parseBoundedChecksumStream(
            java.io.ByteArrayInputStream(truncatedUtf8),
            truncatedUtf8.length.toLong
          )
          .isEmpty
      )

      // 4) Direct BoundedInputStream contract: single-byte read(), zero-length read, exact EOF,
      //    and limit+1 returning -1 without further reads.
      val singleUnderlying = CountingBytesInputStream("abcde".getBytes(StandardCharsets.UTF_8))
      val singleBounded    = NioInstalledMetadataStore.BoundedInputStream(singleUnderlying, 3L)
      assert(singleBounded.read(Array.ofDim[Byte](4), 0, 0) == 0)
      assert(singleBounded.read() == 'a'.toInt)
      assert(singleBounded.read() == 'b'.toInt)
      assert(singleBounded.read() == 'c'.toInt)
      assert(!singleBounded.isExceeded)
      assert(singleBounded.read() == -1)
      assert(singleBounded.isExceeded)
      assert(singleUnderlying.bytesRead == 4L)
      assert(singleBounded.read() == -1)
      assert(singleBounded.read(Array.ofDim[Byte](4), 0, 4) == -1)
      assert(singleUnderlying.bytesRead == 4L)

    test(
      "corrupted completed stateful tool verifies metadata once while non-completed tools fall back to on-disk skip"
    ):
      val tempRoot  = tempDirectory("meta-stateful-single-probe")
      val bytes     = "clean-binary".getBytes(StandardCharsets.UTF_8)
      val stateFile = "single-probe.state.json"
      val config    = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", Some(sha256(bytes)), stateFile = Some(stateFile))
      )
      val downloads           = CountingDownloadClient(_ => Right(bytes))
      val readMetadataCalls   = AtomicInteger(0)
      val verifyChecksumCalls = AtomicInteger(0)
      val countingFs          = new DelegatingInstallFileSystem(InstallFileSystem.nio):
        override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
          val _ = readMetadataCalls.incrementAndGet()
          super.readInstalledMetadata(installDir)

        override def verifyInstalledChecksums(
            installDir: Path,
            metadata: InstalledMetadata
        ): Boolean =
          val _ = verifyChecksumCalls.incrementAndGet()
          super.verifyInstalledChecksums(installDir, metadata)

      val stateStore = ApplyStateStore.nio(tempRoot)
      val service    = testResolvingService(
        httpTextClient = FakeHttpTextClient(""),
        installer = DirectBinaryInstaller(downloads, countingFs),
        stateStore = stateStore
      )

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 1)

      // (a) Tampered completed stateful tool checks installed metadata and checksums once before reinstalling.
      val binary = tempRoot.resolve("apps/alpha/bin/alpha")
      Files.writeString(binary, "tampered-binary")
      readMetadataCalls.set(0)
      verifyChecksumCalls.set(0)

      val tamperedResult = service.apply(applyOptions(config))

      assert(tamperedResult.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(tamperedResult.skippedTools == 0)
      assert(tamperedResult.lines.exists(_.contains("installed alpha")))
      assert(Files.readString(binary) == "clean-binary")
      assert(readMetadataCalls.get() == 1)
      assert(verifyChecksumCalls.get() == 1)

      // (b1) Control: --reset-state with valid on-disk metadata falls back to isPreDownloadUpToDate and skips.
      readMetadataCalls.set(0)
      verifyChecksumCalls.set(0)

      val resetResult = service.apply(applyOptions(config).copy(resetState = ResetState.Enabled))

      assert(resetResult.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(resetResult.skippedTools == 1)
      assert(resetResult.lines == Vector(
        "skipped alpha: already installed (1.0.0, checksum unchanged)"
      ))
      assert(readMetadataCalls.get() == 1)
      assert(verifyChecksumCalls.get() == 1)

      // (b2) Control: prior Failed entry with valid on-disk metadata falls back to isPreDownloadUpToDate and skips.
      val failedState = loadState(tempRoot, stateFile).copy(tools =
        Vector(ApplyStateTool(
          toolName("alpha"),
          ApplyStateToolStatus.Failed,
          None,
          Some("previous failure")
        ))
      )
      assert(stateStore.save(tempRoot.resolve(stateFile), failedState).isRight)
      readMetadataCalls.set(0)
      verifyChecksumCalls.set(0)

      val failedEntryResult = service.apply(applyOptions(config))

      assert(failedEntryResult.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(failedEntryResult.skippedTools == 1)
      assert(failedEntryResult.lines == Vector(
        "skipped alpha: already installed (1.0.0, checksum unchanged)"
      ))
      assert(readMetadataCalls.get() == 1)
      assert(verifyChecksumCalls.get() == 1)
      assert(
        loadState(tempRoot, stateFile).tools.map(tool => tool.name.value -> tool.status) ==
          Vector("alpha" -> ApplyStateToolStatus.Completed)
      )

    test("changing the download URL of an unchecksummed pinned tool reinstalls it"):
      val tempRoot  = tempDirectory("spec-url-change")
      val x86Bytes  = "alpha-x86_64-build".getBytes(StandardCharsets.UTF_8)
      val armBytes  = "alpha-arm64-build".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient:
        case "https://example.invalid/alpha-x86_64-1.0.0" => Right(x86Bytes)
        case "https://example.invalid/alpha-arm64-1.0.0"  => Right(armBytes)
        case other                                        => Left(s"unexpected $other")
      val service = statefulService(tempRoot, downloads)
      val x86Yaml = pinnedToolYaml(
        tempRoot,
        "1.0.0",
        downloadUrl = "https://example.invalid/alpha-x86_64-${version}"
      )
      val armYaml = pinnedToolYaml(
        tempRoot,
        "1.0.0",
        downloadUrl = "https://example.invalid/alpha-arm64-${version}"
      )
      val binary = tempRoot.resolve("apps/alpha/bin/alpha")

      val wrongAsset = service.apply(applyOptions(writeConfig(tempRoot, x86Yaml)))
      assert(wrongAsset.status == InstallerRunStatus.Succeeded)
      assert(Files.readString(binary) == "alpha-x86_64-build")

      val fixedUrl = service.apply(applyOptions(writeConfig(tempRoot, armYaml)))

      assert(fixedUrl.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(fixedUrl.skippedTools == 0)
      assert(Files.readString(binary) == "alpha-arm64-build")
      assert(fixedUrl.versionTransitions == Vector(VersionTransition(
        toolName("alpha"),
        Some("1.0.0"),
        "1.0.0",
        VersionTransitionOutcome.Reinstalled
      )))

      val rerun = service.apply(applyOptions(writeConfig(tempRoot, armYaml)))

      assert(rerun.status == InstallerRunStatus.Succeeded)
      assert(rerun.skippedTools == 1)
      assert(downloads.downloadCount == 2)

    test("a URL-triggered reinstall whose download fails keeps the previous install"):
      val tempRoot  = tempDirectory("spec-url-change-fails")
      val x86Bytes  = "alpha-x86_64-build".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient:
        case "https://example.invalid/alpha-x86_64-1.0.0" => Right(x86Bytes)
        case other                                        => Left(s"unexpected $other")
      val service = statefulService(tempRoot, downloads)
      val x86Yaml = pinnedToolYaml(
        tempRoot,
        "1.0.0",
        downloadUrl = "https://example.invalid/alpha-x86_64-${version}"
      )
      val unroutedYaml = pinnedToolYaml(
        tempRoot,
        "1.0.0",
        downloadUrl = "https://example.invalid/alpha-gone-${version}"
      )
      val installDir   = tempRoot.resolve("apps/alpha")
      val binary       = installDir.resolve("bin/alpha")
      val checksumFile = installDir.resolve(InstalledMetadata.checksumFileName)

      assert(service.apply(applyOptions(writeConfig(tempRoot, x86Yaml))).status ==
        InstallerRunStatus.Succeeded)
      val binaryBefore   = Files.readString(binary)
      val checksumBefore = Files.readString(checksumFile)

      val failed = service.apply(applyOptions(writeConfig(tempRoot, unroutedYaml)))

      assert(failed.status == InstallerRunStatus.Failed)
      assert(downloads.downloadCount == 2)
      assert(Files.readString(binary) == binaryBefore)
      assert(Files.readString(checksumFile) == checksumBefore)

      val restored = service.apply(applyOptions(writeConfig(tempRoot, x86Yaml)))

      assert(restored.status == InstallerRunStatus.Succeeded)
      assert(restored.skippedTools == 1)
      assert(downloads.downloadCount == 2)

    test(
      "remapping an archive member with an unchanged checksum reinstalls it; an unchanged spec still skips"
    ):
      val tempRoot   = tempDirectory("spec-archive-remap")
      val appsDir    = Files.createDirectory(tempRoot.resolve("apps"))
      val installDir = appsDir.resolve("alpha")
      val archive    =
        tarGzArchive(Vector("pkg/x86/alpha" -> "x86-build", "pkg/arm/alpha" -> "arm-build"))
      val checksum = Some(ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digest(sha256(archive)),
        ResolvedChecksumSource.Configured
      ))
      val downloads = CountingDownloadClient(_ => Right(archive))
      val installer = DirectBinaryInstaller(downloads, InstallFileSystem.nio)
      val policy    = ResolvedPolicy.restricted(appsDir.toString)
      val x86Tool   = archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/x86/alpha" -> "bin/alpha"),
        checksum = checksum
      )
      val armTool = archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/arm/alpha" -> "bin/alpha"),
        checksum = checksum
      )

      assert(installer.installPlan(ResolvedPlan(policy, Vector(x86Tool))).status ==
        InstallerRunStatus.Succeeded)
      val unchanged = installer.installPlan(ResolvedPlan(policy, Vector(x86Tool)))
      assert(unchanged.skippedTools == 1)
      assert(downloads.downloadCount == 1)

      val remapped = installer.installPlan(ResolvedPlan(policy, Vector(armTool)))

      assert(remapped.status == InstallerRunStatus.Succeeded)
      assert(remapped.skippedTools == 0)
      assert(downloads.downloadCount == 2)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "arm-build")

    test("adding a configured checksum equal to the installed artifact keeps the skip"):
      val tempRoot  = tempDirectory("spec-add-checksum")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      val unpinned =
        service.apply(applyOptions(writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))))
      assert(unpinned.status == InstallerRunStatus.Succeeded)

      val pinned = service.apply(applyOptions(
        writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0", Some(sha256(bytes))))
      ))

      assert(pinned.status == InstallerRunStatus.Succeeded)
      assert(pinned.skippedTools == 1)
      assert(downloads.downloadCount == 1)

    test(
      "an unchecksummed dynamic tool is replaced when a createDirectories entry is removed even though the bytes match"
    ):
      val tempRoot   = tempDirectory("spec-dynamic-layout")
      val appsDir    = Files.createDirectory(tempRoot.resolve("apps"))
      val installDir = appsDir.resolve("alpha")
      val bytes      = "alpha-dynamic".getBytes(StandardCharsets.UTF_8)
      val downloads  = CountingDownloadClient(_ => Right(bytes))
      val installer  = DirectBinaryInstaller(downloads, InstallFileSystem.nio)
      val policy     = ResolvedPolicy.restricted(appsDir.toString)
      val withShare  = directTool(installDir).copy(
        version = ResolvedVersion.DynamicLatestUrl(None),
        createDirectories = Vector("bin", "share"),
        download = ResolvedDownload("https://example.invalid/alpha-latest", "alpha", None, None)
      )
      val withoutShare = withShare.copy(createDirectories = Vector("bin"))

      assert(installer.installPlan(ResolvedPlan(policy, Vector(withShare))).status ==
        InstallerRunStatus.Succeeded)
      assert(Files.isDirectory(installDir.resolve("share"), LinkOption.NOFOLLOW_LINKS))
      val unchanged = installer.installPlan(ResolvedPlan(policy, Vector(withShare)))
      assert(unchanged.skippedTools == 1)
      assert(downloads.downloadCount == 2)

      val trimmed = installer.installPlan(ResolvedPlan(policy, Vector(withoutShare)))

      assert(trimmed.status == InstallerRunStatus.Succeeded)
      assert(trimmed.skippedTools == 0)
      assert(downloads.downloadCount == 3)
      assert(!Files.exists(installDir.resolve("share"), LinkOption.NOFOLLOW_LINKS))

    test("metadata written without an install-spec digest is reinstalled once and then skipped"):
      val tempRoot  = tempDirectory("spec-legacy-metadata")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val config    = writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      rewriteAsLegacyMetadata(tempRoot.resolve("apps/alpha"))

      val upgraded = service.apply(applyOptions(config))

      assert(upgraded.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(upgraded.skippedTools == 0)

      val settled = service.apply(applyOptions(config))

      assert(settled.status == InstallerRunStatus.Succeeded)
      assert(settled.skippedTools == 1)
      assert(downloads.downloadCount == 2)

    test(
      "offline, the upgrade reinstall keeps every install and stops at the first tool unless continueOnError"
    ):
      // The upgrade notes in README.md and the wiki promise exactly this for an offline host.
      Vector(
        false -> Vector("alpha"),
        true  -> Vector("alpha", "beta")
      ).foreach: (continueOnError, attempted) =>
        val tempRoot = tempDirectory(s"spec-legacy-offline-$continueOnError")
        val config   =
          writeConfig(tempRoot, twoToolYaml(tempRoot, "offline.state.json", continueOnError))
        val online    = CountingDownloadClient(_ => Right("v1".getBytes(StandardCharsets.UTF_8)))
        val installed = statefulService(tempRoot, online).apply(applyOptions(config))
        assert(installed.status == InstallerRunStatus.Succeeded)
        val installs = Vector("alpha", "beta").map(name => tempRoot.resolve(s"apps/$name"))
        installs.foreach(rewriteAsLegacyMetadata)
        val before  = installs.map(installedFiles)
        val offline = CountingDownloadClient(_ => Left("network is unreachable"))

        // One download at a time, so which tools are attempted does not depend on timing.
        val upgraded = statefulService(tempRoot, offline).apply(
          applyOptions(config).copy(applyParallelism = parallelism(1))
        )

        val outcomes = upgraded.versionTransitions.map(t => t.toolName -> t.outcome)
        assert(upgraded.status == InstallerRunStatus.Failed)
        assert(offline.downloadCount == attempted.size)
        assert(outcomes == attempted.map(name => toolName(name) -> VersionTransitionOutcome.Failed))
        assert(installs.map(installedFiles) == before)

    test(
      "a state-completed tool whose metadata lacks the digest is reinstalled, then resumes from state"
    ):
      val tempRoot = tempDirectory("spec-legacy-state")
      val bytes    = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val config   = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", stateFile = Some("spec.state.json"))
      )
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)

      assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
      rewriteAsLegacyMetadata(tempRoot.resolve("apps/alpha"))

      val upgraded = service.apply(applyOptions(config))

      assert(upgraded.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(upgraded.skippedTools == 0)
      assert(upgraded.lines.exists(_.contains("installed alpha")))
      assert(!upgraded.lines.exists(_.contains("already completed in state")))

      val resumed = service.apply(applyOptions(config))

      assert(resumed.status == InstallerRunStatus.Succeeded)
      assert(resumed.skippedTools == 1)
      assert(downloads.downloadCount == 2)
      assert(resumed.lines.exists(_.contains("already completed in state")))

    test("removing a local symlink from the manifest reinstalls the tool and drops the stale link"):
      val tempRoot  = tempDirectory("spec-symlink-removed")
      val bytes     = "alpha-v1".getBytes(StandardCharsets.UTF_8)
      val downloads = CountingDownloadClient(_ => Right(bytes))
      val service   = statefulService(tempRoot, downloads)
      val link      = tempRoot.resolve("apps/alpha/bin/a")
      val linked    = writeConfig(
        tempRoot,
        pinnedToolYaml(tempRoot, "1.0.0", symlinks = Vector("bin/a" -> "bin/alpha"))
      )

      assert(service.apply(applyOptions(linked)).status == InstallerRunStatus.Succeeded)
      assert(Files.isSymbolicLink(link))

      val unlinked =
        service.apply(applyOptions(writeConfig(tempRoot, pinnedToolYaml(tempRoot, "1.0.0"))))

      assert(unlinked.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 2)
      assert(unlinked.skippedTools == 0)
      assert(!Files.exists(link, LinkOption.NOFOLLOW_LINKS))

    test(
      "install-spec header renders after the artifact header, round-trips, and is parsed strictly"
    ):
      val tempRoot = tempDirectory("spec-header-codec")
      val artifact = digest("a" * 64)
      val spec     = digest("5" * 64)
      val entries  = Vector(InstalledFileChecksum("bin/alpha", digest("b" * 64)))
      val version  = InstalledMetadata.renderVersionFile("1.0.0")

      val rendered = InstalledMetadata.renderChecksumFile(artifact, entries, Some(spec))

      assert(rendered ==
        s"""# binstaller-checksum v1
           |# artifact-sha256: ${"a" * 64}
           |# install-spec-sha256: ${"5" * 64}
           |${"b" * 64}  bin/alpha
           |""".stripMargin)
      assert(InstalledMetadata.parseChecksumFile(rendered).contains(artifact -> entries))
      assert(InstalledMetadata.parseMetadataFiles(version, rendered).contains(
        InstalledMetadata("1.0.0", artifact, entries, Some(spec))
      ))
      val legacy = InstalledMetadata.renderChecksumFile(artifact, entries)
      assert(InstalledMetadata.parseMetadataFiles(version, legacy).exists(
        _.installSpecSha256.isEmpty
      ))

      // The default port persists the digest and reads it back.
      val stage = Files.createDirectories(tempRoot.resolve("stage"))
      Files.writeString(stage.resolve("payload"), "payload")
      assert(NioInstalledMetadataStore.writeToStagingDir(stage, "1.0.0", artifact, spec).isRight)
      assert(NioInstalledMetadataStore.read(stage).flatMap(_.installSpecSha256).contains(spec))

      // A malformed install-spec header rejects the whole file in every reader.
      val installDir = Files.createDirectories(tempRoot.resolve("strict"))
      Files.writeString(installDir.resolve(InstalledMetadata.versionFileName), version)
      val headers = s"# binstaller-checksum v1\n# artifact-sha256: ${"a" * 64}\n"
      val entry   = s"${"b" * 64}  bin/alpha\n"
      Vector(
        s"# install-spec-sha256: ${"5" * 64}\n# install-spec-sha256: ${"5" * 64}\n",
        s"# install-spec-sha256: ${"5" * 63}\n",
        s"# install-spec-sha256: ${"g" * 64}\n",
        s"# install-spec-sha256:${"5" * 64}\n"
      ).foreach: malformedHeader =>
        val malformed = headers + malformedHeader + entry
        Files.writeString(installDir.resolve(InstalledMetadata.checksumFileName), malformed)
        assert(InstalledMetadata.parseChecksumFile(malformed).isEmpty)
        assert(InstalledMetadata.parseMetadataFiles(version, malformed).isEmpty)
        assert(NioInstalledMetadataStore.read(installDir).isEmpty)

      val uppercase = headers + s"# install-spec-sha256: ${"A" * 64}\n" + entry
      assert(InstalledMetadata.parseMetadataFiles(version, uppercase).flatMap(
        _.installSpecSha256
      ).contains(digest("a" * 64)))

      // A null digest is refused before any metadata file is written.
      val nullStage = Files.createDirectories(tempRoot.resolve("null-spec"))
      val npe       = assertThrows[NullPointerException]:
        val _ = NioInstalledMetadataStore.writeToStagingDir(nullStage, "1.0.0", artifact, null)
      assert(Option(npe.getMessage).contains("installSpecSha256 must not be null"))
      assert(!Files.exists(
        nullStage.resolve(InstalledMetadata.versionFileName),
        LinkOption.NOFOLLOW_LINKS
      ))

    test("every metadata-based skip check requires the recorded install-spec digest"):
      val tempRoot   = tempDirectory("spec-every-probe")
      val installDir = Files.createDirectories(tempRoot.resolve("apps/alpha"))
      val binary     = Files.createDirectories(installDir.resolve("bin")).resolve("alpha")
      val bytes      = "alpha-bin".getBytes(StandardCharsets.UTF_8)
      Files.write(binary, bytes)
      val _ = Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwxr-xr-x"))
      val artifactSha                                       = digest(sha256(bytes))
      val tool                                              = directTool(installDir)
      val nio                                               = InstallFileSystem.nio
      def skipChecks(probed: ResolvedTool): Vector[Boolean] = Vector(
        InstalledToolProbe.isPreDownloadUpToDate(probed, nio),
        InstalledToolProbe.isPostDownloadUpToDate(probed, artifactSha, nio),
        InstalledToolProbe.isStatefulInstallPresent(
          probed,
          nio,
          InstalledToolProbe.MetadataVerification.Required
        ),
        InstalledToolProbe.isStatefulInstallPresent(
          probed,
          nio,
          InstalledToolProbe.MetadataVerification.IfPresent
        ),
        InstalledToolProbe.metadataConsistent(probed, nio),
        InstalledToolProbe.metadataConsistentIfPresent(probed, nio)
      )

      val _ = seedInstalledMetadata(installDir, tool, artifactSha)
      assert(skipChecks(tool) == Vector.fill(6)(true))

      val moved =
        tool.copy(download = tool.download.copy(url = "https://example.invalid/alpha-arm64"))
      assert(skipChecks(moved) == Vector.fill(6)(false))

      rewriteAsLegacyMetadata(installDir)
      assert(skipChecks(tool) == Vector.fill(6)(false))

      // With no metadata at all, only the IfPresent checks keep the legacy pass.
      Files.delete(installDir.resolve(InstalledMetadata.versionFileName))
      Files.delete(installDir.resolve(InstalledMetadata.checksumFileName))
      assert(InstalledToolProbe.isStatefulInstallPresent(
        tool,
        nio,
        InstalledToolProbe.MetadataVerification.IfPresent
      ))
      assert(InstalledToolProbe.metadataConsistentIfPresent(tool, nio))
      assert(!InstalledToolProbe.metadataConsistent(tool, nio))
