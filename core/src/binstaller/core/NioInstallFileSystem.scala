package binstaller.core

import binstaller.config.Diagnostics

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.UUID
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using
import scala.util.control.NonFatal

private[core] object StaleTempSweeper:

  /** Sibling temporary-directory kinds created beside an install and reclaimed if orphaned. */
  enum TempKind(val infix: String):
    case Stage   extends TempKind("stage")
    case Backup  extends TempKind("backup")
    case Corrupt extends TempKind("corrupt")

  private val staleTempThreshold: Duration = Duration.ofHours(1)

  def installName(installDir: Path): String =
    Option(installDir.getFileName).map(_.toString).getOrElse("install")

  def prefix(installDir: Path, kind: TempKind): String = prefix(installName(installDir), kind)

  def prefix(name: String, kind: TempKind): String = s".$name.${kind.infix}-"

  // Reclaim temp dirs left behind by a crashed earlier run of THIS tool. Age-guarded so a
  // concurrently-running install of the same tool (whose temp dirs are fresh) is never swept.
  def sweepStaleSiblings(parent: Path, name: String): Unit =
    val _ = Try:
      if Files.isDirectory(parent) then
        Using.resource(Files.list(parent)): stream =>
          stream.iterator().asScala.foreach: candidate =>
            val candidateName = Option(candidate.getFileName).map(_.toString).getOrElse("")
            val isTemp        =
              TempKind.values.exists(kind => candidateName.startsWith(prefix(name, kind)))
            if isTemp && isStaleTemp(candidate) then
              val _ = SafePaths.deleteRecursively(candidate)

  private def isStaleTemp(path: Path): Boolean =
    Try(Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant)
      .toOption
      .exists(modified => modified.isBefore(Instant.now().minus(staleTempThreshold)))

private[core] class NioInstallFileSystemImpl(onWarning: String => Unit) extends InstallFileSystem:
  private val replacement = StagedReplacement(onWarning)

  // createTempDirectory makes an owner-only directory by default, and the rename into place keeps
  // that mode: every install would be closed to other accounts, whatever the umask. Requesting all
  // bits hands the decision to the umask, exactly as a plain mkdir does.
  private val umaskDecidedMode: FileAttribute[java.util.Set[PosixFilePermission]] =
    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx"))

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

  override def isSymbolicLink(path: Path): Boolean = Files.isSymbolicLink(path)

  override def existsNonSymlink(path: Path): Boolean =
    Try(Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path))
      .getOrElse(false)

  override def createLocalSymlink(
      installRoot: Path,
      path: Path,
      target: Path
  ): Either[String, Unit] =
    val normalizedRoot = installRoot.toAbsolutePath.normalize()
    val normalizedPath = path.toAbsolutePath.normalize()
    if normalizedPath == normalizedRoot || !normalizedPath.startsWith(normalizedRoot) then
      Left("symlink path must resolve inside installDir")
    else
      val parent = Option(normalizedPath.getParent).getOrElse(normalizedRoot)
      validateLocalSymlinkTarget(normalizedRoot, parent, normalizedPath).flatMap: _ =>
        Try(Files.createDirectories(parent)) match
          case Failure(error) => Left(Diagnostics.describe(error))
          case Success(_)     =>
            validateLocalSymlinkTarget(normalizedRoot, parent, normalizedPath).flatMap: _ =>
              replaceLocalSymlinkAtomically(parent, normalizedPath, target)

  private def validateLocalSymlinkTarget(
      normalizedRoot: Path,
      parent: Path,
      path: Path
  ): Either[String, Unit] =
    if Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) then
      Left("symlink path is an existing directory")
    else if Files.isSymbolicLink(normalizedRoot) ||
      SafePaths.hasSymlinkSegment(normalizedRoot, parent)
    then Left("symlink parent traverses a symbolic link inside installDir")
    else Right(())

  private def replaceLocalSymlinkAtomically(
      parent: Path,
      normalizedPath: Path,
      target: Path
  ): Either[String, Unit] =
    var tempLink = Option.empty[Path]
    try
      val sibling =
        parent.resolve(s".${normalizedPath.getFileName}.symlink-tmp-${UUID.randomUUID()}")
      val _ = Files.createSymbolicLink(sibling, target)
      tempLink = Some(sibling)
      val _ = SafePaths.moveReplacing(sibling, normalizedPath)
      tempLink = None
      Right(())
    catch
      case NonFatal(error) => Left(Diagnostics.describe(error))
    finally
      tempLink.foreach: tmp =>
        val _ = Try(Files.deleteIfExists(tmp))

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
    replacement.replace(stagedInstall) match
      case Right(())   => Right(())
      case Left(error) =>
        discardStaged(stagedInstall)
        Left(error)

  def discardStaged(stagedInstall: StagedInstall): Unit =
    val _ = SafePaths.deleteRecursively(stagedInstall.stagingDir)

  private def createStagingDirectory(
      installDir: Path
  ): Either[InstallFileSystemError.StagingFailed, StagedInstall] = Try:
    val parent = SafePaths.parentOrCwd(installDir)
    val _      = Files.createDirectories(parent)
    val name   = StaleTempSweeper.installName(installDir)
    // Reclaim any stale stage/backup/corrupt orphans from a previously crashed install of this tool.
    StaleTempSweeper.sweepStaleSiblings(parent, name)
    // Staging lives next to the final install so the later move can be as atomic as the filesystem
    // allows and avoids cross-filesystem replacement surprises.
    StagedInstall(
      Files.createTempDirectory(
        parent,
        StaleTempSweeper.prefix(name, StaleTempSweeper.TempKind.Stage),
        umaskDecidedMode
      ),
      installDir
    )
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
        if !Files.isDirectory(normalizedStaging, LinkOption.NOFOLLOW_LINKS) ||
          SafePaths.hasSymlinkSegment(normalizedStaging, executablePath) ||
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

  private def copyBinary(source: Path, target: Path): Either[String, Unit] =
    if Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) then
      Left("executable target path is an existing directory")
    else
      Try:
        Option(target.getParent).foreach(Files.createDirectories(_))
        val _ = Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
      match
        case Success(_)     => Right(())
        case Failure(error) => Left(Diagnostics.describe(error))

  private def resolveInside(root: Path, relative: String): Either[String, Path] =
    SafePaths.resolveInside(root, relative)

private[core] object NioInstallFileSystem
    extends NioInstallFileSystemImpl(message => System.err.println(message))
