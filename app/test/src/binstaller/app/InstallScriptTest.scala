package binstaller.app

import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import scala.util.Try

object InstallScriptTest extends TestSuite:

  private val version        = "v0.3.0"
  private val target         = "macos-arm64"
  private val archiveName    = s"binstaller-$version-$target.tar.gz"
  private val packageDirName = s"binstaller-$version-$target"
  private val createdDirs    = ConcurrentLinkedQueue[Path]()

  private def tempDirectory(prefix: String): Path =
    val dir = Files.createTempDirectory(s"binstaller-$prefix-")
    val _   = createdDirs.add(dir)
    dir

  override def utestAfterAll(): Unit =
    Iterator.continually(createdDirs.poll()).takeWhile(_ != null).foreach(deleteRecursively)

  private def deleteRecursively(path: Path): Unit =
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val visitor = new SimpleFileVisitor[Path]:
        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          val _ = Try(Files.deleteIfExists(file))
          FileVisitResult.CONTINUE

        override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
          val _ = Try(Files.deleteIfExists(file))
          FileVisitResult.CONTINUE

        override def postVisitDirectory(dir: Path, exc: java.io.IOException): FileVisitResult =
          val _ = Try(Files.deleteIfExists(dir))
          FileVisitResult.CONTINUE

      val _ = Try(Files.walkFileTree(path, visitor))

  private final case class ScriptResult(exitCode: Int, output: String)

  private def abort(message: String): Nothing = throw java.lang.AssertionError(message)

  private def installScriptPath: Path =
    val candidates = sys.props.get("binstaller.repoRoot").iterator.map(Path.of(_).toAbsolutePath) ++
      Iterator.iterate(Path.of("").toAbsolutePath)(_.getParent).takeWhile(_ != null)
    candidates
      .map(_.resolve("scripts/install.sh"))
      .find(Files.exists(_))
      .getOrElse(abort("could not locate scripts/install.sh"))

  private def sha256Hex(path: Path): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
    HexFormat.of().formatHex(digest)

  private def makeExecutable(path: Path): Unit =
    val _ = Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))

  private def findSystemTool(name: String): Option[Path] =
    val pathDirs = sys.env.getOrElse("PATH", "/usr/bin:/bin").split(java.io.File.pathSeparator)
    pathDirs.iterator
      .filter(_.nonEmpty)
      .map(dir => Path.of(dir, name))
      .find(p => Files.isRegularFile(p) && Files.isExecutable(p))

  private def prepareFakeBin(root: Path, fixturesDir: Path): Path =
    val fakeBin = Files.createDirectories(root.resolve("fake-bin"))
    val needed  =
      Vector("tar", "gzip", "mktemp", "sed", "tr", "chmod", "cp", "mv", "rm", "mkdir", "grep")
    needed.foreach: tool =>
      val targetTool = findSystemTool(tool).getOrElse(
        abort(s"required POSIX tool '$tool' not found in PATH")
      )
      val _ = Files.createSymbolicLink(fakeBin.resolve(tool), targetTool)
    findSystemTool("gunzip").foreach: tool =>
      val _ = Files.createSymbolicLink(fakeBin.resolve("gunzip"), tool)

    val hashTool = findSystemTool("sha256sum")
      .map(p => ("sha256sum", p))
      .orElse(findSystemTool("shasum").map(p => ("shasum", p)))
      .getOrElse(abort("neither sha256sum nor shasum found in PATH"))
    val _ = Files.createSymbolicLink(fakeBin.resolve(hashTool._1), hashTool._2)

    val mockUname = fakeBin.resolve("uname")
    val _         = Files.writeString(
      mockUname,
      """#!/bin/sh
        |case "$1" in
        |  -s) printf 'Darwin\n' ;;
        |  -m) printf 'arm64\n' ;;
        |  *) exit 1 ;;
        |esac
        |""".stripMargin
    )
    makeExecutable(mockUname)

    val mockCurl = fakeBin.resolve("curl")
    val _        = Files.writeString(
      mockCurl,
      s"""#!/bin/sh
         |set -eu
         |out=""
         |url=""
         |while [ "$$#" -gt 0 ]; do
         |  case "$$1" in
         |    -o) out="$$2"; shift 2 ;;
         |    --proto|--tlsv1.2|--connect-timeout|--max-time|-w) shift 2 ;;
         |    -*) shift ;;
         |    *) url="$$1"; shift ;;
         |  esac
         |done
         |file="$${url##*/}"
         |cp -- '${fixturesDir.toAbsolutePath}/'"$${file}" "$${out}"
         |""".stripMargin
    )
    makeExecutable(mockCurl)
    fakeBin

  private def createTarGz(stagingRoot: Path, entryName: String, archiveOut: Path): Unit =
    val process = ProcessBuilder(
      "tar",
      "-C",
      stagingRoot.toAbsolutePath.toString,
      "-czf",
      archiveOut.toAbsolutePath.toString,
      entryName
    ).redirectErrorStream(true).start()
    val out = String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    assert(process.waitFor(10, TimeUnit.SECONDS))
    if process.exitValue() != 0 then abort(s"tar failed (exit=${process.exitValue()}): $out")

  private def runInstallScript(
      cwd: Path,
      fakeBin: Path,
      installDir: String
  ): ScriptResult =
    val shPath = findSystemTool("sh").getOrElse(Path.of("/bin/sh"))
    val pb     = ProcessBuilder(shPath.toString, installScriptPath.toAbsolutePath.toString)
    val _      = pb.directory(cwd.toFile)
    val _      = pb.redirectErrorStream(true)
    val env    = pb.environment()
    env.clear()
    val _       = env.put("PATH", fakeBin.toAbsolutePath.toString)
    val _       = env.put("HOME", cwd.toAbsolutePath.toString)
    val _       = env.put("BINSTALLER_VERSION", version)
    val _       = env.put("BINSTALLER_INSTALL_DIR", installDir)
    val process = pb.start()
    val output  = String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    assert(process.waitFor(15, TimeUnit.SECONDS))
    ScriptResult(process.exitValue(), output)

  private def buildValidArchive(root: Path, fixtures: Path, content: String): Path =
    val staging = Files.createDirectories(root.resolve("staging"))
    val pkgDir  = Files.createDirectories(staging.resolve(packageDirName))
    val bin     = pkgDir.resolve("binstaller")
    val _       = Files.writeString(bin, content)
    makeExecutable(bin)
    val archive = fixtures.resolve(archiveName)
    createTarGz(staging, packageDirName, archive)
    archive

  val tests: Tests = Tests:
    test("install.sh installs a valid archive with text and binary uppercase SHA-256 formats"):
      Vector(
        ("text", (hex: String) => s"$hex  $archiveName\n"),
        (
          "binary-upper",
          (hex: String) => s"${hex.toUpperCase(java.util.Locale.ROOT)} *$archiveName\n"
        )
      ).foreach: (label, formatChecksum) =>
        val root       = tempDirectory(s"install-valid-$label")
        val fixtures   = Files.createDirectories(root.resolve("fixtures"))
        val installDir = root.resolve("out-bin")
        val archive    = buildValidArchive(root, fixtures, s"#!/bin/sh\necho $label\n")
        val hex        = sha256Hex(archive)
        val _ = Files.writeString(fixtures.resolve(s"$archiveName.sha256"), formatChecksum(hex))

        val fakeBin = prepareFakeBin(root, fixtures)
        val result  = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)

        if result.exitCode != 0 then
          abort(
            s"expected install.sh success for $label, got exit=${result.exitCode}: ${result.output}"
          )
        val installed = installDir.resolve("binstaller")
        assert(Files.isRegularFile(installed, LinkOption.NOFOLLOW_LINKS))
        assert(Files.isExecutable(installed))
        assert(Files.readString(installed).contains(label))

    test(
      "install.sh rejects checksum files naming a different target or containing multiple lines"
    ):
      val emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
      Vector(
        ("dev-null-redirect", s"$emptySha256  /dev/null\n", "does not match expected archive"),
        (
          "multiline",
          s"$emptySha256  $archiveName\n$emptySha256  other.tar.gz\n",
          "must contain exactly one entry"
        ),
        ("empty", "", "checksum file is empty"),
        ("wrong-digest", s"$emptySha256  $archiveName\n", "checksum verification failed")
      ).foreach: (label, badChecksum, expectedError) =>
        val root       = tempDirectory(s"install-bad-sha-$label")
        val fixtures   = Files.createDirectories(root.resolve("fixtures"))
        val installDir = root.resolve("out-bin")
        val _          = buildValidArchive(root, fixtures, "#!/bin/sh\necho ok\n")
        val _          = Files.writeString(fixtures.resolve(s"$archiveName.sha256"), badChecksum)

        val fakeBin = prepareFakeBin(root, fixtures)
        val result  = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)

        if result.exitCode == 0 then
          abort(s"expected install.sh failure for $label, got exit=0: ${result.output}")
        if !result.output.contains(expectedError) then
          abort(s"expected '$expectedError' for $label, got: ${result.output}")
        assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test("install.sh rejects archives whose binary or package directory is a symlink"):
      // 1) Symlinked binary inside package directory
      val root1       = tempDirectory("install-symlink-bin")
      val fixtures1   = Files.createDirectories(root1.resolve("fixtures"))
      val installDir1 = root1.resolve("out-bin")
      val hostSecret  = Files.writeString(root1.resolve("host-target"), "sensitive-host-file")
      val staging1    = Files.createDirectories(root1.resolve("staging"))
      val pkgDir1     = Files.createDirectories(staging1.resolve(packageDirName))
      val _ = Files.createSymbolicLink(pkgDir1.resolve("binstaller"), hostSecret.toAbsolutePath)
      val archive1 = fixtures1.resolve(archiveName)
      createTarGz(staging1, packageDirName, archive1)
      val _ = Files.writeString(
        fixtures1.resolve(s"$archiveName.sha256"),
        s"${sha256Hex(archive1)}  $archiveName\n"
      )

      val res1 = runInstallScript(
        root1,
        prepareFakeBin(root1, fixtures1),
        installDir1.toAbsolutePath.toString
      )
      if res1.exitCode == 0 then
        abort(s"expected symlinked binary to be rejected, got exit=0: ${res1.output}")
      if !res1.output.contains("missing a regular binstaller binary") then
        abort(s"expected symlinked binary error, got: ${res1.output}")
      assert(!Files.exists(installDir1.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

      // 2) Symlinked parent package directory
      val root2       = tempDirectory("install-symlink-dir")
      val fixtures2   = Files.createDirectories(root2.resolve("fixtures"))
      val installDir2 = root2.resolve("out-bin")
      val hostDir     = Files.createDirectories(root2.resolve("host-dir"))
      val _           = Files.writeString(hostDir.resolve("binstaller"), "hijacked")
      val staging2    = Files.createDirectories(root2.resolve("staging"))
      val _ = Files.createSymbolicLink(staging2.resolve(packageDirName), hostDir.toAbsolutePath)
      val archive2 = fixtures2.resolve(archiveName)
      createTarGz(staging2, packageDirName, archive2)
      val _ = Files.writeString(
        fixtures2.resolve(s"$archiveName.sha256"),
        s"${sha256Hex(archive2)}  $archiveName\n"
      )

      val res2 = runInstallScript(
        root2,
        prepareFakeBin(root2, fixtures2),
        installDir2.toAbsolutePath.toString
      )
      if res2.exitCode == 0 then
        abort(s"expected symlinked package dir to be rejected, got exit=0: ${res2.output}")
      if !res2.output.contains("invalid package directory") then
        abort(s"expected symlinked package directory error, got: ${res2.output}")
      assert(!Files.exists(installDir2.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test("install.sh rejects a relative BINSTALLER_INSTALL_DIR when cwd contains a newline"):
      val root     = tempDirectory("install-nl-cwd")
      val nlCwd    = Files.createDirectories(root.resolve("dir-with\nnewline"))
      val fixtures = Files.createDirectories(root.resolve("fixtures"))
      val fakeBin  = prepareFakeBin(root, fixtures)

      val result = runInstallScript(nlCwd, fakeBin, "relative-bin")

      if result.exitCode == 0 then
        abort(s"expected newline cwd to be rejected, got exit=0: ${result.output}")
      assert(result.output.contains("must not contain newlines"))
