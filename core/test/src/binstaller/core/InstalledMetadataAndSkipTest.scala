package binstaller.core

import binstaller.config.ArchiveType
import binstaller.config.Sha256Digest
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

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

  private def pinnedToolYaml(
      tempRoot: Path,
      version: String,
      checksumHex: Option[String] = None,
      stateFile: Option[String] = None
  ): String =
    val appsDir       = tempRoot.resolve("apps")
    val stateLine     = stateFile.map(s => s"\n    stateFile: \"$s\"").getOrElse("")
    val checksumBlock = checksumHex.map: hex =>
      s"""
         |          checksum:
         |            algorithm: sha256
         |            value: $hex""".stripMargin
    .getOrElse("")
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: metadata-profile
       |spec:
       |  policy:
       |    appsDir: "$appsDir"$stateLine
       |  vars: {}
       |  versions:
       |    alpha: "$version"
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
       |          filename: alpha$checksumBlock
       |        executables:
       |          - path: bin/alpha
       |""".stripMargin

  private def dynamicLatestYaml(tempRoot: Path): String =
    val appsDir = tempRoot.resolve("apps")
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: dynamic-profile
       |spec:
       |  policy:
       |    appsDir: "$appsDir"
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
       |        installDir: "$appsDir/beta"
       |        createDirectories:
       |          - bin
       |        download:
       |          url: https://example.invalid/latest/beta
       |          filename: beta
       |        executables:
       |          - path: bin/beta
       |""".stripMargin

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
      val metadata       = InstalledMetadata.read(installDir).getOrElse(abort("expected metadata"))
      assert(metadata.version == "1.0.0")
      assert(metadata.artifactSha256 == expectedDigest)
      assert(metadata.fileChecksums == Vector(InstalledFileChecksum("bin/alpha", expectedDigest)))
      assert(InstalledMetadata.verifyChecksums(installDir, metadata))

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
      val metadata = InstalledMetadata.read(installDir).getOrElse(abort("expected metadata"))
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
      assert(InstalledMetadata.verifyChecksums(installDir, metadata))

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
      val updated = InstalledMetadata.read(installDir).getOrElse(abort("expected updated metadata"))
      assert(updated.version == "2.0.0")
      assert(updated.artifactSha256 == digest(sha256(v2Bytes)))
      assert(InstalledMetadata.verifyChecksums(installDir, updated))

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
      val updated = InstalledMetadata.read(installDir).getOrElse(abort("expected updated metadata"))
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
      val updated = InstalledMetadata.read(installDir).getOrElse(abort("expected updated metadata"))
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
      assert(InstalledMetadata.writeToStagingDir(
        stagingDir,
        "1.0.0",
        Sha256Digest.trusted("a" * 64)
      ).isLeft)
      Files.delete(symVersion)

      // writeToStagingDir refuses symlinked .binstaller-checksum
      val symChecksum = stagingDir.resolve(InstalledMetadata.checksumFileName)
      Files.createSymbolicLink(symChecksum, outside)
      assert(InstalledMetadata.writeToStagingDir(
        stagingDir,
        "1.0.0",
        Sha256Digest.trusted("a" * 64)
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
      assert(InstalledMetadata.readVersion(installDir).isEmpty)
      assert(InstalledMetadata.read(installDir).isEmpty)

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
      assert(InstalledMetadata.read(installDir).isEmpty)

      val reinstallAfterSumSymlink = service.apply(applyOptions(config))
      assert(reinstallAfterSumSymlink.status == InstallerRunStatus.Succeeded)
      assert(downloads.downloadCount == 3)
      assert(reinstallAfterSumSymlink.skippedTools == 0)
      assert(!Files.isSymbolicLink(liveSum))
      assert(Files.isRegularFile(liveSum, LinkOption.NOFOLLOW_LINKS))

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

      val loaded = InstalledMetadata.read(installDir).getOrElse(abort("expected >1 MiB metadata"))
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
      assert(InstalledMetadata.writeToStagingDir(realDir, "1.0.0", artifact).isRight)

      // 1) Symlinked installDir itself is refused by InstalledMetadata.read/readVersion/verifyChecksums.
      val symDir = tempRoot.resolve("sym-alpha")
      Files.createSymbolicLink(symDir, realDir)
      assert(InstalledMetadata.readVersion(symDir).isEmpty)
      assert(InstalledMetadata.read(symDir).isEmpty)
      val realMeta = InstalledMetadata.read(realDir).getOrElse(abort("expected real metadata"))
      assert(!InstalledMetadata.verifyChecksums(symDir, realMeta))

      // 2) Symlinked executable is rejected by InstallFileSystem.isRegularFile & verifyExecutablesUnder.
      val outsideBin = Files.writeString(tempRoot.resolve("outside-bin"), "outside")
      Files.delete(execFile)
      Files.createSymbolicLink(execFile, outsideBin)
      assert(!InstallFileSystem.nio.isRegularFile(execFile))
      val tool = directTool(realDir)
      assert(InstalledToolProbe.verifyExecutablesUnder(tool, realDir, InstallFileSystem.nio).isLeft)

      // 3) Restoring real executable but omitting it from .binstaller-checksum fails pre-download skip.
      Files.delete(execFile)
      Files.writeString(execFile, "real-binary")
      val onlyExtraChecksum = InstalledMetadata.renderChecksumFile(
        artifact,
        Vector(InstalledFileChecksum(
          "bin/extra",
          Sha256Digest.trusted(sha256(Files.readAllBytes(extraFile)))
        ))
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
