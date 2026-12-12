package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.ExecutableMode
import binstaller.config.Sha256Digest

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.UUID
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

/** POSIX executable mode parsed from a validated four-digit octal string. */
final case class ExecutableInstallMode(octal: String, numeric: Int):

  /** Convert numeric bits into POSIX file permissions. */
  def permissions: Set[PosixFilePermission] =
    val ownerRead    = permission(PosixFilePermission.OWNER_READ, 0x100)
    val ownerWrite   = permission(PosixFilePermission.OWNER_WRITE, 0x080)
    val ownerExecute = permission(PosixFilePermission.OWNER_EXECUTE, 0x040)
    val groupRead    = permission(PosixFilePermission.GROUP_READ, 0x020)
    val groupWrite   = permission(PosixFilePermission.GROUP_WRITE, 0x010)
    val groupExecute = permission(PosixFilePermission.GROUP_EXECUTE, 0x008)
    val otherRead    = permission(PosixFilePermission.OTHERS_READ, 0x004)
    val otherWrite   = permission(PosixFilePermission.OTHERS_WRITE, 0x002)
    val otherExecute = permission(PosixFilePermission.OTHERS_EXECUTE, 0x001)

    Vector(
      ownerRead,
      ownerWrite,
      ownerExecute,
      groupRead,
      groupWrite,
      groupExecute,
      otherRead,
      otherWrite,
      otherExecute
    ).flatten.toSet

  private def permission(
      permission: PosixFilePermission,
      bit: Int
  ): Option[PosixFilePermission] = if (numeric & bit) == bit then Some(permission) else None

/** Executable mode constructors. */
object ExecutableInstallMode:
  /** Default mode for installed executables. */
  val default: ExecutableInstallMode = unsafeFromOctal("0755")

  /** Convert an optional manifest mode into an executable install mode. */
  def fromConfig(mode: Option[ExecutableMode]): ExecutableInstallMode = mode match
    case Some(value) => fromOctal(value)
    case None        => default

  /** Parse an already-validated manifest mode. */
  def fromOctal(mode: ExecutableMode): ExecutableInstallMode = unsafeFromOctal(mode.value)

  // Integer.parseInt throws on a non-octal string, so it is confined here and reached only by
  // ExecutableMode values, whose constructor already enforced the format, and by the literal
  // default above.
  private def unsafeFromOctal(value: String): ExecutableInstallMode =
    ExecutableInstallMode(value, Integer.parseInt(value, 8))

/** Request to apply a POSIX mode to an executable inside a staged install. */
final case class ExecutableModeRequest(path: String, mode: ExecutableInstallMode)

/** Staging directory paired with the final install directory it will replace. */
final case class StagedInstall(stagingDir: Path, installDir: Path)

/** Expected filesystem failure while staging or replacing an install. */
enum InstallFileSystemError:
  case StagingFailed(message: String)
  case ModeApplicationFailed(path: String, mode: String, message: String)
  case ReplacementFailed(message: String)

