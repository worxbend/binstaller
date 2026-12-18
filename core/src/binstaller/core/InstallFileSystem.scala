package binstaller.core

import binstaller.config.ExecutableMode
import binstaller.config.Sha256Digest

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Objects
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** POSIX executable mode parsed from a validated four-digit octal string. */
final case class ExecutableInstallMode private (octal: String, numeric: Int):

  /** Convert numeric bits into POSIX file permissions. */
  def permissions: Set[PosixFilePermission] =
    val builder = Set.newBuilder[PosixFilePermission]
    ExecutableInstallMode.permissionBits.foreach: (perm, bit) =>
      if (numeric & bit) == bit then
        val _ = builder += perm
    builder.result()

/** Executable mode constructors. */
object ExecutableInstallMode:

  private val permissionBits: Vector[(PosixFilePermission, Int)] = Vector(
    PosixFilePermission.OWNER_READ     -> 0x100,
    PosixFilePermission.OWNER_WRITE    -> 0x080,
    PosixFilePermission.OWNER_EXECUTE  -> 0x040,
    PosixFilePermission.GROUP_READ     -> 0x020,
    PosixFilePermission.GROUP_WRITE    -> 0x010,
    PosixFilePermission.GROUP_EXECUTE  -> 0x008,
    PosixFilePermission.OTHERS_READ    -> 0x004,
    PosixFilePermission.OTHERS_WRITE   -> 0x002,
    PosixFilePermission.OTHERS_EXECUTE -> 0x001
  )

  /** Default mode for installed executables. */
  val default: ExecutableInstallMode = unsafeFromOctal("0755")

  /** Convert an optional manifest mode into an executable install mode. */
  def fromConfig(mode: Option[ExecutableMode]): ExecutableInstallMode =
    Objects.requireNonNull(mode, "mode must not be null") match
      case Some(value) => fromOctal(value)
      case None        => default

  /** Parse an already-validated manifest mode. */
  def fromOctal(mode: ExecutableMode): ExecutableInstallMode =
    unsafeFromOctal(Objects.requireNonNull(mode, "mode must not be null").value)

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

/** Narrow read-only filesystem probe for regular files, directories, and symbolic links. */
trait InstallPathProbe:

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
   * Default composes [[isSymbolicLink]], [[isRegularFile]], and [[isDirectory]] before falling back
   * to host NIO `java.nio.file.Files.exists` for non-regular/non-directory entries, so custom
   * non-NIO implementations overriding those probes stay consistent; override directly in
   * non-NIO/in-memory implementations when full control is needed.
   */
  def existsNonSymlink(path: Path): Boolean = !isSymbolicLink(path) &&
    (isRegularFile(path) || isDirectory(path) ||
      Try(Files.exists(path, LinkOption.NOFOLLOW_LINKS)).getOrElse(false))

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
   * POSIX file permissions for `path` (never following symbolic links), or `None` when the path is
   * absent, unreadable, or on a filesystem without POSIX permission support.
   *
   * Default performs host NIO `java.nio.file.Files.getPosixFilePermissions`; override in
   * non-NIO/in-memory implementations (returning `None` when POSIX mode enforcement does not
   * apply).
   */
  def posixPermissions(path: Path): Option[Set[PosixFilePermission]] =
    Try(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).asScala.toSet).toOption

/** Narrow port for creating non-sudo symbolic links inside an install root. */
trait LocalSymlinkPort:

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

/** Narrow port for persisting, reading, and verifying installed tool metadata files. */
trait InstalledMetadataPort:

  /**
   * Write `.binstaller-version` and `.binstaller-checksum` into a staged install tree.
   *
   * `installSpecSha256` is the digest of the resolved install spec that produced the tree. An
   * implementation must persist it so [[readInstalledMetadata]] can return it as `Some`; without it
   * the tool is never skipped as already installed.
   *
   * Default performs host NIO writes under `stagedInstall.stagingDir`; override in
   * non-NIO/in-memory implementations.
   */
  def writeInstalledMetadata(
      stagedInstall: StagedInstall,
      version: String,
      artifactSha256: Sha256Digest,
      installSpecSha256: Sha256Digest
  ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] = NioInstalledMetadataStore
    .writeToStagingDir(stagedInstall.stagingDir, version, artifactSha256, installSpecSha256)
    .left
    .map(InstallFileSystemError.StagingFailed.apply)

  /**
   * Read installed version and checksum metadata from `installDir`, if valid.
   *
   * Metadata whose `installSpecSha256` is `None` (written before binstaller recorded the digest, or
   * by a port that does not persist it) never justifies a skip, so the tool is reinstalled.
   *
   * Default performs host NIO reads under `installDir`; override in non-NIO/in-memory
   * implementations.
   */
  def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
    NioInstalledMetadataStore.read(installDir)

  /**
   * Read the installed version marker from `installDir`, if valid.
   *
   * Default performs host NIO reads under `installDir`; override in non-NIO/in-memory
   * implementations.
   */
  def readInstalledVersion(installDir: Path): Option[String] =
    NioInstalledMetadataStore.readVersion(installDir)

  /**
   * Verify every file recorded in `metadata` under `installDir` matches its SHA-256 digest.
   *
   * Default performs host NIO reads and hashing under `installDir`; override in non-NIO/in-memory
   * implementations.
   */
  def verifyInstalledChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
    NioInstalledMetadataStore.verifyChecksums(installDir, metadata)

  /**
   * Whether either metadata filename exists (including as a symlink) under `installDir`.
   *
   * Default performs host NIO `java.nio.file.Files.exists`; override in non-NIO/in-memory
   * implementations.
   */
  def hasInstalledMetadata(installDir: Path): Boolean =
    NioInstalledMetadataStore.hasAnyMetadataFile(installDir)

