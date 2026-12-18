package binstaller.core

import binstaller.config.ArchiveExtract
import binstaller.config.ArchiveSpec
import binstaller.config.ArchiveType
import binstaller.config.ChecksumAlgorithm
import binstaller.config.ExtractMapping
import binstaller.config.Sha256Digest
import binstaller.config.ValidationError
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Extracting archives safely: mappings, traversal refusal, and the expansion budget. */
object ArchiveExtractionTest extends TestSuite with CoreTestSupport:

  val tests: Tests = Tests:
    test("zip archive file mapping lands at configured relative target path"):
      val tempRoot   = tempDirectory("core-zip")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(zipArchive(Vector("pkg/alpha" -> "zip-alpha"))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.Zip,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "zip-alpha")

    test("tar.gz archive file mapping lands at configured relative target path"):
      val tempRoot   = tempDirectory("core-targz")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarGzArchive(Vector("pkg/alpha" -> "tar-alpha"))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "tar-alpha")

    test("tar.gz directory mapping moves extracted root directory into install root"):
      val tempRoot   = tempDirectory("core-targz-dir")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarGzArchive(Vector(
          "alpha-root/bin/alpha"    -> "alpha",
          "alpha-root/share/readme" -> "docs"
        ))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        directories = Vector("alpha-root" -> ".")
      ))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "alpha")
      assert(Files.readString(installDir.resolve("share/readme")) == "docs")

    test("tar.gz root directory entries do not fail extraction"):
      val tempRoot   = tempDirectory("core-targz-root-dir")
      val installDir = tempRoot.resolve("alpha")
      val installer  = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarGzArchiveWithDirectories(
          directories = Vector("./"),
          files = Vector("./jj" -> "jujutsu")
        )),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("jj" -> "bin/jj"),
        executable = "bin/jj"
      ))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/jj")) == "jujutsu")

    test("a current-directory directory source maps the whole archive"):
      val tempRoot   = tempDirectory("core-targz-dot-source")
      val installDir = tempRoot.resolve("alpha")

      val result = installArchive(
        installDir,
        tarGzArchive(Vector("bin/alpha" -> "alpha", "LICENSE" -> "mit")),
        files = Vector.empty,
        directories = Vector("." -> ".")
      )

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "alpha")
      assert(Files.readString(installDir.resolve("LICENSE")) == "mit")

    test("two directory mappings of the archive root are a named duplicate source"):
      val tempRoot = tempDirectory("core-targz-dot-source-duplicate")

      val result = installArchive(
        tempRoot.resolve("alpha"),
        tarGzArchive(Vector("bin/alpha" -> "alpha")),
        files = Vector.empty,
        directories = Vector("." -> ".", "./" -> "copy")
      )

      assertArchiveExtractionFailed(result, "duplicate archive source: .")

    test("a directory mapping may name the current directory on both sides at plan time"):
      val archive = onlyTool(resolve(archiveMappingYaml("directories", ".", "."))).download.archive

      assert(archive.map(_.directories) == Some(Vector(ResolvedExtractMapping(".", "."))))

    test("a file mapping that names the current directory is refused at plan time"):
      // A file mapping names a file on both sides. The current directory can only fail later, at
      // apply, after the artifact has been downloaded.
      val mappingPath  = "spec.plan[0].spec.download.archive.extract.files[0]"
      val sourceErrors = resolveErrors(archiveMappingYaml("files", ".", "bin/alpha"))
      val targetErrors = resolveErrors(archiveMappingYaml("files", "alpha", "."))

      assert(sourceErrors.contains(
        ValidationError(s"$mappingPath.from", "archive source must not be current directory")
      ))
      assert(targetErrors.contains(
        ValidationError(s"$mappingPath.to", "archive target must not be current directory")
      ))

    test("a longer spelling of the current directory is still the current directory"):
      // "./." passes a comparison with "." and then normalizes to the root of the mapping.
      val mappingPath  = "spec.plan[0].spec.download.archive.extract.files[0]"
      val sourceErrors = resolveErrors(archiveMappingYaml("files", "./.", "bin/alpha"))

      assert(sourceErrors.contains(
        ValidationError(s"$mappingPath.from", "archive source must not be current directory")
      ))

    test("archive entries that escape staging are rejected and preserve existing install"):
      val tempRoot     = tempDirectory("core-zip-slip")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(zipArchive(Vector("../evil" -> "bad"))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.Zip,
        files = Vector("../evil" -> "bin/alpha")
      ))

      assert(result.left.exists(_.isInstanceOf[ToolInstallError.ArchiveExtractionFailed]))
      assert(Files.readString(existingFile) == "existing")

    test("tar members that escape staging are rejected and preserve existing install"):
      assertTarMembersRejected(
        tarGzArchive,
        Vector(
          "../evil"       -> "escapes staging directory",
          "/etc/evil"     -> "archive path is absolute",
          "pkg\\..\\evil" -> "contains backslash"
        )
      )

    test("tar members whose escaping names arrive via GNU long links are rejected"):
      // The header's 100-byte name field holds only a benign prefix; the escaping name reaches
      // the reader solely through the "@LongLink" payload, which is what must be validated.
      assertTarMembersRejected(
        tarGzArchiveWithLongNames,
        Vector(
          s"pkg/${"nested/" * 14}../evil"   -> "escapes staging directory",
          "/etc/evil"                       -> "archive path is absolute",
          s"pkg/${"nested/" * 14}evil\\win" -> "contains backslash"
        )
      )

    test("tar members whose escaping names arrive via PAX path records are rejected"):
      // Same shape as the GNU long-link case, with the name carried by a 'x' header's "path"
      // record instead of a "@LongLink" pseudo-entry.
      assertTarMembersRejected(
        tarGzArchiveWithPaxNames,
        Vector(
          s"pkg/${"nested/" * 14}../evil"   -> "escapes staging directory",
          "/etc/evil"                       -> "archive path is absolute",
          s"pkg/${"nested/" * 14}evil\\win" -> "contains backslash"
        )
      )

    test("archive install verifies the checksum before extraction and leaves no staging dir"):
      // The archive's only member escapes staging: if extraction ran before digest verification
      // the result would be ArchiveExtractionFailed, so ChecksumMismatch here proves the order.
      val tempRoot   = tempDirectory("core-targz-checksum")
      val installDir = tempRoot.resolve("alpha")

      val result = installArchive(
        installDir,
        tarGzArchive(Vector("../evil" -> "bad")),
        checksum = Some(ResolvedChecksum(
          ChecksumAlgorithm.Sha256,
          digest("0" * 64),
          ResolvedChecksumSource.Configured
        ))
      )

      assert(result.left.exists(_.isInstanceOf[ToolInstallError.ChecksumMismatch]))
      assert(!hasStagedInstall(tempRoot, "alpha"))
      assert(!Files.exists(installDir))

    test("duplicate zip archive members are rejected before replacement"):
      val tempRoot     = tempDirectory("core-zip-duplicate")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      // The central directory lists the member once, so only the streamed local headers repeat it.
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(zipArchiveWithDuplicateLocalEntries(
          Vector("pkg/alpha" -> "first", "pkg/alpha" -> "second"),
          centralNames = Vector("pkg/alpha")
        )),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.Zip,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("duplicate archive member")
        case _ => false)
      assert(Files.readString(existingFile) == "existing")

    test("normalized duplicate explicit sources are rejected before replacement"):
      val tempRoot     = tempDirectory("core-zip-duplicate-source")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(zipArchive(Vector("pkg/alpha" -> "replacement"))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.Zip,
        files = Vector("pkg/alpha" -> "bin/alpha", "pkg/./alpha" -> "copy/alpha")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("duplicate archive source")
        case _ => false)
      assert(Files.readString(existingFile) == "existing")

    test("normalized duplicate directory sources are rejected before replacement"):
      val tempRoot     = tempDirectory("core-zip-duplicate-directory-source")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(zipArchive(Vector("pkg/alpha" -> "replacement"))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.Zip,
        directories = Vector("pkg" -> "bin", "pkg/./" -> "copy")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("duplicate archive source: pkg")
        case _ => false)
      assert(Files.readString(existingFile) == "existing")
      assert(!hasStagedInstall(tempRoot, "alpha"))

    test("the same normalized source cannot be declared as both a file and a directory"):
      val tempRoot  = tempDirectory("core-zip-conflicting-source")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(zipArchive(Vector("pkg/alpha" -> "replacement"))),
        InstallFileSystem.nio
      )
      val result = installer.installTool(archiveTool(
        tempRoot.resolve("alpha"),
        ArchiveType.Zip,
        files = Vector("pkg/alpha" -> "bin/alpha"),
        directories = Vector("pkg/./alpha" -> "copy")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("duplicate archive source: pkg/alpha")
        case _ => false)
      assert(!Files.exists(tempRoot.resolve("alpha")))
      assert(!hasStagedInstall(tempRoot, "alpha"))

    test("tar.gz hardlink metadata is rejected before replacement"):
      val tempRoot     = tempDirectory("core-targz-hardlink")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarGzArchiveWithEntryTypes(Vector(
          ("pkg/alpha", "", '1')
        ))),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("unsafe archive link entry")
        case _ => false)
      assert(Files.readString(existingFile) == "existing")

    test("tar.xz extraction uses the validated in-process archive path"):
      val tempRoot        = tempDirectory("core-tarxz")
      val installDir      = tempRoot.resolve("zig")
      val commandExecutor = RecordingCommandExecutor()
      val installer       = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(tarXzArchive(Vector("zig-root/bin/zig" -> "zig"))),
        InstallFileSystem.nio,
        commandExecutor
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarXz,
        directories = Vector("zig-root" -> "."),
        executable = "bin/zig"
      ))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/zig")) == "zig")
      assert(commandExecutor.commands.isEmpty)

    test("tar.xz declaring an oversized LZMA2 dictionary is refused by the decoder memory limit"):
      val tempRoot   = tempDirectory("core-tarxz-dictionary")
      val installDir = tempRoot.resolve("zig")

      val result = installArchive(
        installDir,
        tarXzArchiveDeclaringGiBDictionary(Vector("zig-root/bin/zig" -> "zig")),
        archiveType = ArchiveType.TarXz,
        files = Vector.empty,
        directories = Vector("zig-root" -> "."),
        executable = "bin/zig"
      )

      assertArchiveExtractionFailed(result, "memory")

    test("tar.gz GNU long-name member is extracted under its full path"):
      // Regression guard for issue #2: GNU tar stores a path longer than the 100-byte header field
      // in a preceding "@LongLink" pseudo-entry (typeflag 'L'), which the reader used to reject as
      // an unsupported entry type before ever reaching the member it names.
      val tempRoot   = tempDirectory("core-targz-longname")
      val installDir = tempRoot.resolve("alpha")
      val longName   = s"pkg/${"nested/" * 15}alpha"
      assert(longName.length > 100)

      val result = installArchive(
        installDir,
        tarGzArchiveWithLongNames(Vector(longName -> "long-alpha")),
        files = Vector(longName -> "bin/alpha")
      )

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "long-alpha")

    test("tar.xz directory mapping extracts members whose names arrive via @LongLink"):
      // The exact shape of the zig release artifact: a tar.xz whose tree is pulled in by a single
      // directory mapping and whose deepest paths are carried by GNU long-name headers.
      val tempRoot        = tempDirectory("core-tarxz-longname")
      val installDir      = tempRoot.resolve("zig")
      val longName        = s"zig-root/lib/libc/include/${"generic-freebsd/" * 6}header.h"
      val commandExecutor = RecordingCommandExecutor()
      assert(longName.length > 100)

      val result = installArchive(
        installDir,
        tarXzArchiveWithLongNames(Vector("zig-root/bin/zig" -> "zig", longName -> "header")),
        archiveType = ArchiveType.TarXz,
        files = Vector.empty,
        directories = Vector("zig-root" -> "."),
        executable = "bin/zig",
        commandExecutor = commandExecutor
      )

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/zig")) == "zig")
      assert(Files.readString(installDir.resolve(longName.stripPrefix("zig-root/"))) == "header")
      assert(commandExecutor.commands.isEmpty)

    test("tar.gz metadata payload larger than the cap is rejected before allocation"):
      // A metadata payload is read whole, ahead of any byte budget, so its own cap is what stops a
      // header that declares a gigabyte of "path".
      val tempRoot   = tempDirectory("core-targz-longname-huge")
      val installDir = tempRoot.resolve("alpha")
      // Written by hand: the header declares a gigabyte of payload and then supplies none of it,
      // which is precisely the archive a well-formed builder would refuse to produce.
      val archive = gzippedTar: gzip =>
        gzip.write(tarHeader("././@LongLink", 1024L * 1024L * 1024L, 'L'))

      val result = installArchive(installDir, archive)

      assertArchiveExtractionFailed(result, "tar metadata entry exceeds")

    test("tar.gz stream of nothing but long-name headers trips the entry budget"):
      // Long-name headers never reach a member, so they must be counted as they are read or a
      // crafted archive would spin forever without ever charging the entry or time budget.
      val tempRoot   = tempDirectory("core-targz-longname-count")
      val installDir = tempRoot.resolve("alpha")
      // Streamed straight into the gzip stream: this is roughly 64 MiB of uncompressed tar.
      val archive = gzippedTar: gzip =>
        val total = ArchiveExtractor.maxEntries + 1
        var index = 0
        while index < total do
          gzip.write(tarHeader("././@LongLink", 6, 'L'))
          gzip.write("pkg/a".getBytes(StandardCharsets.UTF_8) :+ 0.toByte)
          gzip.write(Array.fill[Byte](506)(0))
          index += 1

      val result = installArchive(installDir, archive)

      assertArchiveExtractionFailed(result, "max entry count")

    test("tar.gz long link-target metadata still rejects the link it names"):
      // A 'K' header carries a long link target; consuming its payload is what lets the link entry
      // that follows be reported as a link rather than as garbled header bytes.
      val tempRoot   = tempDirectory("core-targz-longlink-target")
      val installDir = tempRoot.resolve("alpha")
      val target     = ("../" * 40) + "etc/passwd"
      val bytes      = target.getBytes(StandardCharsets.UTF_8) :+ 0.toByte
      val archive    = gzippedTar: gzip =>
        gzip.write(tarHeader("././@LongLink", bytes.length, 'K'))
        gzip.write(bytes)
        gzip.write(Array.fill[Byte]((512 - (bytes.length % 512)) % 512)(0))
        gzip.write(tarHeader("pkg/alpha", 0, '2'))

      val result = installArchive(installDir, archive)

      assertArchiveExtractionFailed(result, "unsafe archive link entry: pkg/alpha")

    test("tar.gz PAX extended header supplies the member's full path"):
      // bsdtar and Go's archive/tar solve the same 100-byte problem with a PAX extended header
      // (typeflag 'x') carrying a "path" attribute instead of a GNU @LongLink pseudo-entry.
      val tempRoot   = tempDirectory("core-targz-pax")
      val installDir = tempRoot.resolve("alpha")
      val longName   = s"pkg/${"nested/" * 15}alpha"
      assert(longName.length > 100)

      val result = installArchive(
        installDir,
        tarGzArchiveWithPaxNames(Vector(longName -> "pax-alpha")),
        files = Vector(longName -> "bin/alpha")
      )

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "pax-alpha")

    test("tar.gz PAX global header is consumed without disturbing the members after it"):
      // A global header describes the archive, not the next member — git archive writes one
      // carrying only a comment. It must be skipped whole, records and all.
      val tempRoot   = tempDirectory("core-targz-pax-global")
      val installDir = tempRoot.resolve("alpha")
      val archive    = gzippedTar: gzip =>
        writePaxHeader(gzip, 'g', Vector("comment" -> ("0" * 40)))
        writePaxHeader(gzip, 'x', Vector("path" -> "pkg/alpha"))
        writeTarMember(gzip, "pkg/alpha", "global-alpha")

      val result = installArchive(installDir, archive)

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "global-alpha")

    test("tar.gz PAX size attribute overrides the header size field"):
      // A member too large for the 12-byte octal size field declares its real length in PAX.
      // Ignoring that would resume reading the next header from the middle of the payload.
      val tempRoot   = tempDirectory("core-targz-pax-size")
      val installDir = tempRoot.resolve("alpha")
      val payload    = "pax-sized".getBytes(StandardCharsets.UTF_8)
      val archive    = gzippedTar: gzip =>
        writePaxHeader(gzip, 'x', Vector("size" -> payload.length.toString))
        // Written by hand: the ustar header understates the member, exactly as it must when the
        // real size does not fit the octal field.
        gzip.write(tarHeader("pkg/alpha", 0, '0'))
        gzip.write(payload)
        gzip.write(Array.fill[Byte]((512 - (payload.length % 512)) % 512)(0))

      val result = installArchive(installDir, archive)

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "pax-sized")

    test("tar.gz PAX record whose length prefix is a lie is rejected"):
      // A record length that does not match its own bytes would walk the parser off the record
      // boundary; it is refused rather than salvaged.
      val tempRoot   = tempDirectory("core-targz-pax-malformed")
      val installDir = tempRoot.resolve("alpha")
      // Written by hand: the "99" length prefix is the lie under test, so the record must not go
      // through the builder that would compute a truthful one.
      val payload = "99 path=pkg/alpha\n".getBytes(StandardCharsets.UTF_8)
      val archive = gzippedTar: gzip =>
        gzip.write(tarHeader("PaxHeaders.0/entry", payload.length, 'x'))
        gzip.write(payload)
        gzip.write(Array.fill[Byte]((512 - (payload.length % 512)) % 512)(0))
        gzip.write(tarHeader("pkg/alpha", 0, '0'))

      val result = installArchive(installDir, archive)

      assertArchiveExtractionFailed(result, "malformed tar extended header record")

    test("file and directory fan-out charges both disk copies but inflates once"):
      val tempRoot = tempDirectory("core-archive-fanout-budget")
      val artifact = tempRoot.resolve("alpha.tar.gz")
      val staging  = tempRoot.resolve("stage")
      val payload  = "tool-bytes".getBytes(StandardCharsets.UTF_8)
      Files.write(artifact, tarGzArchive(Vector("pkg/tool" -> "tool-bytes")))
      Files.createDirectory(staging)
      val archive = archiveTool(
        tempRoot.resolve("install"),
        ArchiveType.TarGz,
        files = Vector("pkg/tool" -> "bin/alpha"),
        directories = Vector("pkg" -> "share")
      ).download.archive.get
      val limits = ArchiveExtractionLimits(
        maxExtractedBytes = payload.length.toLong * 2L - 1L,
        maxInflatedBytes = payload.length.toLong,
        maxEntries = 10,
        timeBudgetMillis = 5_000L
      )

      val result = ArchiveExtractor.extractFile(archive, artifact, staging, limits)

      assert(result.left.exists(_.contains("extracted byte limit")))
      assert(!result.left.exists(_.contains("inflated byte limit")))
      val sufficientStaging = Files.createDirectory(tempRoot.resolve("sufficient-stage"))
      val sufficient        = ArchiveExtractor.extractFile(
        archive,
        artifact,
        sufficientStaging,
        limits.copy(maxExtractedBytes = payload.length.toLong * 2L)
      )
      assert(sufficient.isRight)
      assert(Files.readString(sufficientStaging.resolve("bin/alpha")) == "tool-bytes")
      assert(Files.readString(sufficientStaging.resolve("share/tool")) == "tool-bytes")

    test("tar.gz unplanned member exceeding the byte budget is rejected during the single pass"):
      // Regression guard for the decompression-bomb DoS: an unplanned member declaring more bytes
      // than the aggregate budget must be rejected even though NONE of the bomb members are part of
      // the copy plan. The previous two-pass extractor skipped unplanned members with no budget.
      val tempRoot   = tempDirectory("core-targz-bomb")
      val installDir = tempRoot.resolve("alpha")
      val bytes      = gzippedTar: gzip =>
        writeTarMember(gzip, "pkg/alpha", "pkg-alpha")
        // Unplanned member declaring > maxInflatedBytes (4 GiB) while carrying no payload;
        // extraction must reject it at the up-front inflate charge rather than skip-inflate it
        // unbounded.
        gzip.write(tarHeader("pkg/bomb", 5000000000L, '0'))
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(bytes),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("inflated byte limit")
        case _ => false)

    test("tar.gz archive exceeding the max entry count is rejected"):
      val tempRoot   = tempDirectory("core-targz-count")
      val installDir = tempRoot.resolve("alpha")
      val bytes      = gzippedTar: gzip =>
        val total = ArchiveExtractor.maxEntries + 1
        var index = 0
        while index < total do
          gzip.write(tarHeader(s"pkg/file-$index", 0, '0'))
          index += 1
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(bytes),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/file-0" -> "bin/alpha")
      ))

      assert(result.left.exists:
        case ToolInstallError.ArchiveExtractionFailed(_, message) =>
          message.contains("max entry count")
        case _ => false)

    test("tar.gz base-256 encoded entry size is decoded without a NumberFormatException"):
      val tempRoot   = tempDirectory("core-targz-base256")
      val installDir = tempRoot.resolve("alpha")
      val content    = "base256".getBytes(StandardCharsets.UTF_8)
      val header     = tarHeader("pkg/alpha", 0, '0')
      // Overwrite the 12-byte size field (offset 124) with a GNU base-256 big-endian encoding: the
      // high bit of the first byte marks base-256, the value follows big-endian in the low bytes.
      header(124) = 0x80.toByte
      var index = 1
      while index < 12 do
        header(124 + index) = 0.toByte
        index += 1
      header(124 + 11) = content.length.toByte
      val bytes = gzippedTar: gzip =>
        gzip.write(header)
        gzip.write(content)
        gzip.write(Array.fill[Byte]((512 - (content.length % 512)) % 512)(0))
      val installer = DirectBinaryInstaller(
        FakeBinaryDownloadClient.success(bytes),
        InstallFileSystem.nio
      )

      val result = installer.installTool(archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ))

      assertInstallSuccess(result, installDir.toString)
      assert(Files.readString(installDir.resolve("bin/alpha")) == "base256")

    test(
      "tar extraction enforces custom ArchiveExtractionLimits on headers, PAX size, and metadata"
    ):
      val tempRoot = tempDirectory("core-tar-custom-limits")
      val archive  = archiveTool(
        tempRoot.resolve("install"),
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ).download.archive.get
      val tightLimits = ArchiveExtractionLimits(
        maxExtractedBytes = 64L,
        maxInflatedBytes = 32L,
        maxEntries = 10,
        timeBudgetMillis = 5_000L
      )

      // 1) Declared header size exceeding custom maxInflatedBytes fails immediately.
      val bigHeader = tempRoot.resolve("big-header.tar.gz")
      Files.write(
        bigHeader,
        gzippedTar(gzip => gzip.write(tarHeader("pkg/alpha", 64L, '0')))
      )
      val stage1 = Files.createDirectory(tempRoot.resolve("stage1"))
      assert(
        ArchiveExtractor.extractFile(archive, bigHeader, stage1, tightLimits)
          .left.exists(_.contains("inflated byte limit of 32 bytes"))
      )

      // 2) PAX size exceeding custom maxInflatedBytes fails immediately.
      val bigPax = tempRoot.resolve("big-pax.tar.gz")
      Files.write(
        bigPax,
        gzippedTar: gzip =>
          writePaxHeader(gzip, 'x', Vector("size" -> "64"))
          gzip.write(tarHeader("pkg/alpha", 0, '0'))
      )
      val stage2 = Files.createDirectory(tempRoot.resolve("stage2"))
      assert(
        ArchiveExtractor.extractFile(archive, bigPax, stage2, tightLimits)
          .left.exists(_.contains("inflated byte limit of 32 bytes"))
      )

      // 3) Metadata payload (global header) is charged against custom maxInflatedBytes.
      val bigMeta = tempRoot.resolve("big-meta.tar.gz")
      Files.write(
        bigMeta,
        gzippedTar: gzip =>
          writePaxHeader(gzip, 'g', Vector("comment" -> ("x" * 50)))
          writeTarMember(gzip, "pkg/alpha", "ok")
      )
      val stage3 = Files.createDirectory(tempRoot.resolve("stage3"))
      assert(
        ArchiveExtractor.extractFile(archive, bigMeta, stage3, tightLimits)
          .left.exists(_.contains("inflated byte limit of 32 bytes"))
      )

    test("truncated tar padding and control characters in tar names are rejected"):
      val tempRoot = tempDirectory("core-tar-padding-ctrl")
      val archive  = archiveTool(
        tempRoot.resolve("install"),
        ArchiveType.TarGz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ).download.archive.get

      // Truncated inside the 512-byte padding after a 3-byte member payload.
      val truncatedOut = java.io.ByteArrayOutputStream()
      val truncGzip    = java.util.zip.GZIPOutputStream(truncatedOut)
      truncGzip.write(tarHeader("pkg/alpha", 3, '0'))
      truncGzip.write("abc".getBytes(StandardCharsets.UTF_8))
      truncGzip.write(Array.fill[Byte](10)(0)) // Missing 499 padding bytes!
      truncGzip.close()
      val truncatedFile = tempRoot.resolve("truncated-pad.tar.gz")
      Files.write(truncatedFile, truncatedOut.toByteArray)
      val stageTrunc = Files.createDirectory(tempRoot.resolve("stage-trunc"))
      assert(
        ArchiveExtractor.extractFile(archive, truncatedFile, stageTrunc)
          .left.exists(_.contains("truncated tar archive"))
      )

      // Leading/trailing control characters in tar header name must not be silently trimmed.
      val ctrlArchive = tarGzArchive(Vector("\u001bpkg/alpha\n" -> "bad"))
      val ctrlResult  = installArchive(tempRoot.resolve("install-ctrl"), ctrlArchive)
      assertArchiveExtractionFailed(ctrlResult, "control character")

      // Corrupt gzip and xz headers fail cleanly without throwing.
      val corruptFile = tempRoot.resolve("corrupt.bin")
      Files.write(corruptFile, "not-compressed-bytes".getBytes(StandardCharsets.UTF_8))
      val stageGz = Files.createDirectory(tempRoot.resolve("stage-gz"))
      assert(ArchiveExtractor.extractFile(archive, corruptFile, stageGz).isLeft)
      val xzArchiveSpec = archiveTool(
        tempRoot.resolve("install-xz"),
        ArchiveType.TarXz,
        files = Vector("pkg/alpha" -> "bin/alpha")
      ).download.archive.get
      val stageXz = Files.createDirectory(tempRoot.resolve("stage-xz"))
      assert(ArchiveExtractor.extractFile(xzArchiveSpec, corruptFile, stageXz).isLeft)

    test(
      "ArchivePathSyntax.normalize classifies POSIX roots cleanly and ArchiveCopyPlan preserves file order"
    ):
      assert(ArchivePathSyntax.normalize("/") == Left("archive path is absolute: /"))
      assert(ArchivePathSyntax.normalize("/etc/evil") ==
        Left("archive path is absolute: /etc/evil"))
      assert(ArchivePathSyntax.normalize("") == Left("archive path must not be empty"))
      assert(ArchivePathSyntax.normalize(".") == Right("."))
      assert(ArchivePathSyntax.normalize("./") == Right("."))
      assert(ArchivePathSyntax.normalize("././.") == Right("."))
      assert(ArchivePathSyntax.normalize("./a//b/") == Right("a/b"))
      assert(ArchivePathSyntax.normalize("a/./b") == Right("a/b"))
      assert(ArchivePathSyntax.normalize("a/./b/") == Right("a/b"))
      assert(ArchivePathSyntax.normalize("a/.hidden/b") == Right("a/.hidden/b"))
      assert(ArchivePathSyntax.normalize("a/...") == Right("a/..."))

      // PathSyntaxRules.validate preserves exact violation priority in its single-pass scan.
      assert(PathSyntaxRules.validate(null) == Left(PathSyntaxRules.Violation.Empty))
      assert(PathSyntaxRules.validate("") == Left(PathSyntaxRules.Violation.Empty))
      assert(PathSyntaxRules.validate("   ") == Left(PathSyntaxRules.Violation.Empty))
      assert(PathSyntaxRules.validate("\u0000\t\n ") == Left(PathSyntaxRules.Violation.Empty))
      assert(PathSyntaxRules.validate("\u007f") ==
        Left(PathSyntaxRules.Violation.ControlCharacters))
      assert(PathSyntaxRules.validate(" \u0000a") ==
        Left(PathSyntaxRules.Violation.ControlCharacters))
      assert(PathSyntaxRules.validate("C:\\..\\a\u0000") ==
        Left(PathSyntaxRules.Violation.ControlCharacters))
      assert(PathSyntaxRules.validate("C:\\..") == Left(PathSyntaxRules.Violation.Backslashes))
      assert(PathSyntaxRules.validate("../\\a") == Left(PathSyntaxRules.Violation.Backslashes))
      assert(PathSyntaxRules.validate("C:/..") == Left(PathSyntaxRules.Violation.DrivePrefixed))
      assert(PathSyntaxRules.validate("c:../a") == Left(PathSyntaxRules.Violation.DrivePrefixed))
      assert(PathSyntaxRules.validate("..") == Left(PathSyntaxRules.Violation.TraversalSegments))
      assert(PathSyntaxRules.validate("../a") == Left(PathSyntaxRules.Violation.TraversalSegments))
      assert(PathSyntaxRules.validate("a/..") == Left(PathSyntaxRules.Violation.TraversalSegments))
      assert(PathSyntaxRules.validate("a/../b") ==
        Left(PathSyntaxRules.Violation.TraversalSegments))
      assert(PathSyntaxRules.validate("/..") == Left(PathSyntaxRules.Violation.TraversalSegments))
      assert(PathSyntaxRules.validate("a//..") == Left(PathSyntaxRules.Violation.TraversalSegments))
      assert(PathSyntaxRules.validate("a/...") == Right(()))
      assert(PathSyntaxRules.validate("a/..b") == Right(()))
      assert(PathSyntaxRules.validate("bin/alpha") == Right(()))

      // InstalledMetadata.isReservedMetadataPathNormalized matches root and nested edge cases.
      val normalizedStage = Path.of("/tmp/binstaller-stage").toAbsolutePath.normalize()
      assert(InstalledMetadata.isReservedMetadataPathNormalized(
        normalizedStage,
        normalizedStage.resolve(InstalledMetadata.versionFileName)
      ))
      assert(InstalledMetadata.isReservedMetadataPathNormalized(
        normalizedStage,
        normalizedStage.resolve(InstalledMetadata.checksumFileName).resolve("nested")
      ))
      assert(!InstalledMetadata.isReservedMetadataPathNormalized(normalizedStage, normalizedStage))
      assert(!InstalledMetadata.isReservedMetadataPathNormalized(
        normalizedStage,
        normalizedStage.resolve("bin").resolve(InstalledMetadata.versionFileName)
      ))
      assert(!InstalledMetadata.isReservedMetadataPathNormalized(
        normalizedStage,
        Path.of("/tmp/other").resolve(InstalledMetadata.versionFileName)
      ))
      val fsRoot = Path.of("/").toAbsolutePath.normalize()
      assert(InstalledMetadata.isReservedMetadataPathNormalized(
        fsRoot,
        fsRoot.resolve(InstalledMetadata.versionFileName)
      ))
      assert(!InstalledMetadata.isReservedMetadataPathNormalized(fsRoot, fsRoot))

      // With >= 5 missing files, finish() must report the first declared missing file deterministically.
      val tempRoot = tempDirectory("core-archive-order")
      val files    = Vector(
        "z-member" -> "bin/z",
        "a-member" -> "bin/a",
        "m-member" -> "bin/m",
        "b-member" -> "bin/b",
        "q-member" -> "bin/q",
        "c-member" -> "bin/c"
      )
      val archive = archiveTool(
        tempRoot.resolve("install"),
        ArchiveType.Zip,
        files = files
      ).download.archive.get
      val zipFile = tempRoot.resolve("empty.zip")
      Files.write(zipFile, zipArchive(Vector("other" -> "unused")))
      val stage  = Files.createDirectory(tempRoot.resolve("stage"))
      val result = ArchiveExtractor.extractFile(archive, zipFile, stage)
      assert(result == Left("archive member not found: z-member"))

    test(
      "TarStreamReader single-pass PAX parser handles ignored attributes, last-wins path/size, and rejects malformed framing"
    ):
      def tarEntry(name: String, typeFlag: Char, payload: Array[Byte]): Array[Byte] =
        val pad = (512 - (payload.length % 512)) % 512
        tarHeader(name, payload.length.toLong, typeFlag) ++ payload ++ Array.ofDim[Byte](pad)

      val payload  = "pax-hello".getBytes(StandardCharsets.UTF_8)
      val validPax = paxRecord("mtime", "1700000000.123") ++
        paxRecord("LIBARCHIVE.xattr.user.test", "ignored-value") ++
        paxRecord("path", "old/name") ++
        paxRecord("path", "pkg/final-bin") ++
        paxRecord("size", payload.length.toString)
      val tarBytes = tarEntry("PaxHeaders/entry", 'x', validPax) ++
        tarEntry("placeholder", '0', payload) ++
        Array.ofDim[Byte](1024)

      val budget  = ExtractedByteBudget(ArchiveExtractionLimits(1024L, 4096L, 64, 10_000L))
      val entries = scala.collection.mutable.ArrayBuffer.empty[(String, Long, String)]
      TarStreamReader.readEntries(java.io.ByteArrayInputStream(tarBytes), budget, () => ()):
        (entry, stream) =>
          val content = String(stream.readNBytes(entry.size.toInt), StandardCharsets.UTF_8)
          val _       = entries += ((entry.name, entry.size, content))
      assert(entries.toVector == Vector(("pkg/final-bin", payload.length.toLong, "pax-hello")))

      // Malformed ignored record (missing '=') must still be rejected.
      val badPax   = "14 mtime_no_eq\n".getBytes(StandardCharsets.US_ASCII)
      val badBytes = tarEntry("PaxHeaders/bad", 'x', badPax) ++ Array.ofDim[Byte](1024)
      val badErr   = scala.util.Try(
        TarStreamReader.readEntries(java.io.ByteArrayInputStream(badBytes), budget, () => ())(
          (_, _) => ()
        )
      )
      assert(badErr.isFailure)

    test(
      "archive directory extraction rejects members targeting reserved .binstaller-* metadata paths"
    ):
      val tempRoot       = tempDirectory("archive-reserved-metadata")
      val dirRootArchive = ResolvedArchive(
        ArchiveSpec(
          ArchiveType.Zip,
          ArchiveExtract(Vector.empty, Vector(ExtractMapping(".", ".")))
        ),
        Vector.empty,
        Vector(ResolvedExtractMapping(".", "."))
      )
      val tarRootArchive = dirRootArchive.copy(
        original = dirRootArchive.original.copy(archiveType = ArchiveType.TarGz)
      )

      // Direct ArchiveCopyPlan.build rejects explicit reserved metadata targets.
      val explicitMetaArchive = ResolvedArchive(
        ArchiveSpec(
          ArchiveType.Zip,
          ArchiveExtract(
            Vector(ExtractMapping("a.txt", InstalledMetadata.versionFileName)),
            Vector.empty
          )
        ),
        Vector(ResolvedExtractMapping("a.txt", InstalledMetadata.versionFileName)),
        Vector.empty
      )
      assert(
        ArchiveCopyPlan.build(explicitMetaArchive, tempRoot.resolve("stage-explicit"))
          .left.exists(_.contains("reserved binstaller metadata"))
      )

      for evilMember <- Vector(
          InstalledMetadata.versionFileName,
          InstalledMetadata.checksumFileName,
          s"${InstalledMetadata.versionFileName}/payload"
        )
      do
        val zipArtifact = tempRoot.resolve(s"evil-${evilMember.replace('/', '_')}.zip")
        Files.write(zipArtifact, zipArchive(Vector("bin/alpha" -> "ok", evilMember -> "spoofed")))
        val zipStage =
          Files.createDirectories(tempRoot.resolve(s"zip-${evilMember.replace('/', '_')}"))
        val zipRes = ArchiveExtractor.extractFile(dirRootArchive, zipArtifact, zipStage)
        assert(zipRes.left.exists(_.contains("reserved binstaller metadata")))

        val tarArtifact = tempRoot.resolve(s"evil-${evilMember.replace('/', '_')}.tar.gz")
        Files.write(tarArtifact, tarGzArchive(Vector("bin/alpha" -> "ok", evilMember -> "spoofed")))
        val tarStage =
          Files.createDirectories(tempRoot.resolve(s"tar-${evilMember.replace('/', '_')}"))
        val tarRes = ArchiveExtractor.extractFile(tarRootArchive, tarArtifact, tarStage)
        assert(tarRes.left.exists(_.contains("reserved binstaller metadata")))

      // Defense-in-depth: NioInstalledMetadataStore.writeToStagingDir rejects pre-existing file/dir.
      val preFileStage = Files.createDirectories(tempRoot.resolve("pre-file-stage"))
      Files.writeString(preFileStage.resolve(InstalledMetadata.versionFileName), "planted")
      assert(
        NioInstalledMetadataStore
          .writeToStagingDir(
            preFileStage,
            "1.0.0",
            Sha256Digest.trusted("a" * 64),
            Sha256Digest.trusted("b" * 64)
          )
          .left.exists(_.contains("pre-existing"))
      )
      val preDirStage = Files.createDirectories(tempRoot.resolve("pre-dir-stage"))
      Files.createDirectories(preDirStage.resolve(InstalledMetadata.checksumFileName))
      assert(
        NioInstalledMetadataStore
          .writeToStagingDir(
            preDirStage,
            "1.0.0",
            Sha256Digest.trusted("a" * 64),
            Sha256Digest.trusted("b" * 64)
          )
          .left.exists(_.contains("pre-existing"))
      )

    test(
      "regular-file archive entries named '.' or './' are rejected while directory '.' succeeds"
    ):
      val tempRoot = tempDirectory("archive-dot-file")
      val toDist   = ResolvedArchive(
        ArchiveSpec(
          ArchiveType.Zip,
          ArchiveExtract(Vector.empty, Vector(ExtractMapping(".", "dist")))
        ),
        Vector.empty,
        Vector(ResolvedExtractMapping(".", "dist"))
      )
      val toRoot = toDist.copy(
        original = toDist.original.copy(extract =
          ArchiveExtract(Vector.empty, Vector(ExtractMapping(".", ".")))
        ),
        directories = Vector(ResolvedExtractMapping(".", "."))
      )

      // ZipEntry(".") has isDirectory == false (a regular file named "."), whereas ZipEntry("./")
      // ends with '/' and is treated as a directory entry by Java's ZipInputStream.
      val zipDotFile = tempRoot.resolve("dot.zip")
      Files.write(zipDotFile, zipArchive(Vector("." -> "evil-file")))
      assert(
        ArchiveExtractor
          .extractFile(
            toDist,
            zipDotFile,
            Files.createDirectories(tempRoot.resolve("z-dist-dot"))
          )
          .left.exists(_.contains("must not name root directory"))
      )
      assert(
        ArchiveExtractor
          .extractFile(
            toRoot,
            zipDotFile,
            Files.createDirectories(tempRoot.resolve("z-root-dot"))
          )
          .left.exists(_.contains("must not name root directory"))
      )

      // In tar, regular-file entries (typeflag '0') named "." or "./" are both rejected.
      for rawName <- Vector(".", "./") do
        val tarFile = tempRoot.resolve(s"dot-${rawName.length}.tar.gz")
        Files.write(tarFile, tarGzArchive(Vector(rawName -> "evil-file")))
        val tarToDist =
          toDist.copy(original = toDist.original.copy(archiveType = ArchiveType.TarGz))
        val tarToRoot =
          toRoot.copy(original = toRoot.original.copy(archiveType = ArchiveType.TarGz))
        assert(
          ArchiveExtractor
            .extractFile(
              tarToDist,
              tarFile,
              Files.createDirectories(tempRoot.resolve(s"t-dist-${rawName.length}"))
            )
            .left.exists(_.contains("must not name root directory"))
        )
        assert(
          ArchiveExtractor
            .extractFile(
              tarToRoot,
              tarFile,
              Files.createDirectories(tempRoot.resolve(s"t-root-${rawName.length}"))
            )
            .left.exists(_.contains("must not name root directory"))
        )

      // Directory entry "./" followed by a regular file continues to succeed.
      val validZip = tempRoot.resolve("valid-dot-dir.zip")
      val baos     = java.io.ByteArrayOutputStream()
      scala.util.Using.resource(java.util.zip.ZipOutputStream(baos)): zos =>
        zos.putNextEntry(java.util.zip.ZipEntry("./"))
        zos.closeEntry()
        zos.putNextEntry(java.util.zip.ZipEntry("./bin/alpha"))
        zos.write("ok".getBytes(StandardCharsets.UTF_8))
        zos.closeEntry()
      Files.write(validZip, baos.toByteArray)
      val validStage = Files.createDirectories(tempRoot.resolve("valid-stage"))
      assert(ArchiveExtractor.extractFile(toDist, validZip, validStage).isRight)
      assert(Files.readString(validStage.resolve("dist/bin/alpha")) == "ok")

    test(
      "archive extraction responds promptly to thread interruption and leaves no staging residue"
    ):
      val tempRoot   = tempDirectory("archive-interrupt-cleanup")
      val installDir = tempRoot.resolve("apps/alpha")
      val artifact   = tempRoot.resolve("alpha.zip")
      Files.write(artifact, zipArchive(Vector("pkg/bin/alpha" -> "payload")))
      val archive = ResolvedArchive(
        ArchiveSpec(
          ArchiveType.Zip,
          ArchiveExtract(Vector(ExtractMapping("pkg/bin/alpha", "bin/alpha")), Vector.empty)
        ),
        Vector(ResolvedExtractMapping("pkg/bin/alpha", "bin/alpha")),
        Vector.empty
      )
      assertInterruptedOnWorker():
        val _ =
          InstallFileSystem.nio.stageArchiveFromFile(installDir, Vector.empty, archive, artifact)
      assert(!hasStagedInstall(tempRoot.resolve("apps"), "alpha"))

    test("TarStreamReader rejects corrupt tar octal size headers with domain diagnostic"):
      def tarWithRawSize(sizeField: String): Array[Byte] =
        val header    = Array.ofDim[Byte](512)
        val nameBytes = "bin/alpha".getBytes(StandardCharsets.US_ASCII)
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length)
        val sizeBytes = sizeField.getBytes(StandardCharsets.US_ASCII)
        System.arraycopy(sizeBytes, 0, header, 124, math.min(sizeBytes.length, 12))
        header(156) = '0'.toByte
        header ++ Array.ofDim[Byte](1024)

      val budget = ExtractedByteBudget(ArchiveExtractionLimits(1024L, 4096L, 64, 10_000L))
      for badSize <- Vector(
          "00000000008\u0000",
          "+0000000010\u0000",
          "\t0000000010\u0000",
          "001 002\u0000",
          "0000000000a\u0000"
        )
      do
        val failure = scala.util.Try(
          TarStreamReader.readEntries(
            java.io.ByteArrayInputStream(tarWithRawSize(badSize)),
            budget,
            () => ()
          )((_, _) => ())
        ).failed.getOrElse(abort(s"expected failure for corrupt tar size '$badSize'"))
        assert(failure.isInstanceOf[IllegalArgumentException])
        assert(!failure.isInstanceOf[NumberFormatException])
        assert(failure.getMessage.contains("invalid tar entry size"))

      // Valid octal headers with leading/trailing spaces or all-spaces/all-NUL parse cleanly.
      for (goodSize, expected) <- Vector(
          "            "                                                             -> 0L,
          "\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000" -> 0L,
          "  0000000 \u0000"                                                         -> 0L
        )
      do
        val seen = scala.collection.mutable.ArrayBuffer.empty[Long]
        TarStreamReader.readEntries(
          java.io.ByteArrayInputStream(tarWithRawSize(goodSize)),
          budget,
          () => ()
        )((entry, _) => { val _ = seen += entry.size })
        assert(seen.toVector == Vector(expected))

    test("TarStreamReader rejects negative and 64-bit overflowing base-256 sizes"):
      val negativeCases: Vector[(String, Array[Byte])] = Vector(
        "all-ones (-1)"         -> Array.fill[Byte](12)(0xff.toByte),
        "minimal sign bit 0x40" -> (Array(0xc0.toByte) ++ Array.fill[Byte](11)(0.toByte))
      )
      negativeCases.foreach: (label, sizeBytes) =>
        expectTarReadFailure(
          tarWithBase256Size(sizeBytes),
          "tar entry declares a negative size",
          s"negative base-256 $label"
        )

      val overflowCases: Vector[(String, Array[Byte])] = Vector(
        "2^63 (Long.MaxValue + 1)" ->
          Array[Byte](0x80.toByte, 0, 0, 0, 0x80.toByte, 0, 0, 0, 0, 0, 0, 0),
        "2^64" ->
          Array[Byte](0x80.toByte, 0, 0, 0x01.toByte, 0, 0, 0, 0, 0, 0, 0, 0),
        "non-zero high marker byte" ->
          Array[Byte](0x81.toByte, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
      )
      overflowCases.foreach: (label, sizeBytes) =>
        expectTarReadFailure(
          tarWithBase256Size(sizeBytes),
          "tar entry size exceeds supported range",
          s"overflow base-256 $label"
        )

      // Long.MaxValue decodes without base-256 overflow and is instead rejected by the byte budget.
      val maxLongSize = Array[Byte](
        0x80.toByte,
        0,
        0,
        0,
        0x7f.toByte,
        0xff.toByte,
        0xff.toByte,
        0xff.toByte,
        0xff.toByte,
        0xff.toByte,
        0xff.toByte,
        0xff.toByte
      )
      expectTarReadFailure(
        tarWithBase256Size(maxLongSize),
        "inflated byte limit",
        "base-256 Long.MaxValue budget bound"
      )

    test(
      "TarStreamReader and ArchiveExtractor reject unsupported special tar entry types (char, block, FIFO)"
    ):
      val tempRoot = tempDirectory("core-tar-special-types")
      val archive  = archiveTool(
        tempRoot.resolve("install"),
        ArchiveType.TarGz,
        files = Vector("pkg/special" -> "bin/alpha")
      ).download.archive.get

      Vector(('3', "char-device"), ('4', "block-device"), ('6', "fifo")).foreach:
        (typeFlag, label) =>
          val rawTar = tarHeader("pkg/special", 0L, typeFlag) ++ Array.ofDim[Byte](1024)
          expectTarReadFailure(
            rawTar,
            s"unsupported tar entry type '$typeFlag': pkg/special",
            s"in-memory $label"
          )

          val artifact = tempRoot.resolve(s"$label.tar.gz")
          Files.write(artifact, tarGzArchiveWithEntryTypes(Vector(("pkg/special", "", typeFlag))))
          val stage  = Files.createDirectory(tempRoot.resolve(s"stage-$label"))
          val result = ArchiveExtractor.extractFile(archive, artifact, stage)
          assert(
            result.left.exists(_.contains(s"unsupported tar entry type '$typeFlag': pkg/special"))
          )
          assert(!Files.exists(stage.resolve("bin/alpha")))

    test(
      "TarStreamReader rejects negative, non-numeric, and overflowing PAX size and record-length fields"
    ):
      val paxSizeCases: Vector[(String, String, String)] = Vector(
        ("negative", "-1", "tar entry declares a negative size"),
        ("non-numeric", "not-a-number", "malformed tar extended header record"),
        ("empty", "", "malformed tar extended header record"),
        ("64-bit overflow", "9223372036854775808", "malformed tar extended header record"),
        ("huge overflow", "99999999999999999999999999", "malformed tar extended header record")
      )
      paxSizeCases.foreach: (label, sizeValue, expectedFragment) =>
        expectTarReadFailure(
          tarWithRawPaxPayload(paxRecord("size", sizeValue)),
          expectedFragment,
          s"PAX size $label"
        )

      val paxLengthCases: Vector[(String, String)] = Vector(
        "negative length"       -> "-5 path=a\n",
        "non-numeric length"    -> "abc path=a\n",
        "empty length prefix"   -> " path=a\n",
        "32-bit int overflow"   -> "2147483648 path=a\n",
        "massive length prefix" -> "99999999999999999999 path=a\n",
        "length too short"      -> "2 a=b\n",
        "missing newline"       -> "12 path=a/bx",
        "missing space"         -> "12path=a\n"
      )
      paxLengthCases.foreach: (label, rawRecord) =>
        expectTarReadFailure(
          tarWithRawPaxPayload(rawRecord.getBytes(StandardCharsets.US_ASCII)),
          "malformed tar extended header record",
          s"PAX record $label"
        )

    test(
      "archive fan-out duplicate target refuses overwriting a pre-created directory in staging"
    ):
      val tempRoot     = tempDirectory("core-archive-dup-existing-dir")
      val installDir   = tempRoot.resolve("alpha")
      val existingFile = installDir.resolve("bin/alpha")
      Files.createDirectories(existingFile.getParent)
      Files.writeString(existingFile, "existing")

      // Both tar.gz and zip fan out "pkg/tool" to primary "bin/alpha" and duplicate "share/tool".
      // Pre-creating "share/tool" via createDirectories must fail cleanly instead of silently
      // deleting the empty directory via REPLACE_EXISTING.
      val archiveCases = Vector(
        (ArchiveType.TarGz, tarGzArchive(Vector("pkg/tool" -> "tool-bytes"))),
        (ArchiveType.Zip, zipArchive(Vector("pkg/tool" -> "tool-bytes")))
      )
      archiveCases.foreach: (archiveType, payload) =>
        val installer = DirectBinaryInstaller(
          FakeBinaryDownloadClient.success(payload),
          InstallFileSystem.nio
        )
        val tool = archiveTool(
          installDir,
          archiveType,
          files = Vector("pkg/tool" -> "bin/alpha"),
          directories = Vector("pkg" -> "share")
        ).copy(createDirectories = Vector("share/tool"))

        val result = installer.installTool(tool)

        assertArchiveExtractionFailed(result, "archive target path is an existing directory")
        assert(Files.readString(existingFile) == "existing")
        assert(!hasStagedInstall(tempRoot, "alpha"))

      // Direct ArchiveExtractor.extractFile preserves the pre-created empty directory on disk.
      val directStage = Files.createDirectory(tempRoot.resolve("direct-stage"))
      val preDir      = Files.createDirectories(directStage.resolve("share/tool"))
      val artifact    = tempRoot.resolve("fanout.tar.gz")
      Files.write(artifact, tarGzArchive(Vector("pkg/tool" -> "tool-bytes")))
      val archive = archiveTool(
        installDir,
        ArchiveType.TarGz,
        files = Vector("pkg/tool" -> "bin/alpha"),
        directories = Vector("pkg" -> "share")
      ).download.archive.get

      val directResult = ArchiveExtractor.extractFile(archive, artifact, directStage)

      assert(directResult.left.exists(_.contains("archive target path is an existing directory")))
      assert(Files.isDirectory(preDir, java.nio.file.LinkOption.NOFOLLOW_LINKS))

    test(
      "pre-interrupted archive extraction propagates InterruptedException across Zip, TarGz, and TarXz and cleans staging and temp artifacts"
    ):
      val tempRoot = tempDirectory("core-archive-pre-interrupt")
      val formats  = Vector(
        ("zip", ArchiveType.Zip, zipArchive(Vector("pkg/bin/alpha" -> "zip-payload"))),
        ("targz", ArchiveType.TarGz, tarGzArchive(Vector("pkg/bin/alpha" -> "targz-payload"))),
        ("tarxz", ArchiveType.TarXz, tarXzArchive(Vector("pkg/bin/alpha" -> "tarxz-payload")))
      )

      formats.foreach: (label, archiveType, payload) =>
        val artifact = tempRoot.resolve(s"alpha-$label.archive")
        val _        = Files.write(artifact, payload)
        val tool     = archiveTool(
          tempRoot.resolve(s"install-$label/alpha"),
          archiveType,
          files = Vector("pkg/bin/alpha" -> "bin/alpha")
        )
        val archive = tool.download.archive.get

        // (a) Direct ArchiveExtractor.extractFile propagates InterruptedException (not Left).
        val directStage = Files.createDirectories(tempRoot.resolve(s"direct-stage-$label"))
        assertInterruptedOnWorker():
          val unexpected = ArchiveExtractor.extractFile(archive, artifact, directStage)
          abort(s"expected InterruptedException for extractFile($label), got $unexpected")
        assert(!Files.exists(directStage.resolve("bin/alpha")))

        // (b1) InstallFileSystem.nio.stageArchiveFromFile propagates InterruptedException and
        // deletes the created .<name>.stage-* directory.
        val stageAppsDir = Files.createDirectories(tempRoot.resolve(s"stage-apps-$label"))
        val stageInstall = stageAppsDir.resolve("alpha")
        assertInterruptedOnWorker():
          val unexpected = InstallFileSystem.nio.stageArchiveFromFile(
            stageInstall,
            Vector.empty,
            archive,
            artifact
          )
          abort(s"expected InterruptedException for stageArchiveFromFile($label), got $unexpected")
        assert(!hasStagedInstall(stageAppsDir, "alpha"))
        assert(!Files.exists(stageInstall))

        // (b2) DirectBinaryInstaller.installTool propagates InterruptedException while cleaning
        // up both the .<name>.stage-* staging directory and the downloaded temp artifact.
        val toolAppsDir        = Files.createDirectories(tempRoot.resolve(s"tool-apps-$label"))
        val toolInstall        = toolAppsDir.resolve("alpha")
        val downloadedArtifact = tempRoot.resolve(s"downloaded-$label.artifact")
        val _                  = Files.write(downloadedArtifact, payload)
        val artifactDigest     = Sha256Digest.trusted(Sha256.digest(payload))
        val downloadClient     = new BinaryDownloadClient:
          def downloadArtifactWithProvenance(
              url: String,
              progressObserver: BinaryDownloadProgressObserver
          ): Either[BinaryDownloadError, BinaryDownloadArtifact] = Right(BinaryDownloadArtifact(
            downloadedArtifact,
            UrlProvenance.direct(url),
            artifactDigest,
            payload.length.toLong
          ))
        val installer   = DirectBinaryInstaller(downloadClient, InstallFileSystem.nio)
        val installSpec = archiveTool(
          toolInstall,
          archiveType,
          files = Vector("pkg/bin/alpha" -> "bin/alpha")
        )
        assert(Files.exists(downloadedArtifact))
        assertInterruptedOnWorker():
          val unexpected = installer.installTool(installSpec)
          abort(s"expected InterruptedException for installTool($label), got $unexpected")
        assert(!hasStagedInstall(toolAppsDir, "alpha"))
        assert(!Files.exists(downloadedArtifact))
        assert(!Files.exists(toolInstall))

    test(
      "ArchiveExtractor.extractFile deterministically fails when timeBudgetMillis is already expired"
    ):
      val tempRoot      = tempDirectory("core-archive-time-budget")
      val expiredLimits = ArchiveExtractionLimits(
        maxExtractedBytes = 1024L * 1024L,
        maxInflatedBytes = 1024L * 1024L,
        maxEntries = 100,
        timeBudgetMillis = -1L
      )
      val formats = Vector(
        ("zip", ArchiveType.Zip, zipArchive(Vector("pkg/bin/alpha" -> "zip-payload"))),
        ("targz", ArchiveType.TarGz, tarGzArchive(Vector("pkg/bin/alpha" -> "targz-payload"))),
        ("tarxz", ArchiveType.TarXz, tarXzArchive(Vector("pkg/bin/alpha" -> "tarxz-payload")))
      )

      formats.foreach: (label, archiveType, payload) =>
        val artifact = tempRoot.resolve(s"expired-$label.archive")
        val _        = Files.write(artifact, payload)
        val stage    = Files.createDirectories(tempRoot.resolve(s"expired-stage-$label"))
        val archive  = archiveTool(
          tempRoot.resolve(s"expired-install-$label"),
          archiveType,
          files = Vector("pkg/bin/alpha" -> "bin/alpha")
        ).download.archive.get

        val result = ArchiveExtractor.extractFile(archive, artifact, stage, expiredLimits)

        assert(result.left.exists(_.contains("archive extraction exceeded time budget")))
        assert(!Files.exists(stage.resolve("bin/alpha")))

    test(
      "ArchiveExtractor streams multi-buffer payloads and unplanned drains losslessly across Zip, TarGz, and TarXz"
    ):
      val tempRoot            = tempDirectory("core-archive-multi-buffer")
      val unplannedLength     = 70_000
      val exactBufferLength   = ArchiveExtractor.copyBufferBytes
      val multiBufferLength   = 2 * ArchiveExtractor.copyBufferBytes + 137
      val unplannedPayload    = deterministicPayload(unplannedLength, seed = 0x13579bdf)
      val exactBufferPayload  = deterministicPayload(exactBufferLength, seed = 0x2468ace0)
      val multiBufferPayload  = deterministicPayload(multiBufferLength, seed = 0x0fedcba9)
      val exactBufferExpected = exactBufferPayload.getBytes(StandardCharsets.UTF_8)
      val multiBufferExpected = multiBufferPayload.getBytes(StandardCharsets.UTF_8)

      assert(unplannedPayload.getBytes(StandardCharsets.UTF_8).length == unplannedLength)
      assert(exactBufferExpected.length == 65_536)
      assert(multiBufferExpected.length == 131_209)

      val entries = Vector(
        "pkg/unplanned.bin"    -> unplannedPayload,
        "pkg/exact-buffer.bin" -> exactBufferPayload,
        "pkg/multi-buffer.bin" -> multiBufferPayload
      )
      val formats = Vector(
        ("zip", ArchiveType.Zip, zipArchive(entries)),
        ("targz", ArchiveType.TarGz, tarGzArchive(entries)),
        ("tarxz", ArchiveType.TarXz, tarXzArchive(entries))
      )

      formats.foreach: (label, archiveType, archiveBytes) =>
        val artifact = tempRoot.resolve(s"multi-$label.archive")
        val _        = Files.write(artifact, archiveBytes)
        val stage    = Files.createDirectories(tempRoot.resolve(s"multi-stage-$label"))
        val archive  = archiveTool(
          tempRoot.resolve(s"multi-install-$label"),
          archiveType,
          files = Vector(
            "pkg/exact-buffer.bin" -> "bin/exact",
            "pkg/multi-buffer.bin" -> "bin/multi"
          ),
          executable = "bin/exact"
        ).download.archive.get

        val result = ArchiveExtractor.extractFile(archive, artifact, stage)

        assert(result == Right(()))
        assert(!Files.exists(stage.resolve("pkg/unplanned.bin")))
        assert(java.util.Arrays.equals(
          Files.readAllBytes(stage.resolve("bin/exact")),
          exactBufferExpected
        ))
        assert(java.util.Arrays.equals(
          Files.readAllBytes(stage.resolve("bin/multi")),
          multiBufferExpected
        ))

  private def deterministicPayload(size: Int, seed: Int): String =
    val chars = Array.ofDim[Char](size)
    var state = seed
    var index = 0
    while index < size do
      state = state * 1664525 + 1013904223
      chars(index) = ((state >>> 24) & 0x7f).toChar
      index += 1
    String(chars)

  private def freshTarBudget(): ExtractedByteBudget =
    ExtractedByteBudget(ArchiveExtractionLimits(1024L, 4096L, 64, 10_000L))

  private def expectTarReadFailure(
      tarBytes: Array[Byte],
      expectedFragment: String,
      label: String
  ): Unit =
    val failure = scala.util.Try(
      TarStreamReader.readEntries(
        java.io.ByteArrayInputStream(tarBytes),
        freshTarBudget(),
        () => ()
      )((_, _) => ())
    ).failed.getOrElse(abort(s"expected tar read failure for $label"))
    assert(failure.isInstanceOf[IllegalArgumentException])
    assert(!failure.isInstanceOf[NumberFormatException])
    assert(failure.getMessage.contains(expectedFragment))

  private def tarWithBase256Size(sizeBytes: Array[Byte]): Array[Byte] =
    val header = tarHeader("pkg/alpha", 0L, '0')
    System.arraycopy(sizeBytes, 0, header, 124, sizeBytes.length)
    header ++ Array.ofDim[Byte](1024)

  private def tarWithRawPaxPayload(paxPayload: Array[Byte]): Array[Byte] =
    val pad = (512 - (paxPayload.length % 512)) % 512
    tarHeader("PaxHeaders/entry", paxPayload.length.toLong, 'x') ++
      paxPayload ++
      Array.ofDim[Byte](pad) ++
      tarHeader("pkg/alpha", 0L, '0') ++
      Array.ofDim[Byte](1024)

  /**
   * Install one tar.gz whose single member is named `evilName`, asserting the extraction failure
   * message and that a pre-existing install is untouched. Mirrors the zip-slip test above across
   * the three ways a tar member name can reach the reader.
   */
  private def assertTarMembersRejected(
      archive: Vector[(String, String)] => Array[Byte],
      cases: Vector[(String, String)]
  ): Unit = cases.foreach: (evilName, fragment) =>
    val tempRoot     = tempDirectory("core-targz-slip")
    val installDir   = tempRoot.resolve("alpha")
    val existingFile = installDir.resolve("bin/alpha")
    Files.createDirectories(existingFile.getParent)
    Files.writeString(existingFile, "existing")

    val result = installArchive(installDir, archive(Vector(evilName -> "bad")))

    assertArchiveExtractionFailed(result, fragment)
    assert(Files.readString(existingFile) == "existing")

  /** A one-tool profile whose archive declares a single `files` or `directories` mapping. */
  private def archiveMappingYaml(mappingKind: String, from: String, to: String): String =
    s"""
       |apiVersion: binstaller.io/v1alpha1
       |kind: BinaryDistributionProfile
       |metadata:
       |  name: archive-mapping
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
       |          url: https://example.invalid/alpha.tar.gz
       |          filename: alpha.tar.gz
       |          archive:
       |            type: tar.gz
       |            extract:
       |              $mappingKind:
       |                - from: "$from"
       |                  to: "$to"
       |        executables:
       |          - path: bin/alpha
       |""".stripMargin