/** Filesystem boundary for staging artifacts before replacing a final install directory. */
trait InstallFileSystem:

  /**
   * Stage a downloaded binary into a temporary install tree, streaming it from `artifact`.
   *
   * Abstract on purpose. A default that read the artifact into a byte array would let any
   * implementation pull a download-cap-sized file into the JVM heap simply by not overriding it.
   */
  def stageDirectBinaryFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      executablePath: String,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall]

  /** Stage the manifest's selected archive members into a temporary install tree, streamed. */
  def stageArchiveFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      archive: ResolvedArchive,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall]

  /** Whether the path is an existing regular file (never following symbolic links). */
  def isRegularFile(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

  /** Raw target of a symbolic link, or `None` when the path is not a readable symlink. */
  def symlinkTarget(path: Path): Option[Path] =
    if !Files.isSymbolicLink(path) then None
    else Try(Files.readSymbolicLink(path)).toOption

  /** Apply requested executable modes inside the staged install tree. */
  def applyExecutableModes(
      stagedInstall: StagedInstall,
      executables: Vector[ExecutableModeRequest]
  ): Either[InstallFileSystemError.ModeApplicationFailed, Unit]

  /** Replace the final install directory with the staged install tree. */
  def replaceInstall(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit]

  /**
   * Best-effort discard of an unused staged install tree.
   *
   * Implementations must tolerate an already-consumed or already-discarded staging path, so callers
   * may safely invoke this more than once during failure and cancellation cleanup.
   */
  def discardStaged(stagedInstall: StagedInstall): Unit

  /** Write `.binstaller-version` and `.binstaller-checksum` into a staged install tree. */
  def writeInstalledMetadata(
      stagedInstall: StagedInstall,
      version: String,
      artifactSha256: Sha256Digest
  ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] = InstalledMetadata
    .writeToStagingDir(stagedInstall.stagingDir, version, artifactSha256)
    .left
    .map(InstallFileSystemError.StagingFailed.apply)

  /** Read installed version and checksum metadata from `installDir`, if valid. */
  def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
    InstalledMetadata.read(installDir)

  /** Read the installed version marker from `installDir`, if valid. */
  def readInstalledVersion(installDir: Path): Option[String] =
    InstalledMetadata.readVersion(installDir)

  /** Verify every file recorded in `metadata` under `installDir` matches its SHA-256 digest. */
  def verifyInstalledChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
    InstalledMetadata.verifyChecksums(installDir, metadata)

  /** Whether either metadata filename exists (including as a symlink) under `installDir`. */
  def hasInstalledMetadata(installDir: Path): Boolean =
    InstalledMetadata.hasAnyMetadataFile(installDir)

/** Filesystem boundary constructors. */
object InstallFileSystem:
  /** NIO-backed filesystem implementation. */
  def nio: InstallFileSystem = NioInstallFileSystem

private[core] object NioInstallFileSystem extends InstallFileSystem:

  /**
   * Every staging entry point shares one lifecycle: create a staging directory next to the final
   * install, pre-create the requested subdirectories, write the payload, and on ANY failure delete
   * the staging directory again.
   *
   * That last step is the reason this is a function rather than a convention. A staging method that
   * forgets it leaves an orphaned `.<name>.stage-*` directory beside every failed install, and
   * nothing fails: the error the user sees is correct, the install is correctly not replaced, and
   * the litter accumulates silently until someone looks at the apps directory.
   */
  private def staged(installDir: Path, createDirectories: Vector[String])(
      writePayload: StagedInstall => Either[InstallFileSystemError.StagingFailed, Unit]
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    val normalizedInstallDir = installDir.toAbsolutePath.normalize()
    createStagingDirectory(normalizedInstallDir).flatMap: stagedInstall =>
      var succeeded = false
      try
        val result = stageCreateDirectories(stagedInstall, createDirectories)
          .flatMap(_ => writePayload(stagedInstall))
          .map(_ => stagedInstall)
        succeeded = result.isRight
        result
      finally
        // Clean up on both Left errors and abrupt exits (e.g. InterruptedException on cancellation)
        // without masking the primary exception.
        if !succeeded then
          val _ = Try(discardStaged(stagedInstall))

  override def stageDirectBinaryFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      executablePath: String,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    staged(installDir, createDirectories): stagedInstall =>
      resolveInside(stagedInstall.stagingDir, executablePath)
        .flatMap(path => copyBinary(artifact, path))
        .left.map(InstallFileSystemError.StagingFailed.apply)

  override def stageArchiveFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      archive: ResolvedArchive,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    staged(installDir, createDirectories): stagedInstall =>
      ArchiveExtractor.extractFile(archive, artifact, stagedInstall.stagingDir)
        .left.map(InstallFileSystemError.StagingFailed.apply)

  def applyExecutableModes(
      stagedInstall: StagedInstall,
      executables: Vector[ExecutableModeRequest]
  ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] = executables.iterator
    .map(applyExecutableMode(stagedInstall, _))
    .collectFirst:
      case Left(error) => error
  match
    case Some(error) =>
      discardStaged(stagedInstall)
      Left(error)
    case None => Right(())

  def replaceInstall(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    replaceInstallDirectory(stagedInstall) match
      case Right(())   => Right(())
      case Left(error) =>
        discardStaged(stagedInstall)
        Left(error)

  def discardStaged(stagedInstall: StagedInstall): Unit =
    val _ = SafePaths.deleteRecursively(stagedInstall.stagingDir)

  // Temp-dir infixes this filesystem creates next to an install; all are reclaimable orphans.
  private val tempInfixes: Vector[String]  = Vector("stage", "backup", "corrupt")
  private val staleTempThreshold: Duration = Duration.ofHours(1)

  private def installName(installDir: Path): String =
    Option(installDir.getFileName).map(_.toString).getOrElse("install")

  // Reclaim temp dirs left behind by a crashed earlier run of THIS tool. Age-guarded so a
  // concurrently-running install of the same tool (whose temp dirs are fresh) is never swept.
  private def sweepStaleSiblings(parent: Path, name: String): Unit =
    val _ = Try:
      if Files.isDirectory(parent) then
        Using.resource(Files.list(parent)): stream =>
          stream.iterator().asScala.foreach: candidate =>
            val candidateName = Option(candidate.getFileName).map(_.toString).getOrElse("")
            val isTemp = tempInfixes.exists(infix => candidateName.startsWith(s".$name.$infix-"))
            if isTemp && isStaleTemp(candidate) then
              val _ = SafePaths.deleteRecursively(candidate)

  private def isStaleTemp(path: Path): Boolean =
    Try(Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant)
      .toOption
      .exists(modified => modified.isBefore(Instant.now().minus(staleTempThreshold)))

  // createTempDirectory makes an owner-only directory by default, and the rename into place keeps
  // that mode: every install would be closed to other accounts, whatever the umask. Requesting all
  // bits hands the decision to the umask, exactly as a plain mkdir does.
  private val umaskDecidedMode: FileAttribute[java.util.Set[PosixFilePermission]] =
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx"))

  private def createStagingDirectory(
      installDir: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] = Try:
    val parent = Option(installDir.getParent).getOrElse(Path.of("").toAbsolutePath.normalize())
    val _      = Files.createDirectories(parent)
    val name   = installName(installDir)
    // Reclaim any stale stage/backup/corrupt orphans from a previously crashed install of this tool.
    sweepStaleSiblings(parent, name)
    // Staging lives next to the final install so the later move can be as atomic as the filesystem
    // allows and avoids cross-filesystem replacement surprises.
    StagedInstall(Files.createTempDirectory(parent, s".$name.stage-", umaskDecidedMode), installDir)
  match
    case Success(stagedInstall) => Right(stagedInstall)
    case Failure(error) => Left(InstallFileSystemError.StagingFailed(Diagnostics.describe(error)))

  private def stageCreateDirectories(
      stagedInstall: StagedInstall,
      createDirectories: Vector[String]
  ): Either[InstallFileSystemError.StagingFailed, Unit] = createDirectories.iterator
    .map: directory =>
      resolveInside(stagedInstall.stagingDir, directory).flatMap: path =>
        Try(Files.createDirectories(path)) match
          case Success(_)     => Right(())
          case Failure(error) => Left(Diagnostics.describe(error))
    .collectFirst:
      case Left(message) =>
        InstallFileSystemError.StagingFailed(message): InstallFileSystemError.StagingFailed
    .toLeft(())

  private def applyExecutableMode(
      stagedInstall: StagedInstall,
      executable: ExecutableModeRequest
  ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] =
    val normalizedStaging = stagedInstall.stagingDir.toAbsolutePath.normalize()
    // Mode changes are confined to regular files inside the staged tree, never the staging root
    // itself, symlinks, or the previous live install.
    resolveInside(normalizedStaging, executable.path)
      .left.map[InstallFileSystemError.ModeApplicationFailed](message =>
        InstallFileSystemError.ModeApplicationFailed(
          executable.path,
          executable.mode.octal,
          message
        )
      )
      .flatMap: executablePath =>
        if SafePaths.hasSymlinkSegment(normalizedStaging, executablePath) ||
          !Files.isRegularFile(executablePath, LinkOption.NOFOLLOW_LINKS)
        then
          Left(InstallFileSystemError.ModeApplicationFailed(
            executable.path,
            executable.mode.octal,
            "executable path must be a regular file inside staging directory"
          ))
        else
          Try(
            Files.setPosixFilePermissions(executablePath, executable.mode.permissions.asJava)
          ) match
            case Success(_)     => Right(())
            case Failure(error) => Left(
                InstallFileSystemError.ModeApplicationFailed(
                  executable.path,
                  executable.mode.octal,
                  Diagnostics.describe(error)
                )
              )

  private def copyBinary(source: Path, target: Path): Either[String, Unit] = Try:
    Option(target.getParent).foreach(Files.createDirectories(_))
    val _ = Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
  match
    case Success(_)     => Right(())
    case Failure(error) => Left(Diagnostics.describe(error))

  private def resolveInside(root: Path, relative: String): Either[String, Path] =
    SafePaths.resolveInside(root, relative)

  private def replaceInstallDirectory(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    val installDir = stagedInstall.installDir
    val parent     = Option(installDir.getParent).getOrElse(Path.of("").toAbsolutePath.normalize())
    val backupPrefix = s".${installName(installDir)}.backup-"

    replaceWithBackup(stagedInstall, installDir, parent, backupPrefix)

  private def replaceWithBackup(
      stagedInstall: StagedInstall,
      installDir: Path,
      parent: Path,
      backupPrefix: String
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    val hadExisting = Files.exists(installDir, LinkOption.NOFOLLOW_LINKS)
    // Assigned before the staged move is attempted, so a failure of that move still knows where
    // the old install was put.
    var backupDir = Option.empty[Path]
    val result    = Try:
      if hadExisting then backupDir = Some(moveToFreshSibling(installDir, parent, backupPrefix))
      val _ = Files.move(stagedInstall.stagingDir, installDir, StandardCopyOption.REPLACE_EXISTING)

    result match
      case Success(_) =>
        backupDir.foreach: dir =>
          warnOnResidue("backup directory", dir, SafePaths.deleteRecursively(dir))
        Right(())
      case Failure(error) =>
        // If the final move fails after moving the old install aside, attempt to restore it so a
        // failed upgrade does not silently leave the tool missing.
        val restoreError = restoreBackup(installDir, backupDir)
        val message      = restoreError match
          case Some(restore) => s"${Diagnostics.describe(error)}; rollback failed: $restore"
          case None          => Diagnostics.describe(error)
        Left(InstallFileSystemError.ReplacementFailed(message))

  // Move `source` onto a fresh random sibling name without REPLACE_EXISTING: the move itself
  // claims the name atomically, so a name claimed between naming and moving is retried with a new
  // name instead of being blindly overwritten. This replaces the old create-temp-dir-then-delete
  // dance, whose delete left a window for a third party to claim the name.
  private val freshSiblingAttempts = 3

  @tailrec
  private def moveToFreshSibling(
      source: Path,
      parent: Path,
      prefix: String,
      attemptsLeft: Int = freshSiblingAttempts
  ): Path =
    val candidate = parent.resolve(s"$prefix${UUID.randomUUID()}")
    Try(Files.move(source, candidate)) match
      case Success(moved) =>
        resetAge(moved)
        moved
      case Failure(_: FileAlreadyExistsException) if attemptsLeft > 1 =>
        moveToFreshSibling(source, parent, prefix, attemptsLeft - 1)
      case Failure(error) => throw error

  // A rename keeps the directory's modification time, so the backup of an install made last month
  // would look a month stale to sweepStaleSiblings the moment it exists. Best effort on purpose:
  // the directory is already moved, and a failure here must not turn into a rollback.
  private def resetAge(moved: Path): Unit =
    val _ = Try(Files.setLastModifiedTime(moved, FileTime.from(Instant.now())))

  private def restoreBackup(
      installDir: Path,
      backupDir: Option[Path]
  ): Option[String] = backupDir.filter(Files.exists(_, LinkOption.NOFOLLOW_LINKS)) match
    case None         => None
    case Some(backup) =>
      val restored = Try:
        if Files.exists(installDir, LinkOption.NOFOLLOW_LINKS) then
          // Move the failed partial install aside instead of deleting it, so the backup is never
          // the only surviving copy if the restore move below also fails. The aside is reclaimed
          // by sweepStaleSiblings on the next run even if we crash here.
          val parent =
            Option(installDir.getParent).getOrElse(Path.of("").toAbsolutePath.normalize())
          val corruptAside =
            moveToFreshSibling(installDir, parent, s".${installName(installDir)}.corrupt-")
          val _ = Files.move(backup, installDir, StandardCopyOption.REPLACE_EXISTING)
          warnOnResidue("corrupt aside", corruptAside, SafePaths.deleteRecursively(corruptAside))
        else
          val _ = Files.move(backup, installDir, StandardCopyOption.REPLACE_EXISTING)
      restored match
        case Success(_)     => None
        case Failure(error) => Some(Diagnostics.describe(error))

  private def warnOnResidue(purpose: String, root: Path, residue: Vector[Path]): Unit =
    if residue.nonEmpty then
      System.err.println(
        s"warning: could not fully remove $purpose $root; undeletable: ${residue.mkString(", ")}"
      )
