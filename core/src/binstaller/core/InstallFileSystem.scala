package binstaller.core

import binstaller.config.ExecutableMode
import binstaller.config.Sha256Digest

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import scala.util.Try

/** POSIX executable mode parsed from a validated four-digit octal string. */
final case class ExecutableInstallMode private (octal: String, numeric: Int):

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

  /** Validate and parse a four-digit octal executable mode string such as `0755`. */
  def fromString(value: String): Either[String, ExecutableInstallMode] =
    ExecutableMode.fromString(value).map(fromOctal)

  // Integer.parseInt throws on a non-octal string, so it is confined here and reached only by
  // ExecutableMode values, whose constructor already enforced the format, and by the literal
  // default above.
  private def unsafeFromOctal(value: String): ExecutableInstallMode =
    new ExecutableInstallMode(value, Integer.parseInt(value, 8))

/** Request to apply a POSIX mode to an executable inside a staged install. */
final case class ExecutableModeRequest(path: String, mode: ExecutableInstallMode)

/** Staging directory paired with the final install directory it will replace. */
final case class StagedInstall(stagingDir: Path, installDir: Path)

/** Expected filesystem failure while staging or replacing an install. */
enum InstallFileSystemError:
  case StagingFailed(message: String)
  case ModeApplicationFailed(path: String, mode: String, message: String)
  case ReplacementFailed(message: String)

/**
 * Filesystem boundary for staging artifacts before replacing a final install directory.
 *
 * The concrete default methods on this trait delegate to host `java.nio.file.Files` operations so
 * existing implementations remain source-compatible. Non-NIO or in-memory implementations MUST
 * override every concrete default method (`isRegularFile`, `isDirectory`, `isSymbolicLink`,
 * `existsNonSymlink`, `symlinkTarget`, `createLocalSymlink`, `writeInstalledMetadata`,
 * `readInstalledMetadata`, `readInstalledVersion`, `verifyInstalledChecksums`, and
 * `hasInstalledMetadata`) together so no call falls through to the local disk.
 */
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

  /**
   * Whether the path is an existing regular file (never following symbolic links).
   *
   * Default performs host NIO `java.nio.file.Files.isRegularFile`; override in non-NIO/in-memory
   * implementations.
   */
  def isRegularFile(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

  /**
   * Whether the path is an existing directory (never following symbolic links).
   *
   * Default performs host NIO `java.nio.file.Files.isDirectory`; override in non-NIO/in-memory
   * implementations.
   */
  def isDirectory(path: Path): Boolean = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

  /**
   * Whether the path is a symbolic link (never following symbolic links).
   *
   * Default performs host NIO `java.nio.file.Files.isSymbolicLink` and falls back to
   * [[symlinkTarget]] so existing non-NIO overrides remain compatible; override directly in
   * non-NIO/in-memory implementations.
   */
  def isSymbolicLink(path: Path): Boolean = Files.isSymbolicLink(path) ||
    symlinkTarget(path).isDefined

  /**
   * Whether `path` exists on the filesystem as a non-symlink entry (never following symbolic
   * links), returning `false` when the path is absent, unreadable, or a symbolic link.
   *
   * Default performs host NIO `java.nio.file.Files.exists` and `isSymbolicLink`; override in
   * non-NIO/in-memory implementations.
   */
  def existsNonSymlink(path: Path): Boolean =
    Try(Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path))
      .getOrElse(false)

  /**
   * Raw target of a symbolic link, or `None` when the path is not a readable symlink.
   *
   * Default performs host NIO `java.nio.file.Files.readSymbolicLink`; override in non-NIO/in-memory
   * implementations.
   */
  def symlinkTarget(path: Path): Option[Path] =
    if !Files.isSymbolicLink(path) then None
    else Try(Files.readSymbolicLink(path)).toOption

  /**
   * Atomically create or replace a non-sudo symbolic link at `path` pointing to `target`, refusing
   * an existing directory at `path` or any symlink segment between `installRoot` and `path`'s
   * parent.
   *
   * Default performs host NIO `java.nio.file.Files` operations; override in non-NIO/in-memory
   * implementations.
   */
  def createLocalSymlink(
      installRoot: Path,
      path: Path,
      target: Path
  ): Either[String, Unit] = NioInstallFileSystem.createLocalSymlink(installRoot, path, target)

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

  /**
   * Write `.binstaller-version` and `.binstaller-checksum` into a staged install tree.
   *
   * Default performs host NIO writes under `stagedInstall.stagingDir`; override in
   * non-NIO/in-memory implementations.
   */
  def writeInstalledMetadata(
      stagedInstall: StagedInstall,
      version: String,
      artifactSha256: Sha256Digest
  ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] = InstalledMetadata
    .writeToStagingDir(stagedInstall.stagingDir, version, artifactSha256)
    .left
    .map(InstallFileSystemError.StagingFailed.apply)

  /**
   * Read installed version and checksum metadata from `installDir`, if valid.
   *
   * Default performs host NIO reads under `installDir`; override in non-NIO/in-memory
   * implementations.
   */
  def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
    InstalledMetadata.read(installDir)

  /**
   * Read the installed version marker from `installDir`, if valid.
   *
   * Default performs host NIO reads under `installDir`; override in non-NIO/in-memory
   * implementations.
   */
  def readInstalledVersion(installDir: Path): Option[String] =
    InstalledMetadata.readVersion(installDir)

  /**
   * Verify every file recorded in `metadata` under `installDir` matches its SHA-256 digest.
   *
   * Default performs host NIO reads and hashing under `installDir`; override in non-NIO/in-memory
   * implementations.
   */
  def verifyInstalledChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
    InstalledMetadata.verifyChecksums(installDir, metadata)

  /**
   * Whether either metadata filename exists (including as a symlink) under `installDir`.
   *
   * Default performs host NIO `java.nio.file.Files.exists`; override in non-NIO/in-memory
   * implementations.
   */
  def hasInstalledMetadata(installDir: Path): Boolean =
    InstalledMetadata.hasAnyMetadataFile(installDir)

/** Filesystem boundary constructors. */
object InstallFileSystem:

  /** NIO-backed filesystem implementation that reports undeletable residue warnings to `stderr`. */
  def nio: InstallFileSystem = NioInstallFileSystem

  /**
   * NIO-backed filesystem implementation routing scrubbed residue warnings (such as undeletable
   * backup or corrupt-aside directories after replacement) to `onWarning`.
   *
   * Messages delivered to `onWarning` are pre-scrubbed for terminal safety via `RenderSafety`.
   * Non-fatal exceptions thrown by `onWarning` are swallowed so warning delivery never aborts an
   * install or rollback.
   */
  def nio(onWarning: String => Unit): InstallFileSystem = NioInstallFileSystemImpl(onWarning)