/**
 * Filesystem boundary for staging artifacts before replacing a final install directory.
 *
 * Composes [[InstallPathProbe]], [[LocalSymlinkPort]], and [[InstalledMetadataPort]] with the
 * staging/replacement operations. The concrete default methods inherited from those sub-ports
 * delegate to host `java.nio.file.Files` operations so existing implementations remain
 * source-compatible. Non-NIO or in-memory implementations MUST override every concrete default
 * method together, and decorator wrappers should extend [[DelegatingInstallFileSystem]] so every
 * call forwards to the wrapped delegate rather than falling through to host disk NIO.
 */
trait InstallFileSystem extends InstallPathProbe with LocalSymlinkPort with InstalledMetadataPort:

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
 * Forwarding decorator base class that delegates every [[InstallFileSystem]] method to `delegate`.
 *
 * Subclass this when intercepting one or more operations so unoverridden probes, symlink calls, and
 * metadata operations still route through `delegate` instead of silently falling back to host NIO.
 */
abstract class DelegatingInstallFileSystem(protected val delegate: InstallFileSystem)
    extends InstallFileSystem:
  val _ = Objects.requireNonNull(delegate, "delegate must not be null")

  override def stageDirectBinaryFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      executablePath: String,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    delegate.stageDirectBinaryFromFile(installDir, createDirectories, executablePath, artifact)

  override def stageArchiveFromFile(
      installDir: Path,
      createDirectories: Vector[String],
      archive: ResolvedArchive,
      artifact: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] =
    delegate.stageArchiveFromFile(installDir, createDirectories, archive, artifact)

  override def isRegularFile(path: Path): Boolean = delegate.isRegularFile(path)

  override def isDirectory(path: Path): Boolean = delegate.isDirectory(path)

  override def isSymbolicLink(path: Path): Boolean = delegate.isSymbolicLink(path)

  override def existsNonSymlink(path: Path): Boolean = delegate.existsNonSymlink(path)

  override def symlinkTarget(path: Path): Option[Path] = delegate.symlinkTarget(path)

  override def posixPermissions(path: Path): Option[Set[PosixFilePermission]] =
    delegate.posixPermissions(path)

  override def createLocalSymlink(
      installRoot: Path,
      path: Path,
      target: Path
  ): Either[String, Unit] = delegate.createLocalSymlink(installRoot, path, target)

  override def applyExecutableModes(
      stagedInstall: StagedInstall,
      executables: Vector[ExecutableModeRequest]
  ): Either[InstallFileSystemError.ModeApplicationFailed, Unit] =
    delegate.applyExecutableModes(stagedInstall, executables)

  override def replaceInstall(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] = delegate.replaceInstall(stagedInstall)

  override def discardStaged(stagedInstall: StagedInstall): Unit =
    delegate.discardStaged(stagedInstall)

  override def writeInstalledMetadata(
      stagedInstall: StagedInstall,
      version: String,
      artifactSha256: Sha256Digest,
      installSpecSha256: Sha256Digest
  ): Either[InstallFileSystemError.StagingFailed, InstalledMetadata] =
    delegate.writeInstalledMetadata(stagedInstall, version, artifactSha256, installSpecSha256)

  override def readInstalledMetadata(installDir: Path): Option[InstalledMetadata] =
    delegate.readInstalledMetadata(installDir)

  override def readInstalledVersion(installDir: Path): Option[String] =
    delegate.readInstalledVersion(installDir)

  override def verifyInstalledChecksums(installDir: Path, metadata: InstalledMetadata): Boolean =
    delegate.verifyInstalledChecksums(installDir, metadata)

  override def hasInstalledMetadata(installDir: Path): Boolean =
    delegate.hasInstalledMetadata(installDir)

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
  def nio(onWarning: String => Unit): InstallFileSystem =
    NioInstallFileSystemImpl(Objects.requireNonNull(onWarning, "onWarning must not be null"))
