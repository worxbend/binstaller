package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.SymlinkPrivilege
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.util.Failure
import scala.util.Success
import scala.util.Try

private[core] object ResolvedPathValidator:

  private enum CurrentDirPolicy:
    case Allow, Reject

  private enum MetadataTargetPolicy:
    case Allow, Reject

  def stateFile(value: String, path: String): Vector[ValidationError] =
    filename(value, path, "state filename")

  def downloadFilename(value: String, path: String): Vector[ValidationError] =
    filename(value, path, "download filename")

  def archivePath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, CurrentDirPolicy.Allow, MetadataTargetPolicy.Allow)

  def archiveTargetPath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, CurrentDirPolicy.Allow, MetadataTargetPolicy.Reject)

  def archiveFileSourcePath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, CurrentDirPolicy.Reject, MetadataTargetPolicy.Allow)

  def installRelativePath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, CurrentDirPolicy.Reject, MetadataTargetPolicy.Reject)

  def isReservedMetadataTarget(normalizedRelative: Path): Boolean =
    InstalledMetadata.isReservedMetadataTarget(normalizedRelative)

  def isReservedMetadataPath(installRoot: Path, resolved: Path): Boolean =
    InstalledMetadata.isReservedMetadataPath(installRoot, resolved)

  // Checked at plan time with the rule apply uses, because apply reaches its own check only after
  // it has replaced the install. A sudo link lands outside installDir by design, so the two
  // privileges follow different rules.
  def symlinkPath(
      value: String,
      path: String,
      installDir: String,
      privilege: SymlinkPrivilege
  ): Vector[ValidationError] = validateAndResolveSymlinkPath(
    value,
    path,
    Try(Path.of(installDir).toAbsolutePath.normalize()).toOption,
    installDir,
    privilege
  ).fold(identity, _ => Vector.empty)

  def validateAndResolveSymlinkPath(
      value: String,
      path: String,
      normalizedInstallRoot: Option[Path],
      installDir: String,
      privilege: SymlinkPrivilege
  ): Either[Vector[ValidationError], Path] =
    val label = privilege match
      case SymlinkPrivilege.User => "local symlink path"
      case SymlinkPrivilege.Sudo => "sudo symlink path"
    symlinkEnd(value, path, label) {
      val root = normalizedInstallRoot.getOrElse(Path.of(installDir).toAbsolutePath.normalize())
      SymlinkPaths.linkPath(root, value, privilege).map(root -> _.toAbsolutePath.normalize())
    }.flatMap: (root, normalizedLink) =>
      if normalizedLink == root then
        Left(Vector(ValidationError(path, s"$label must not equal installDir")))
      else if InstalledMetadata.isReservedMetadataPath(root, normalizedLink) then
        Left(Vector(ValidationError(path, s"$label must not target reserved binstaller metadata")))
      else Right(normalizedLink)

  def symlinkTarget(
      value: String,
      path: String,
      installDir: String
  ): Vector[ValidationError] = validateAndResolveSymlinkTarget(
    value,
    path,
    Try(Path.of(installDir).toAbsolutePath.normalize()).toOption,
    installDir
  ).fold(identity, _ => Vector.empty)

  def validateAndResolveSymlinkTarget(
      value: String,
      path: String,
      normalizedInstallRoot: Option[Path],
      installDir: String
  ): Either[Vector[ValidationError], Path] = symlinkEnd(value, path, "symlink target") {
    val root = normalizedInstallRoot.getOrElse(Path.of(installDir).toAbsolutePath.normalize())
    SymlinkPaths.target(root, value)
  }

  /** Call only for a link whose two ends each passed [[symlinkPath]] and [[symlinkTarget]]. */
  def distinctSymlinkEnds(
      symlink: ResolvedSymlink,
      path: String,
      installDir: String
  ): Vector[ValidationError] = Try(Path.of(installDir)) match
    case Failure(_)    => Vector.empty
    case Success(root) =>
      val ends =
        for
          link   <- SymlinkPaths.linkPath(root, symlink.path, symlink.privilege)
          target <- SymlinkPaths.target(root, symlink.target)
        yield distinctSymlinkEnds(link, target, path)
      ends.getOrElse(Vector.empty)

  def distinctSymlinkEnds(
      normalizedLink: Path,
      normalizedTarget: Path,
      path: String
  ): Vector[ValidationError] = SymlinkPaths.distinctEnds(normalizedLink, normalizedTarget) match
    case Left(message) => Vector(ValidationError(path, s"symlink path $message"))
    case Right(())     => Vector.empty

  /** Reject a symlink whose resolved path would overwrite any declared executable regular file. */
  def symlinkExecutableCollision(
      symlink: ResolvedSymlink,
      path: String,
      installDir: String,
      executablePaths: Vector[String]
  ): Vector[ValidationError] = symlinkInstallCollisions(
    symlink,
    path,
    installDir,
    executablePaths,
    archiveFilePaths = Vector.empty,
    createDirectories = Vector.empty,
    archiveDirectoryPaths = Vector.empty
  )

  /**
   * Reject a symlink whose resolved path collides with declared executables, extracted archive
   * files, `createDirectories`, or extracted archive directory roots (including ancestor/descendant
   * conflicts).
   */
  def symlinkInstallCollisions(
      symlink: ResolvedSymlink,
      path: String,
      installDir: String,
      executablePaths: Vector[String],
      archiveFilePaths: Vector[String],
      createDirectories: Vector[String],
      archiveDirectoryPaths: Vector[String]
  ): Vector[ValidationError] = Try(Path.of(installDir).toAbsolutePath.normalize()) match
    case Failure(_)    => Vector.empty
    case Success(root) => SymlinkPaths.linkPath(root, symlink.path, symlink.privilege) match
        case Left(_)         => Vector.empty
        case Right(linkPath) =>
          val index = SymlinkPaths.collisionIndex(
            root,
            executablePaths,
            archiveFilePaths,
            createDirectories,
            archiveDirectoryPaths
          )
          index.installCollision(linkPath.toAbsolutePath.normalize())
            .map(ValidationError(path, _))
            .toVector

  // `resolved` is by-name so the `Try` also covers an installDir the platform cannot parse.
  private def symlinkEnd[A](value: String, path: String, label: String)(
      resolved: => Either[String, A]
  ): Either[Vector[ValidationError], A] =
    val syntaxErrors = pathSyntax(value, path, label)
    if syntaxErrors.nonEmpty then Left(syntaxErrors)
    else
      Try(resolved) match
        case Failure(error) =>
          Left(Vector(ValidationError(path, s"invalid $label: ${Diagnostics.describe(error)}")))
        case Success(Left(message)) => Left(Vector(ValidationError(path, s"$label $message")))
        case Success(Right(result)) => Right(result)

  def pathSyntax(value: String, path: String, label: String): Vector[ValidationError] =
    PathSyntaxRules.validate(value) match
      case Left(violation) => Vector(ValidationError(path, s"$label ${violation.message}"))
      case Right(())       => Vector.empty

  private def filename(value: String, path: String, label: String): Vector[ValidationError] =
    val syntaxErrors = pathSyntax(value, path, label)
    if syntaxErrors.nonEmpty then syntaxErrors
    else if value.contains('/') then
      Vector(ValidationError(path, s"$label must be a filename, not a path"))
    else if value == "." || value == ".." then
      Vector(ValidationError(path, s"$label must not be a traversal segment"))
    else
      Try(Path.of(value)) match
        case Failure(error) =>
          Vector(ValidationError(path, s"invalid $label: ${Diagnostics.describe(error)}"))
        case Success(file) if file.isAbsolute || file.getNameCount != 1 =>
          Vector(ValidationError(path, s"$label must be a filename in the current directory"))
        case Success(_) => Vector.empty

  private def relativePath(
      value: String,
      path: String,
      label: String,
      currentDir: CurrentDirPolicy,
      metadataTarget: MetadataTargetPolicy
  ): Vector[ValidationError] = RelativeInstallPath.fromString(
    value,
    allowCurrentDirectory = currentDir == CurrentDirPolicy.Allow
  ) match
    case Left(message) => Vector(ValidationError(path, s"$label $message"))
    case Right(validated)
        if metadataTarget == MetadataTargetPolicy.Reject &&
          InstalledMetadata.isReservedMetadataTarget(validated.path) =>
      Vector(ValidationError(path, s"$label must not target reserved binstaller metadata"))
    case Right(_) => Vector.empty
