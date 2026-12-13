package binstaller.app

import utest.*

import java.io.ByteArrayOutputStream
import java.io.InputStream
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
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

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

  private enum HashTool:
    case Default
    case ShasumShim(argsLog: Path)
    case NoneAvailable

  private final case class ScriptEnv(
      home: Option[String],
      installDir: Option[String],
      extra: Map[String, String] = Map.empty
  )

  private final case class FakeBinSpec(
      os: String = "Darwin",
      arch: String = "arm64",
      getconfScript: Option[String] = None,
      lddScript: Option[String] = None,
      cosignScript: Option[String] = None,
      tarScript: Option[String] = None,
      latestRedirectUrl: Option[String] = None,
      hashTool: HashTool = HashTool.Default
  )

  private def shellSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

  private def writeExecutableShim(dir: Path, name: String, script: String): Unit =
    val path = dir.resolve(name)
    val _    = Files.writeString(path, script)
    makeExecutable(path)

  private def abort(message: String): Nothing = throw java.lang.AssertionError(message)

  private def installScriptPath: Path =
    val directCandidate = sys.props
      .get("binstaller.installScript")
      .filter(_.nonEmpty)
      .iterator
      .map(Path.of(_).toAbsolutePath)
    val repoCandidates =
      (sys.props.get("binstaller.repoRoot").iterator.map(Path.of(_).toAbsolutePath) ++
        Iterator.iterate(Path.of("").toAbsolutePath)(_.getParent).takeWhile(_ != null))
        .map(_.resolve("scripts/install.sh"))
    (directCandidate ++ repoCandidates)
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

  private def findHostHashTool(): (String, Path) = findSystemTool("sha256sum")
    .map(p => ("sha256sum", p))
    .orElse(findSystemTool("shasum").map(p => ("shasum", p)))
    .getOrElse(abort("neither sha256sum nor shasum found in PATH"))

  private def installHashTool(fakeBin: Path, hashTool: HashTool): Unit = hashTool match
    case HashTool.Default =>
      val (name, path) = findHostHashTool()
      val _            = Files.createSymbolicLink(fakeBin.resolve(name), path)
    case HashTool.ShasumShim(argsLog) =>
      val delegateCmd = findHostHashTool() match
        case ("sha256sum", path) => s"exec ${shellSingleQuote(path.toString)} -- \"$$4\""
        case (_, path)           => s"exec ${shellSingleQuote(path.toString)} \"$$@\""
      writeExecutableShim(
        fakeBin,
        "shasum",
        s"""#!/bin/sh
           |set -eu
           |printf '%s\\n' "$$@" > ${shellSingleQuote(argsLog.toAbsolutePath.toString)}
           |if [ "$$#" -ne 4 ] || [ "$$1" != "-a" ] || [ "$$2" != "256" ] || [ "$$3" != "--" ]; then
           |  printf 'unexpected shasum args: %s\\n' "$$*" >&2
           |  exit 1
           |fi
           |$delegateCmd
           |""".stripMargin
      )
    case HashTool.NoneAvailable => ()

  private def prepareFakeBin(
      root: Path,
      fixturesDir: Path,
      spec: FakeBinSpec = FakeBinSpec()
  ): Path =
    val fakeBin = Files.createDirectories(root.resolve("fake-bin"))
    val needed  =
      Vector("gzip", "mktemp", "sed", "tr", "chmod", "cp", "mv", "rm", "mkdir", "grep") ++
        (if spec.tarScript.isDefined then Vector.empty else Vector("tar"))
    needed.foreach: tool =>
      val targetTool = findSystemTool(tool).getOrElse(
        abort(s"required POSIX tool '$tool' not found in PATH")
      )
      val _ = Files.createSymbolicLink(fakeBin.resolve(tool), targetTool)
    spec.tarScript.foreach(writeExecutableShim(fakeBin, "tar", _))
    findSystemTool("gunzip").foreach: tool =>
      val _ = Files.createSymbolicLink(fakeBin.resolve("gunzip"), tool)

    installHashTool(fakeBin, spec.hashTool)

    writeExecutableShim(
      fakeBin,
      "uname",
      s"""#!/bin/sh
         |case "$$1" in
         |  -s) printf '%s\\n' ${shellSingleQuote(spec.os)} ;;
         |  -m) printf '%s\\n' ${shellSingleQuote(spec.arch)} ;;
         |  *) exit 1 ;;
         |esac
         |""".stripMargin
    )

    spec.getconfScript.foreach(writeExecutableShim(fakeBin, "getconf", _))
    spec.lddScript.foreach(writeExecutableShim(fakeBin, "ldd", _))
    spec.cosignScript.foreach(writeExecutableShim(fakeBin, "cosign", _))

    val redirectAction = spec.latestRedirectUrl match
      case Some(url) => s"printf '%s' ${shellSingleQuote(url)}; exit 0"
      case None      => "printf 'unexpected curl -w request\\n' >&2; exit 1"
    val fixturesPrefix = shellSingleQuote(fixturesDir.toAbsolutePath.toString + "/")
    writeExecutableShim(
      fakeBin,
      "curl",
      s"""#!/bin/sh
         |set -eu
         |out=""
         |url=""
         |write_out=""
         |while [ "$$#" -gt 0 ]; do
         |  case "$$1" in
         |    -o) out="$$2"; shift 2 ;;
         |    -w) write_out="$$2"; shift 2 ;;
         |    --proto|--connect-timeout|--max-time) shift 2 ;;
         |    -*) shift ;;
         |    *) url="$$1"; shift ;;
         |  esac
         |done
         |if [ "$${write_out}" = "%{url_effective}" ]; then
         |  $redirectAction
         |fi
         |file="$${url##*/}"
         |cp -- $fixturesPrefix"$${file}" "$${out}"
         |""".stripMargin
    )
    fakeBin

  private val processReapMillis = 200L
  private val readerJoinMillis  = 2000L

  private def drainStream(stream: InputStream, buffer: ByteArrayOutputStream): Unit =
    val chunk = new Array[Byte](8192)
    try
      var read = stream.read(chunk)
      while read != -1 do
        buffer.write(chunk, 0, read)
        read = stream.read(chunk)
    catch
      // Stream closure on timeout or process teardown unblocks the reader cleanly.
      case _: java.io.IOException => ()

  private def terminateProcessTree(process: Process): Unit =
    val handle      = process.toHandle
    val descendants = Try:
      Using.resource(handle.descendants())(_.iterator().asScala.toVector)
    .getOrElse(Vector.empty)
    if process.isAlive || descendants.nonEmpty then
      descendants.reverseIterator.foreach: descendant =>
        val _ = Try(descendant.destroyForcibly())
      val _ = Try(handle.destroyForcibly())
      if process.isAlive then
        val wasInterrupted = Thread.interrupted()
        try
          val _ = process.waitFor(processReapMillis, TimeUnit.MILLISECONDS)
        catch case _: InterruptedException => Thread.currentThread().interrupt()
        finally if wasInterrupted then Thread.currentThread().interrupt()

  private def closeProcessStreams(process: Process): Unit =
    val _ = Try(process.getOutputStream.close())
    val _ = Try(process.getInputStream.close())
    val _ = Try(process.getErrorStream.close())

  private def joinReader(reader: Thread): Unit = if reader.isAlive then
    val wasInterrupted = Thread.interrupted()
    try reader.join(readerJoinMillis)
    catch case _: InterruptedException => Thread.currentThread().interrupt()
    finally if wasInterrupted then Thread.currentThread().interrupt()

  private def runBoundedProcess(
      pb: ProcessBuilder,
      timeoutSeconds: Long,
      label: String
  ): ScriptResult =
    val _            = pb.redirectErrorStream(true)
    val process      = pb.start()
    val outputBuffer = ByteArrayOutputStream()
    val reader       = Thread
      .ofVirtual()
      .name(s"install-script-reader-$label")
      .start(() => drainStream(process.getInputStream, outputBuffer))
    try
      val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
      if !finished then
        terminateProcessTree(process)
        closeProcessStreams(process)
        joinReader(reader)
        val partialOutput = outputBuffer.toString(StandardCharsets.UTF_8)
        abort(s"$label timed out after ${timeoutSeconds}s; partial output:\n$partialOutput")
      joinReader(reader)
      ScriptResult(process.exitValue(), outputBuffer.toString(StandardCharsets.UTF_8))
    finally
      terminateProcessTree(process)
      closeProcessStreams(process)
      joinReader(reader)

  private def createTarGz(stagingRoot: Path, entryName: String, archiveOut: Path): Unit =
    val pb = ProcessBuilder(
      "tar",
      "-C",
      stagingRoot.toAbsolutePath.toString,
      "-czf",
      archiveOut.toAbsolutePath.toString,
      entryName
    )
    val result = runBoundedProcess(pb, timeoutSeconds = 10L, label = "tar")
    if result.exitCode != 0 then abort(s"tar failed (exit=${result.exitCode}): ${result.output}")

  private def runInstallScriptWith(
      cwd: Path,
      fakeBin: Path,
      scriptEnv: ScriptEnv
  ): ScriptResult =
    val shPath = findSystemTool("sh").getOrElse(Path.of("/bin/sh"))
    val pb     = ProcessBuilder(shPath.toString, installScriptPath.toAbsolutePath.toString)
    val _      = pb.directory(cwd.toFile)
    val env    = pb.environment()
    env.clear()
    val _ = env.put("PATH", fakeBin.toAbsolutePath.toString)
    scriptEnv.home.foreach: home =>
      val _ = env.put("HOME", home)
    val _ = env.put("BINSTALLER_VERSION", version)
    scriptEnv.installDir.foreach: dir =>
      val _ = env.put("BINSTALLER_INSTALL_DIR", dir)
    scriptEnv.extra.foreach: (key, value) =>
      val _ = env.put(key, value)
    runBoundedProcess(pb, timeoutSeconds = 15L, label = "install.sh")

  private def runInstallScript(
      cwd: Path,
      fakeBin: Path,
      installDir: String,
      extraEnv: Map[String, String] = Map.empty
  ): ScriptResult = runInstallScriptWith(
    cwd,
    fakeBin,
    ScriptEnv(
      home = Some(cwd.toAbsolutePath.toString),
      installDir = Some(installDir),
      extra = extraEnv
    )
  )

  private def assertScriptSucceeded(label: String, result: ScriptResult): Unit =
    if result.exitCode != 0 then
      abort(
        s"expected install.sh success for $label, got exit=${result.exitCode}: ${result.output}"
      )

  private def assertScriptFailed(
      label: String,
      result: ScriptResult,
      expectedFragment: String
  ): Unit =
    if result.exitCode == 0 then
      abort(s"expected install.sh failure for $label, got exit=0: ${result.output}")
    if !result.output.contains(expectedFragment) then
      abort(s"expected '$expectedFragment' for $label, got: ${result.output}")

  private def buildValidArchive(
      root: Path,
      fixtures: Path,
      content: String,
      targetPlatform: String = target
  ): Path =
    val dirName = s"binstaller-$version-$targetPlatform"
    val arcName = s"$dirName.tar.gz"
    val staging = Files.createDirectories(root.resolve("staging"))
    val pkgDir  = Files.createDirectories(staging.resolve(dirName))
    val bin     = pkgDir.resolve("binstaller")
    val _       = Files.writeString(bin, content)
    makeExecutable(bin)
    val archive = fixtures.resolve(arcName)
    createTarGz(staging, dirName, archive)
    archive

  private def buildValidRelease(
      root: Path,
      fixtures: Path,
      content: String,
      targetPlatform: String = target
  ): Path =
    val archive = buildValidArchive(root, fixtures, content, targetPlatform)
    val arcName = archive.getFileName.toString
    val _       = Files.writeString(
      fixtures.resolve(s"$arcName.sha256"),
      s"${sha256Hex(archive)}  $arcName\n"
    )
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

    test("install.sh gates Linux installs on glibc >= 2.39 via getconf and ldd fallback"):
      val linuxTarget = "linux-amd64"
      Vector(
        (
          "getconf-2.38-rejected",
          FakeBinSpec(
            os = "Linux",
            arch = "x86_64",
            getconfScript = Some("#!/bin/sh\nprintf 'glibc 2.38\\n'\n")
          ),
          Some("glibc 2.38 is too old; binstaller requires glibc 2.39 or newer")
        ),
        (
          "getconf-2.39-accepted",
          FakeBinSpec(
            os = "Linux",
            arch = "x86_64",
            getconfScript = Some("#!/bin/sh\nprintf 'glibc 2.39\\n'\n")
          ),
          None
        ),
        (
          "getconf-2.40-accepted",
          FakeBinSpec(
            os = "Linux",
            arch = "x86_64",
            getconfScript = Some("#!/bin/sh\nprintf 'glibc 2.40\\n'\n")
          ),
          None
        ),
        (
          "ldd-fallback-2.39-accepted",
          FakeBinSpec(
            os = "Linux",
            arch = "x86_64",
            lddScript = Some("#!/bin/sh\nprintf 'ldd (Ubuntu GLIBC 2.39-0ubuntu8) 2.39\\n'\n")
          ),
          None
        ),
        (
          "ldd-fallback-2.38-rejected",
          FakeBinSpec(
            os = "Linux",
            arch = "x86_64",
            lddScript = Some("#!/bin/sh\nprintf 'ldd (Debian GLIBC 2.38-1) 2.38\\n'\n")
          ),
          Some("glibc 2.38 is too old; binstaller requires glibc 2.39 or newer")
        ),
        (
          "ldd-fallback-musl-rejected",
          FakeBinSpec(
            os = "Linux",
            arch = "x86_64",
            lddScript =
              Some("#!/bin/sh\nprintf 'musl libc (x86_64)\\nVersion 1.2.5\\n' >&2\nexit 1\n")
          ),
          Some("unsupported C library: musl libc (x86_64)")
        )
      ).foreach: (label, spec, expectedError) =>
        val root       = tempDirectory(s"install-glibc-$label")
        val fixtures   = Files.createDirectories(root.resolve("fixtures"))
        val installDir = root.resolve("out-bin")
        val _          = buildValidRelease(root, fixtures, s"#!/bin/sh\necho $label\n", linuxTarget)
        val fakeBin    = prepareFakeBin(root, fixtures, spec)
        val result     = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)

        expectedError match
          case Some(fragment) =>
            if result.exitCode == 0 then
              abort(s"expected failure for $label, got exit=0: ${result.output}")
            if !result.output.contains(fragment) then
              abort(s"expected '$fragment' for $label, got: ${result.output}")
            assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))
          case None =>
            if result.exitCode != 0 then
              abort(s"expected success for $label, got exit=${result.exitCode}: ${result.output}")
            val installed = installDir.resolve("binstaller")
            assert(Files.isRegularFile(installed, LinkOption.NOFOLLOW_LINKS))
            assert(Files.readString(installed).contains(label))

    test("install.sh validates release versions and VERSION=latest redirect targets"):
      val root     = tempDirectory("install-version-validation")
      val fixtures = Files.createDirectories(root.resolve("fixtures"))
      val fakeBin  = prepareFakeBin(root, fixtures)

      Vector(
        ("dotdot", "v1..0", "invalid release version: v1..0"),
        ("missing-v", "0.3.0", "expected a tag starting with v"),
        ("bare-v", "v", "invalid release version: v"),
        ("slash", "v0.3.0/evil", "invalid release version: v0.3.0/evil")
      ).foreach: (label, badVersion, expectedError) =>
        val installDir = root.resolve(s"out-bad-$label")
        val result     = runInstallScript(
          root,
          fakeBin,
          installDir.toAbsolutePath.toString,
          extraEnv = Map("BINSTALLER_VERSION" -> badVersion)
        )
        if result.exitCode == 0 then
          abort(s"expected version '$badVersion' ($label) to fail, got exit=0: ${result.output}")
        if !result.output.contains(expectedError) then
          abort(s"expected '$expectedError' for $label, got: ${result.output}")
        assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

      // Valid VERSION=latest resolution (both empty default and explicit 'latest').
      Vector("default-empty" -> "", "explicit-latest" -> "latest").foreach: (label, envVer) =>
        val caseRoot   = tempDirectory(s"install-latest-ok-$label")
        val caseFix    = Files.createDirectories(caseRoot.resolve("fixtures"))
        val installDir = caseRoot.resolve("out-bin")
        val _          = buildValidRelease(caseRoot, caseFix, s"#!/bin/sh\necho $label\n")
        val latestBin  = prepareFakeBin(
          caseRoot,
          caseFix,
          FakeBinSpec(latestRedirectUrl =
            Some(s"https://github.com/worxbend/binstaller/releases/tag/$version")
          )
        )
        val result = runInstallScript(
          caseRoot,
          latestBin,
          installDir.toAbsolutePath.toString,
          extraEnv = Map("BINSTALLER_VERSION" -> envVer)
        )
        if result.exitCode != 0 then
          abort(
            s"expected latest install to succeed for $label, got exit=${result.exitCode}: ${result.output}"
          )
        assert(Files.isRegularFile(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

      // Invalid redirect targets and redirected invalid tags must be rejected.
      Vector(
        (
          "unexpected-host",
          "https://evil.example/worxbend/binstaller/releases/tag/v0.3.0",
          "unexpected redirect:"
        ),
        (
          "unexpected-path",
          "https://github.com/worxbend/binstaller/releases",
          "unexpected redirect:"
        ),
        (
          "redirect-dotdot-tag",
          "https://github.com/worxbend/binstaller/releases/tag/v1..0",
          "invalid release version: v1..0"
        ),
        (
          "redirect-missing-v",
          "https://github.com/worxbend/binstaller/releases/tag/0.3.0",
          "expected a tag starting with v"
        )
      ).foreach: (label, redirectUrl, expectedError) =>
        val caseRoot   = tempDirectory(s"install-latest-bad-$label")
        val caseFix    = Files.createDirectories(caseRoot.resolve("fixtures"))
        val installDir = caseRoot.resolve("out-bin")
        val latestBin  = prepareFakeBin(
          caseRoot,
          caseFix,
          FakeBinSpec(latestRedirectUrl = Some(redirectUrl))
        )
        val result = runInstallScript(
          caseRoot,
          latestBin,
          installDir.toAbsolutePath.toString,
          extraEnv = Map("BINSTALLER_VERSION" -> "latest")
        )
        if result.exitCode == 0 then
          abort(s"expected latest redirect '$label' to fail, got exit=0: ${result.output}")
        if !result.output.contains(expectedError) then
          abort(s"expected '$expectedError' for $label, got: ${result.output}")
        assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test(
      "install.sh quotes spaces/apostrophes and updates existing rc files idempotently when BINSTALLER_UPDATE_PATH=1"
    ):
      val root       = tempDirectory("install-rc-update")
      val fixtures   = Files.createDirectories(root.resolve("fixtures"))
      val homeDir    = Files.createDirectories(root.resolve("home"))
      val installDir = root.resolve("my 'quoted' dir/bin")
      val _          = buildValidRelease(root, fixtures, "#!/bin/sh\necho rc\n")
      val fakeBin    = prepareFakeBin(root, fixtures)

      val bashrc = homeDir.resolve(".bashrc")
      val zshrc  = homeDir.resolve(".zshrc")
      val _      = Files.writeString(bashrc, "# existing bashrc\n")

      val expectedLine =
        s"""export PATH=${shellSingleQuote(installDir.toAbsolutePath.toString)}:"$$PATH""""

      // Default (BINSTALLER_UPDATE_PATH unset) leaves existing rc files untouched.
      val noUpdate = runInstallScript(
        root,
        fakeBin,
        installDir.toAbsolutePath.toString,
        extraEnv = Map("HOME" -> homeDir.toAbsolutePath.toString)
      )
      assert(noUpdate.exitCode == 0)
      assert(Files.readString(bashrc) == "# existing bashrc\n")
      assert(!Files.exists(zshrc, LinkOption.NOFOLLOW_LINKS))

      // First run with BINSTALLER_UPDATE_PATH=1 updates existing .bashrc and does not create .zshrc.
      val firstUpdate = runInstallScript(
        root,
        fakeBin,
        installDir.toAbsolutePath.toString,
        extraEnv = Map("HOME" -> homeDir.toAbsolutePath.toString, "BINSTALLER_UPDATE_PATH" -> "1")
      )
      assert(firstUpdate.exitCode == 0)
      val bashrcAfterFirst = Files.readString(bashrc)
      assert(bashrcAfterFirst.linesIterator.count(_ == expectedLine) == 1)
      assert(!Files.exists(zshrc, LinkOption.NOFOLLOW_LINKS))

      // Evaluating the written export line in POSIX sh recovers the exact installDir path.
      val shPath  = findSystemTool("sh").getOrElse(Path.of("/bin/sh"))
      val evalPb  = ProcessBuilder(shPath.toString, "-c", s"$expectedLine; printf '%s' \"$$PATH\"")
      val evalEnv = evalPb.environment()
      evalEnv.clear()
      val _       = evalEnv.put("PATH", "/usr/bin")
      val evalRes = runBoundedProcess(evalPb, timeoutSeconds = 10L, label = "posix-eval")
      assert(evalRes.exitCode == 0)
      assert(evalRes.output == s"${installDir.toAbsolutePath}:/usr/bin")

      // Second run is idempotent on .bashrc and still does not create .zshrc.
      val secondUpdate = runInstallScript(
        root,
        fakeBin,
        installDir.toAbsolutePath.toString,
        extraEnv = Map("HOME" -> homeDir.toAbsolutePath.toString, "BINSTALLER_UPDATE_PATH" -> "1")
      )
      assert(secondUpdate.exitCode == 0)
      assert(Files.readString(bashrc) == bashrcAfterFirst)
      assert(!Files.exists(zshrc, LinkOption.NOFOLLOW_LINKS))

      // Once .zshrc exists, running again updates .zshrc idempotently without duplicating .bashrc.
      val _          = Files.writeString(zshrc, "# existing zshrc\n")
      val bothUpdate = runInstallScript(
        root,
        fakeBin,
        installDir.toAbsolutePath.toString,
        extraEnv = Map("HOME" -> homeDir.toAbsolutePath.toString, "BINSTALLER_UPDATE_PATH" -> "1")
      )
      assert(bothUpdate.exitCode == 0)
      val zshrcAfterFirst = Files.readString(zshrc)
      assert(Files.readString(bashrc) == bashrcAfterFirst)
      assert(zshrcAfterFirst.linesIterator.count(_ == expectedLine) == 1)

      val bothIdempotent = runInstallScript(
        root,
        fakeBin,
        installDir.toAbsolutePath.toString,
        extraEnv = Map("HOME" -> homeDir.toAbsolutePath.toString, "BINSTALLER_UPDATE_PATH" -> "1")
      )
      assert(bothIdempotent.exitCode == 0)
      assert(Files.readString(bashrc) == bashrcAfterFirst)
      assert(Files.readString(zshrc) == zshrcAfterFirst)

    test("install.sh aborts before extraction when cosign verify-blob fails"):
      val root       = tempDirectory("install-cosign-fail")
      val fixtures   = Files.createDirectories(root.resolve("fixtures"))
      val installDir = root.resolve("out-bin")
      val _          = buildValidRelease(root, fixtures, "#!/bin/sh\necho cosign\n")
      val _          = Files.writeString(fixtures.resolve(s"$archiveName.sigstore.json"), "{}\n")

      val cosignLog  = root.resolve("cosign-args.txt")
      val tarMarker  = root.resolve("tar-invoked.txt")
      val failingBin = prepareFakeBin(
        root,
        fixtures,
        FakeBinSpec(
          cosignScript = Some(
            s"""#!/bin/sh
               |printf '%s\\n' "$$@" > ${shellSingleQuote(cosignLog.toAbsolutePath.toString)}
               |exit 1
               |""".stripMargin
          ),
          tarScript = Some(
            s"""#!/bin/sh
               |printf 'tar-ran\\n' > ${shellSingleQuote(tarMarker.toAbsolutePath.toString)}
               |exit 0
               |""".stripMargin
          )
        )
      )

      val failed = runInstallScript(root, failingBin, installDir.toAbsolutePath.toString)
      if failed.exitCode == 0 then
        abort(s"expected cosign failure to abort install, got exit=0: ${failed.output}")
      assert(failed.output.contains("Sigstore verification failed"))
      assert(!Files.exists(tarMarker, LinkOption.NOFOLLOW_LINKS))
      assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

      val recordedArgs = Files.readString(cosignLog)
      assert(recordedArgs.contains("verify-blob"))
      assert(recordedArgs.contains("--bundle"))
      assert(recordedArgs.contains(s"$archiveName.sigstore.json"))
      assert(recordedArgs.contains("--certificate-oidc-issuer"))
      assert(recordedArgs.contains("https://token.actions.githubusercontent.com"))

      // Positive control: once cosign succeeds, extraction and install complete normally.
      val okRoot       = tempDirectory("install-cosign-ok")
      val okFixtures   = Files.createDirectories(okRoot.resolve("fixtures"))
      val okInstallDir = okRoot.resolve("out-bin")
      val _            = buildValidRelease(okRoot, okFixtures, "#!/bin/sh\necho cosign-ok\n")
      val _     = Files.writeString(okFixtures.resolve(s"$archiveName.sigstore.json"), "{}\n")
      val okBin = prepareFakeBin(
        okRoot,
        okFixtures,
        FakeBinSpec(cosignScript = Some("#!/bin/sh\nexit 0\n"))
      )
      val succeeded = runInstallScript(okRoot, okBin, okInstallDir.toAbsolutePath.toString)
      if succeeded.exitCode != 0 then
        abort(
          s"expected cosign-verified install to succeed, got exit=${succeeded.exitCode}: ${succeeded.output}"
        )
      assert(Files.isRegularFile(okInstallDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test("runBoundedProcess enforces timeout, captures partial output, and kills descendants"):
      val shPath    = findSystemTool("sh").getOrElse(Path.of("/bin/sh"))
      val sleepPath = findSystemTool("sleep").getOrElse(abort("sleep not found in PATH"))
      val pb        = ProcessBuilder(
        shPath.toString,
        "-c",
        s"${shellSingleQuote(sleepPath.toString)} 30 & pid=$$!; printf 'partial-pid=%s\\n' \"$$pid\"; wait"
      )
      val error = assertThrows[java.lang.AssertionError]:
        val _ = runBoundedProcess(pb, timeoutSeconds = 1L, label = "timeout-probe")
      val message = Option(error.getMessage).getOrElse("")
      assert(message.contains("timeout-probe timed out after 1s"))
      val descendantPid = """partial-pid=(\d+)""".r.findFirstMatchIn(message) match
        case Some(matched) => matched.group(1).toLong
        case None          => abort(s"expected partial output with descendant pid, got: $message")
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      while
        ProcessHandle.of(descendantPid).map(_.isAlive).orElse(false) &&
        System.nanoTime() < deadline
      do Thread.sleep(20L)
      assert(!ProcessHandle.of(descendantPid).map(_.isAlive).orElse(false))

    test(
      "install.sh falls back to shasum -a 256 when sha256sum is absent and fails when neither exists"
    ):
      val root       = tempDirectory("install-shasum-fallback")
      val fixtures   = Files.createDirectories(root.resolve("fixtures"))
      val installDir = root.resolve("out-bin")
      val argsLog    = root.resolve("shasum-args.txt")
      val _          = buildValidRelease(root, fixtures, "#!/bin/sh\necho shasum-fallback\n")
      val fakeBin    = prepareFakeBin(
        root,
        fixtures,
        FakeBinSpec(hashTool = HashTool.ShasumShim(argsLog))
      )

      val result = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)
      assertScriptSucceeded("shasum-fallback", result)
      val installed = installDir.resolve("binstaller")
      assert(Files.isRegularFile(installed, LinkOption.NOFOLLOW_LINKS))
      assert(Files.isExecutable(installed))
      assert(Files.readString(installed).contains("shasum-fallback"))
      assert(Files.readString(argsLog).linesIterator.toVector ==
        Vector("-a", "256", "--", archiveName))

      val missingRoot       = tempDirectory("install-no-hash-tool")
      val missingFixtures   = Files.createDirectories(missingRoot.resolve("fixtures"))
      val missingInstallDir = missingRoot.resolve("out-bin")
      val _          = buildValidRelease(missingRoot, missingFixtures, "#!/bin/sh\necho no-hash\n")
      val missingBin = prepareFakeBin(
        missingRoot,
        missingFixtures,
        FakeBinSpec(hashTool = HashTool.NoneAvailable)
      )

      val missingResult = runInstallScript(
        missingRoot,
        missingBin,
        missingInstallDir.toAbsolutePath.toString
      )
      assertScriptFailed(
        "no-hash-tool",
        missingResult,
        "neither sha256sum nor shasum is available to verify the download"
      )
      assert(!Files.exists(missingInstallDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test("install.sh anchors a relative BINSTALLER_INSTALL_DIR to the caller working directory"):
      val root      = tempDirectory("install-relative-dir")
      val callerCwd = Files.createDirectories(root.resolve("caller-cwd"))
      val fixtures  = Files.createDirectories(root.resolve("fixtures"))
      val _         = buildValidRelease(root, fixtures, "#!/bin/sh\necho relative-dir\n")
      val fakeBin   = prepareFakeBin(root, fixtures)

      val result = runInstallScript(callerCwd, fakeBin, "nested/bin")
      assertScriptSucceeded("relative-install-dir", result)
      val installed = callerCwd.resolve("nested/bin/binstaller")
      assert(Files.isRegularFile(installed, LinkOption.NOFOLLOW_LINKS))
      assert(Files.isExecutable(installed))
      assert(Files.readString(installed).contains("relative-dir"))
      assert(result.output.contains(installed.toRealPath().toString))

    test("install.sh fails when HOME is unset for default install dir or BINSTALLER_UPDATE_PATH=1"):
      val defaultRoot     = tempDirectory("install-unset-home-default")
      val defaultFixtures = Files.createDirectories(defaultRoot.resolve("fixtures"))
      val defaultBin      = prepareFakeBin(defaultRoot, defaultFixtures)

      val defaultResult = runInstallScriptWith(
        defaultRoot,
        defaultBin,
        ScriptEnv(home = None, installDir = None)
      )
      assertScriptFailed(
        "unset-home-default-dir",
        defaultResult,
        "HOME is not set; set BINSTALLER_INSTALL_DIR explicitly"
      )

      val rcRoot       = tempDirectory("install-unset-home-update-path")
      val rcFixtures   = Files.createDirectories(rcRoot.resolve("fixtures"))
      val rcInstallDir = rcRoot.resolve("out-bin")
      val _            = buildValidRelease(rcRoot, rcFixtures, "#!/bin/sh\necho unset-home-rc\n")
      val rcBin        = prepareFakeBin(rcRoot, rcFixtures)

      val rcResult = runInstallScriptWith(
        rcRoot,
        rcBin,
        ScriptEnv(
          home = None,
          installDir = Some(rcInstallDir.toAbsolutePath.toString),
          extra = Map("BINSTALLER_UPDATE_PATH" -> "1")
        )
      )
      assertScriptFailed(
        "unset-home-update-path",
        rcResult,
        "HOME is not set; cannot update shell rc files"
      )

    test("install.sh rejects unsupported operating systems and architectures"):
      Vector(
        (
          "unsupported-os",
          FakeBinSpec(os = "FreeBSD", arch = "x86_64"),
          "unsupported OS: FreeBSD (supported: Linux and macOS)"
        ),
        (
          "unsupported-arch-linux",
          FakeBinSpec(os = "Linux", arch = "riscv64"),
          "unsupported architecture: riscv64"
        ),
        (
          "unsupported-arch-macos",
          FakeBinSpec(os = "Darwin", arch = "i386"),
          "unsupported architecture: i386"
        )
      ).foreach: (label, spec, expectedError) =>
        val root       = tempDirectory(s"install-platform-$label")
        val fixtures   = Files.createDirectories(root.resolve("fixtures"))
        val installDir = root.resolve("out-bin")
        val fakeBin    = prepareFakeBin(root, fixtures, spec)
        val result     = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)

        assertScriptFailed(label, result, expectedError)
        assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test("install.sh rejects non-hex and wrong-length SHA-256 digests"):
      val invalidDigestMessage = "checksum file contains an invalid SHA-256 digest"
      Vector(
        ("non-hex", s"${"g" + "0" * 63}  $archiveName\n"),
        ("too-short-63", s"${"a" * 63}  $archiveName\n"),
        ("too-long-65", s"${"a" * 65}  $archiveName\n"),
        ("empty-digest", s"  $archiveName\n")
      ).foreach: (label, badChecksum) =>
        val root       = tempDirectory(s"install-digest-$label")
        val fixtures   = Files.createDirectories(root.resolve("fixtures"))
        val installDir = root.resolve("out-bin")
        val _          = buildValidArchive(root, fixtures, "#!/bin/sh\necho digest\n")
        val _          = Files.writeString(fixtures.resolve(s"$archiveName.sha256"), badChecksum)
        val fakeBin    = prepareFakeBin(root, fixtures)
        val result     = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)

        assertScriptFailed(label, result, invalidDigestMessage)
        assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))

    test("install.sh handles leading-zero and multi-segment glibc version comparisons"):
      val linuxTarget = "linux-amd64"
      Vector(
        (
          "leading-zero-2.09-rejected",
          "2.09",
          Some("glibc 2.09 is too old; binstaller requires glibc 2.39 or newer")
        ),
        (
          "multi-segment-2.38.9-rejected",
          "2.38.9",
          Some("glibc 2.38.9 is too old; binstaller requires glibc 2.39 or newer")
        ),
        ("multi-segment-2.39.0-accepted", "2.39.0", None),
        ("multi-segment-2.39.1-accepted", "2.39.1", None),
        ("major-bump-3.0-accepted", "3.0", None)
      ).foreach: (label, glibcVersion, expectedError) =>
        val root       = tempDirectory(s"install-glibc-edge-$label")
        val fixtures   = Files.createDirectories(root.resolve("fixtures"))
        val installDir = root.resolve("out-bin")
        val _          = buildValidRelease(root, fixtures, s"#!/bin/sh\necho $label\n", linuxTarget)
        val spec       = FakeBinSpec(
          os = "Linux",
          arch = "x86_64",
          getconfScript = Some(s"#!/bin/sh\nprintf 'glibc $glibcVersion\\n'\n")
        )
        val fakeBin = prepareFakeBin(root, fixtures, spec)
        val result  = runInstallScript(root, fakeBin, installDir.toAbsolutePath.toString)

        expectedError match
          case Some(fragment) =>
            assertScriptFailed(label, result, fragment)
            assert(!Files.exists(installDir.resolve("binstaller"), LinkOption.NOFOLLOW_LINKS))
          case None =>
            assertScriptSucceeded(label, result)
            val installed = installDir.resolve("binstaller")
            assert(Files.isRegularFile(installed, LinkOption.NOFOLLOW_LINKS))
            assert(Files.readString(installed).contains(label))
