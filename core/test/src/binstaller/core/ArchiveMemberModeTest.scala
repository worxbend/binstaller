package binstaller.core

import binstaller.config.ArchiveType
import binstaller.config.ExecutableMode
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import scala.jdk.CollectionConverters.*

/** Which archive mode metadata reaches disk, and the zip central directory it is read from. */
object ArchiveMemberModeTest extends TestSuite with CoreTestSupport:

  val tests: Tests = Tests:
    test("tar.gz and tar.xz members marked executable keep their execute bit and nothing else"):
      val tempRoot = tempDirectory("mode-tar")
      val longName = s"pkg/${"nested/" * 14}long-tool"
      val tar      = tarBytesWithModes(Vector(
        ("pkg/tool", "tool", octal("0755")),
        ("pkg/data", "data", octal("0644")),
        (longName, "long", octal("0755"))
      ))
      withPlainModes(tempRoot, "tar members keep their execute bit"): plain =>
        Vector(ArchiveType.TarGz -> gzipped(tar), ArchiveType.TarXz -> xzCompressed(tar)).foreach:
          (archiveType, bytes) =>
            val staging =
              extracted(tempRoot, archiveType, bytes, directories = Vector("pkg" -> "."))

            assertExecutable(staging.resolve("tool"), plain)
            assertExecutable(staging.resolve(longName.stripPrefix("pkg/")), plain)
            assertPlain(staging.resolve("data"), plain)

    test("tar header mode never carries setuid, setgid, sticky or write bits"):
      val tempRoot = tempDirectory("mode-tar-special")
      val tarGz    = gzipped(tarBytesWithModes(Vector(
        ("pkg/set-id", "x", octal("6777")),
        ("pkg/sticky", "x", octal("1777")),
        ("pkg/other-write", "x", octal("0757")),
        ("pkg/sticky-plain", "x", octal("1666"))
      )))
      withPlainModes(tempRoot, "tar header mode never carries special or write bits"): plain =>
        val staging =
          extracted(tempRoot, ArchiveType.TarGz, tarGz, directories = Vector("pkg" -> "."))

        assertExecutable(staging.resolve("set-id"), plain)
        assertExecutable(staging.resolve("sticky"), plain)
        assertExecutable(staging.resolve("other-write"), plain)
        assertPlain(staging.resolve("sticky-plain"), plain)

    test("zip members keep the execute bit their Unix central-directory record carries"):
      val tempRoot = tempDirectory("mode-zip")
      // MS-DOS (host 0) records no Unix mode, so its executable-looking attributes must be ignored,
      // and a symlink-typed entry is extracted as a file holding the link text.
      val zip = zipArchiveWithUnixModes(
        Vector(
          "pkg/tool" -> "tool",
          "pkg/mac"  -> "mac",
          "pkg/bare" -> "bare",
          "pkg/data" -> "data",
          "pkg/dos"  -> "dos",
          "pkg/link" -> "link"
        ),
        Map(
          "pkg/tool" -> (3, octal("100755")),
          "pkg/mac"  -> (19, octal("100755")),
          "pkg/bare" -> (3, octal("0755")),
          "pkg/data" -> (3, octal("100644")),
          "pkg/dos"  -> (0, octal("100755")),
          "pkg/link" -> (3, octal("120777"))
        )
      )
      withPlainModes(tempRoot, "zip members keep their central-directory execute bit"): plain =>
        val staging = extracted(tempRoot, ArchiveType.Zip, zip, directories = Vector("pkg" -> "."))

        assertExecutable(staging.resolve("tool"), plain)
        assertExecutable(staging.resolve("mac"), plain)
        assertExecutable(staging.resolve("bare"), plain)
        assertPlain(staging.resolve("data"), plain)
        assertPlain(staging.resolve("dos"), plain)
        assertPlain(staging.resolve("link"), plain)

    test("ZIP64 end records are followed to the member modes"):
      val tempRoot = tempDirectory("mode-zip64")
      val zip      = zipArchiveWithUnixModes(
        Vector("pkg/alpha" -> "alpha"),
        Map("pkg/alpha"    -> (3, octal("100755")))
      )
      withPlainModes(tempRoot, "ZIP64 end records are followed to the member modes"): plain =>
        val staging = extracted(
          tempRoot,
          ArchiveType.Zip,
          asZip64(zip),
          files = Vector("pkg/alpha" -> "bin/alpha")
        )

        assertExecutable(staging.resolve("bin/alpha"), plain)

      // A saturated offset is only a ZIP64 marker; without a locator it points past the archive.
      assertRejectedKeepingInstall(
        tempRoot,
        ArchiveType.Zip,
        withEndRecordField(zip, 16, 0xffffffffL, 4),
        "malformed zip central directory"
      )
      assertRejectedKeepingInstall(
        tempRoot,
        ArchiveType.Zip,
        withLocatorOffset(asZip64(zip), Long.MaxValue),
        "malformed zip central directory"
      )

    test("a member mapped to several targets gets the same mode at every target"):
      val tempRoot = tempDirectory("mode-fan-out")
      val tarGz    = gzipped(tarBytesWithModes(Vector(
        ("pkg/tool", "tool", octal("0755")),
        ("pkg/data", "data", octal("0644"))
      )))
      val zip = zipArchiveWithUnixModes(
        Vector("pkg/tool" -> "tool", "pkg/data"               -> "data"),
        Map("pkg/tool"    -> (3, octal("100755")), "pkg/data" -> (3, octal("100644")))
      )
      withPlainModes(tempRoot, "a member gets the same mode at every target"): plain =>
        Vector(ArchiveType.TarGz -> tarGz, ArchiveType.Zip -> zip).foreach: (archiveType, bytes) =>
          val staging = extracted(
            tempRoot,
            archiveType,
            bytes,
            files = Vector("pkg/tool" -> "bin/alpha", "pkg/data" -> "bin/data"),
            directories = Vector("pkg" -> "share")
          )

          assertExecutable(staging.resolve("bin/alpha"), plain)
          assertExecutable(staging.resolve("share/tool"), plain)
          assertPlain(staging.resolve("bin/data"), plain)
          assertPlain(staging.resolve("share/data"), plain)

    test("a Go-like toolchain installed by a directory mapping can run its unlisted helpers"):
      val tempRoot = tempDirectory("mode-go-toolchain")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, goToolchainYaml(appsDir))
      val service  = statefulService(tempRoot, FakeBinaryDownloadClient.success(goToolchainTarGz))
      withPlainModes(tempRoot, "a Go-like toolchain can run its unlisted helpers"): plain =>
        val first = service.apply(applyOptions(config))

        assert(first.status == InstallerRunStatus.Succeeded)
        val goRoot = appsDir.resolve("go")
        assertExecutable(goRoot.resolve("pkg/tool/linux_amd64/compile"), plain)
        assertExecutable(goRoot.resolve("pkg/tool/linux_amd64/link"), plain)
        assertPlain(goRoot.resolve("src/README.md"), plain)
        assert(permissions(goRoot.resolve("bin/go")) == permissionsOf("rwxr-xr-x"))
        assert(service.apply(applyOptions(config)).skippedTools == 1)

    test("the first apply after upgrading restores helper execute bits an older release dropped"):
      val tempRoot = tempDirectory("mode-go-upgrade")
      val appsDir  = tempRoot.resolve("apps")
      val config   = writeConfig(tempRoot, goToolchainYaml(appsDir))
      val service  = statefulService(tempRoot, FakeBinaryDownloadClient.success(goToolchainTarGz))
      withPlainModes(tempRoot, "the first apply after upgrading restores execute bits"): plain =>
        assert(service.apply(applyOptions(config)).status == InstallerRunStatus.Succeeded)
        // Stand in for an install made by a release that kept no archive modes: the unlisted helper
        // lost its execute bit, and the metadata carries no install-spec digest. That missing
        // digest, not the helper's mode, is what makes the next apply reinstall.
        val goRoot  = appsDir.resolve("go")
        val compile = goRoot.resolve("pkg/tool/linux_amd64/compile")
        val _       = Files.setPosixFilePermissions(compile, plain.file.asJava)
        rewriteAsLegacyMetadata(goRoot)

        val upgraded = service.apply(applyOptions(config))

        assert(upgraded.status == InstallerRunStatus.Succeeded)
        assert(upgraded.skippedTools == 0)
        assertExecutable(compile, plain)
        assert(service.apply(applyOptions(config)).skippedTools == 1)

    test(
      "a zip whose central directory is missing, malformed, multi-disk, oversized, misplaced or lists a member twice is rejected and the previous install is kept"
    ):
      val tempRoot        = tempDirectory("mode-zip-rejected")
      val zip             = zipArchive(Vector("pkg/alpha" -> "alpha"))
      val directoryOffset = littleEndianAt(zip, zip.length - 22 + 16, 4)
      val misaligned      = withEndRecordField(zip, 16, directoryOffset + 1L, 4)
      val cases           = Vector(
        zip.dropRight(22) -> "zip end of central directory record not found",
        // The end record is searched for only in the last 64 KiB, as the JDK's ZipFile does.
        (zip ++ Array.fill[Byte](128 * 1024)(0)) -> "zip end of central directory record not found",
        withEndRecordField(zip, 4, 1L, 2)        -> "multi-disk zip archives are not supported",
        withEndRecordField(zip, 12, 64L * 1024L * 1024L + 1L, 4) ->
          "zip central directory exceeds 67108864 bytes",
        misaligned                                 -> "malformed zip central directory",
        (misaligned :+ 0.toByte)                   -> "malformed zip central directory",
        withMalformedCentralName(zip, "pkg/alpha") -> "malformed zip central directory",
        zipArchiveWithDuplicateLocalEntries(
          Vector("pkg/alpha" -> "alpha"),
          centralNames = Vector("pkg/alpha", "pkg/alpha")
        ) -> "duplicate archive member: pkg/alpha"
      )

      cases.foreach: (bytes, message) =>
        assertRejectedKeepingInstall(tempRoot, ArchiveType.Zip, bytes, message)

    test(
      "a tar file member whose mode field is not octal is rejected and the previous install is kept"
    ):
      val tempRoot = tempDirectory("mode-tar-rejected")
      Vector(
        modeField("0000x55\u0000"),
        Array(0x80.toByte) ++ Array.fill[Byte](7)(0)
      ).foreach: field =>
        assertRejectedKeepingInstall(
          tempRoot,
          ArchiveType.TarGz,
          tarGzWithRawModes(Vector(("pkg/alpha", '0', field))),
          "invalid tar entry mode"
        )

      withPlainModes(tempRoot, "a space-padded octal tar mode is read"): plain =>
        val spacePadded = extracted(
          tempRoot,
          ArchiveType.TarGz,
          tarGzWithRawModes(Vector(("pkg/alpha", '0', modeField("   755 \u0000")))),
          files = Vector("pkg/alpha" -> "bin/alpha")
        )

        assertExecutable(spacePadded.resolve("bin/alpha"), plain)

      // Only file members' modes are read, so a directory header's mode is no reason to refuse.
      val oddDirectory = extracted(
        tempRoot,
        ArchiveType.TarGz,
        tarGzWithRawModes(Vector(
          ("pkg/", '5', modeField("garbage\u0000")),
          ("pkg/alpha", '0', modeField("0000644\u0000"))
        )),
        files = Vector("pkg/alpha" -> "bin/alpha")
      )
      assert(Files.readString(oddDirectory.resolve("bin/alpha")) == "alpha")

    test("the zip central directory's entry count is enforced before any member is written"):
      val tempRoot = tempDirectory("mode-zip-count")
      val artifact = Files.write(
        tempRoot.resolve("two.zip"),
        zipArchive(Vector("pkg/first" -> "first", "pkg/second" -> "second"))
      )
      val staging = Files.createDirectory(tempRoot.resolve("stage"))
      val archive = archiveTool(
        tempRoot.resolve("install"),
        ArchiveType.Zip,
        files = Vector("pkg/first" -> "bin/first", "pkg/second" -> "bin/second")
      ).download.archive.getOrElse(abort("expected an archive download"))
      val limits = ArchiveExtractionLimits(
        maxExtractedBytes = 1024L,
        maxInflatedBytes = 1024L,
        maxEntries = 1,
        timeBudgetMillis = 60_000L
      )

      val result = ArchiveExtractor.extractFile(archive, artifact, staging, limits)

      assert(result.left.exists(_.contains("archive exceeds max entry count")))
      assert(!Files.exists(staging.resolve("bin/first")))

    test("a zip comment containing an end-record signature does not hide the real one"):
      val tempRoot = tempDirectory("mode-zip-comment")
      val comments = Vector(
        // The fake record's comment-length field falls inside the spaces, so its comment would run
        // far past the end of the file.
        "PK\u0005\u0006" + " " * 40,
        // The fake record is whole and its empty comment fits, but it does not close the file, so
        // the record that does is still preferred.
        "PK\u0005\u0006" + "\u0000" * 18 + "release notes"
      )
      withPlainModes(tempRoot, "a zip comment does not hide the real end record"): plain =>
        comments.foreach: comment =>
          val zip = zipArchiveWithUnixModes(
            Vector("pkg/alpha" -> "alpha"),
            Map("pkg/alpha"    -> (3, octal("100755"))),
            comment = comment
          )
          val staging =
            extracted(tempRoot, ArchiveType.Zip, zip, files = Vector("pkg/alpha" -> "bin/alpha"))

          assertExecutable(staging.resolve("bin/alpha"), plain)

    test("a zip padded after its end record keeps its execute bits"):
      val tempRoot = tempDirectory("mode-zip-padded")
      val entries  = Vector("pkg/alpha" -> "alpha")
      val modes    = Map("pkg/alpha" -> (3, octal("100755")))
      // Extraction before archive modes were kept never read past the central directory, so a
      // release zip a server padded with zeros installed; it still must.
      val padded = Vector(
        zipArchiveWithUnixModes(entries, modes),
        zipArchiveWithUnixModes(entries, modes, comment = "release build"),
        asZip64(zipArchiveWithUnixModes(entries, modes))
      ).map(_ ++ Array.fill[Byte](512)(0))
      withPlainModes(tempRoot, "a zip padded after its end record keeps its execute bits"): plain =>
        padded.foreach: bytes =>
          val staging = extracted(
            tempRoot,
            ArchiveType.Zip,
            bytes,
            files = Vector("pkg/alpha" -> "bin/alpha")
          )

          assertExecutable(staging.resolve("bin/alpha"), plain)

    test("a configured executables mode wins over the archive's execute bit"):
      Vector(
        ("0755", "0700", "rwx------"),
        ("0644", "0750", "rwxr-x---")
      ).foreach: (archiveMode, configuredMode, expected) =>
        val installDir = tempDirectory("mode-configured").resolve("alpha")
        val tool       = archiveTool(
          installDir,
          ArchiveType.TarGz,
          files = Vector("pkg/alpha" -> "bin/alpha")
        ).copy(executables =
          Vector(
            ResolvedExecutable("bin/alpha", ExecutableMode.fromString(configuredMode).toOption)
          )
        )
        val installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.success(gzipped(tarBytesWithModes(Vector(
            ("pkg/alpha", "alpha", octal(archiveMode))
          )))),
          InstallFileSystem.nio
        )

        val result = installer.installTool(tool)

        assertInstallSuccess(result, installDir.toString)
        assert(permissions(installDir.resolve("bin/alpha")) == permissionsOf(expected))

  /** The modes a plain mkdir and a plain new file get in the directory a test extracts into. */
  private final case class PlainModes(
      directory: Set[PosixFilePermission],
      file: Set[PosixFilePermission]
  )

  /**
   * Run `body` with the modes a sibling mkdir and new file get. Comparing with those, not with
   * fixed modes, keeps the umask of the machine running the test from deciding the outcome. A umask
   * that masks the owner's execute bit leaves nothing executable to compare with.
   */
  private def withPlainModes(tempRoot: Path, check: String)(body: PlainModes => Unit): Unit =
    val plain = PlainModes(
      permissions(Files.createDirectory(tempRoot.resolve("plain-mkdir"))),
      permissions(Files.createFile(tempRoot.resolve("plain-file")))
    )
    if plain.directory.contains(PosixFilePermission.OWNER_EXECUTE) then body(plain)
    else notVerified(check, "the umask masks the owner's execute bit, so no new file can run")

  /** Executable members get exactly what a plain mkdir gets: the umask decides who may run them. */
  private def assertExecutable(path: Path, plain: PlainModes): Unit =
    assert(permissions(path) == plain.directory)
    assertNoSpecialBits(path)

  /** Every other member gets exactly what a plain new file gets. */
  private def assertPlain(path: Path, plain: PlainModes): Unit =
    assert(permissions(path) == plain.file)
    assertNoSpecialBits(path)

  private def assertNoSpecialBits(path: Path): Unit =
    val mode = Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) match
      case value: Integer => value.intValue
      case other          => abort(s"expected an integer unix:mode for $path, got $other")
    assert((mode & octal("7000")) == 0)

  private def permissions(path: Path): Set[PosixFilePermission] =
    Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).asScala.toSet

  private def permissionsOf(symbolic: String): Set[PosixFilePermission] =
    PosixFilePermissions.fromString(symbolic).asScala.toSet

  /** Extract `bytes` with the given mappings into a fresh staging directory and return it. */
  private def extracted(
      tempRoot: Path,
      archiveType: ArchiveType,
      bytes: Array[Byte],
      files: Vector[(String, String)] = Vector.empty,
      directories: Vector[(String, String)] = Vector.empty
  ): Path =
    val artifact = Files.write(Files.createTempFile(tempRoot, "artifact-", ".archive"), bytes)
    val staging  = Files.createTempDirectory(tempRoot, "stage-")
    val archive  = archiveTool(tempRoot.resolve("install"), archiveType, files, directories)
      .download.archive.getOrElse(abort("expected an archive download"))
    ArchiveExtractor.extractFile(archive, artifact, staging) match
      case Right(())     => staging
      case Left(message) => abort(s"expected extraction to succeed, got \"$message\"")

  /**
   * Install `bytes` over a previous install, mapping "pkg/alpha" to "bin/alpha", and assert that
   * extraction failed with `message`, the previous install is untouched, and no staging is left.
   */
  private def assertRejectedKeepingInstall(
      tempRoot: Path,
      archiveType: ArchiveType,
      bytes: Array[Byte],
      message: String
  ): Unit =
    val installDir   = Files.createTempDirectory(tempRoot, "rejected-").resolve("alpha")
    val existingFile = installDir.resolve("bin/alpha")
    Files.createDirectories(existingFile.getParent)
    Files.writeString(existingFile, "existing")

    val result = installArchive(installDir, bytes, archiveType)

    assertArchiveExtractionFailed(result, message)
    assert(Files.readString(existingFile) == "existing")
    assert(!hasStagedInstall(installDir.getParent, "alpha"))

  private def modeField(value: String): Array[Byte] = value.getBytes(StandardCharsets.US_ASCII)

  /**
   * A tar.gz of (name, type flag, raw 8-byte mode field) members. File members carry "alpha" as
   * their payload; directory members carry none.
   */
  private def tarGzWithRawModes(entries: Vector[(String, Char, Array[Byte])]): Array[Byte] =
    gzippedTar: tar =>
      entries.foreach: (name, entryType, field) =>
        val payload =
          if entryType == '0' then "alpha".getBytes(StandardCharsets.UTF_8)
          else Array.emptyByteArray
        val header = tarHeader(name, payload.length.toLong, entryType)
        System.arraycopy(field, 0, header, 100, field.length)
        tar.write(header)
        tar.write(payload)
        tar.write(Array.fill[Byte]((512 - payload.length % 512) % 512)(0))

  /**
   * A Go-like toolchain whose unlisted helpers under pkg/tool are executable only by their mode.
   */
  private def goToolchainTarGz: Array[Byte] = gzipped(tarBytesWithModes(Vector(
    ("go/bin/go", "go", octal("0755")),
    ("go/bin/gofmt", "gofmt", octal("0755")),
    ("go/pkg/tool/linux_amd64/compile", "compile", octal("0755")),
    ("go/pkg/tool/linux_amd64/link", "link", octal("0755")),
    ("go/src/README.md", "readme", octal("0644"))
  )))

  private def goToolchainYaml(appsDir: Path): String =
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: go-toolchain
       |spec:
       |  policy:
       |    appsDir: "$appsDir"
       |  vars: {}
       |  versions:
       |    go: "1.23.0"
       |  plan:
       |    - name: go
       |      kind: binary-tool
       |      spec:
       |        versionRef: go
       |        installDir: "$appsDir/go"
       |        download:
       |          url: https://example.invalid/go.linux-amd64.tar.gz
       |          filename: go.linux-amd64.tar.gz
       |          archive:
       |            type: tar.gz
       |            extract:
       |              directories:
       |                - from: go
       |                  to: "."
       |        executables:
       |          - path: bin/go
       |          - path: bin/gofmt
       |""".stripMargin
