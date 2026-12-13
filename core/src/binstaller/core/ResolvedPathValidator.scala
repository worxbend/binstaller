package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.SymlinkPrivilege
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.util.Failure
import scala.util.Success
import scala.util.Try

private[core] object ResolvedPathValidator:

  def stateFile(value: String, path: String): Vector[ValidationError] =
    filename(value, path, "state filename")

  def downloadFilename(value: String, path: String): Vector[ValidationError] =
    filename(value, path, "download filename")

  def archivePath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, allowCurrentDirectory = true, rejectReservedMetadata = false)

  def archiveTargetPath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, allowCurrentDirectory = true, rejectReservedMetadata = true)

  def archiveFileSourcePath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, allowCurrentDirectory = false, rejectReservedMetadata = false)

  def installRelativePath(value: String, path: String, label: String): Vector[ValidationError] =
    relativePath(value, path, label, allowCurrentDirectory = false, rejectReservedMetadata = true)

  def isReservedMetadataTarget(normalizedRelative: Path): Boolean =
    normalizedRelative.getNameCount >= 1 &&
      InstalledMetadata.metadataFileNames.contains(normalizedRelative.getName(0).toString)

  def isReservedMetadataPath(installRoot: Path, resolved: Path): Boolean =
    val normalizedRoot     = installRoot.toAbsolutePath.normalize()
    val normalizedResolved = resolved.toAbsolutePath.normalize()
    normalizedResolved.startsWith(normalizedRoot) &&
    normalizedResolved != normalizedRoot &&
    isReservedMetadataTarget(normalizedRoot.relativize(normalizedResolved))

  // Checked at plan time with the rule apply uses, because apply reaches its own check only after
  // it has replaced the install. A sudo link lands outside installDir by design, so the two
  // privileges follow different rules.
  def symlinkPath(
      value: String,
      path: String,
      installDir: String,
      privilege: SymlinkPrivilege
  ): Vector[ValidationError] =
    val label = privilege match
      case SymlinkPrivilege.User => "local symlink path"
      case SymlinkPrivilege.Sudo => "sudo symlink path"
    val errors =
      symlinkEnd(value, path, label)(SymlinkPaths.linkPath(Path.of(installDir), value, privilege))
    if errors.nonEmpty then errors
    else
      val resolvedLink = Try(Path.of(installDir)).toOption.flatMap: root =>
        SymlinkPaths.linkPath(root, value, privilege).toOption.map(root -> _)
      resolvedLink match
        case Some((root, resolved))
            if resolved.toAbsolutePath.normalize() == root.toAbsolutePath.normalize() =>
          Vector(ValidationError(path, s"$label must not equal installDir"))
        case Some((root, resolved)) if isReservedMetadataPath(root, resolved) =>
          Vector(ValidationError(path, s"$label must not target reserved binstaller metadata"))
        case _ => Vector.empty

  def symlinkTarget(
      value: String,
      path: String,
      installDir: String
  ): Vector[ValidationError] =
    symlinkEnd(value, path, "symlink target")(SymlinkPaths.target(Path.of(installDir), value))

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
        yield SymlinkPaths.distinctEnds(link, target)
      ends match
        case Right(Left(message))       => Vector(ValidationError(path, s"symlink path $message"))
        case Right(Right(())) | Left(_) => Vector.empty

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
        case Right(linkPath) => symlinkCollisionMessage(
            root,
            linkPath.toAbsolutePath.normalize(),
            executablePaths,
            archiveFilePaths,
            createDirectories,
            archiveDirectoryPaths
          ).map(ValidationError(path, _)).toVector

  private[core] def symlinkCollisionMessage(
      normalizedRoot: Path,
      normalizedLink: Path,
      executablePaths: Vector[String],
      archiveFilePaths: Vector[String],
      createDirectories: Vector[String],
      archiveDirectoryPaths: Vector[String]
  ): Option[String] =
    if normalizedLink == normalizedRoot then Some("symlink path must not equal installDir")
    else
      fileCollisionMessage(normalizedRoot, normalizedLink, executablePaths, "declared executable")
        .orElse(fileCollisionMessage(
          normalizedRoot,
          normalizedLink,
          archiveFilePaths,
          "declared archive file"
        ))
        .orElse(directoryCollisionMessage(
          normalizedRoot,
          normalizedLink,
          createDirectories,
          "declared directory"
        ))
        .orElse(directoryCollisionMessage(
          normalizedRoot,
          normalizedLink,
          archiveDirectoryPaths,
          "declared archive directory"
        ))

  private def fileCollisionMessage(
      normalizedRoot: Path,
      normalizedLink: Path,
      relativePaths: Vector[String],
      label: String
  ): Option[String] = relativePaths.iterator
    .flatMap: raw =>
      SafePaths
        .resolveInsideNormalized(normalizedRoot, raw)
        .toOption
        .map(path => raw -> path.toAbsolutePath.normalize())
    .collectFirst:
      case (raw, resolved) if resolved == normalizedLink =>
        s"symlink path must not overwrite $label '$raw'"
      case (raw, resolved) if resolved.startsWith(normalizedLink) =>
        s"symlink path must not collide with ancestor of $label '$raw'"
      case (raw, resolved) if normalizedLink.startsWith(resolved) =>
        s"symlink path must not be nested under $label '$raw'"

  private def directoryCollisionMessage(
      normalizedRoot: Path,
      normalizedLink: Path,
      relativePaths: Vector[String],
      label: String
  ): Option[String] = relativePaths.iterator
    .flatMap: raw =>
      SafePaths
        .resolveInsideNormalized(normalizedRoot, raw, allowCurrentDirectory = true)
        .toOption
        .map(_.toAbsolutePath.normalize())
        .filter(_ != normalizedRoot)
        .map(raw -> _)
    .collectFirst:
      case (raw, resolved) if resolved == normalizedLink =>
        s"symlink path must not overwrite $label '$raw'"
      case (raw, resolved) if resolved.startsWith(normalizedLink) =>
        s"symlink path must not collide with ancestor of $label '$raw'"

  // `resolved` is by-name so the `Try` also covers an installDir the platform cannot parse.
  private def symlinkEnd(value: String, path: String, label: String)(
      resolved: => Either[String, Path]
  ): Vector[ValidationError] =
    val syntaxErrors = pathSyntax(value, path, label)
    if syntaxErrors.nonEmpty then syntaxErrors
    else
      Try(resolved) match
        case Failure(error) =>
          Vector(ValidationError(path, s"invalid $label: ${Diagnostics.describe(error)}"))
        case Success(Left(message)) => Vector(ValidationError(path, s"$label $message"))
        case Success(Right(_))      => Vector.empty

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
      allowCurrentDirectory: Boolean,
      rejectReservedMetadata: Boolean
  ): Vector[ValidationError] =
    val syntaxErrors = pathSyntax(value, path, label)
    if syntaxErrors.nonEmpty then syntaxErrors
    else
      RelativeInstallPath.fromString(value, allowCurrentDirectory) match
        case Left(message) => Vector(ValidationError(path, s"$label $message"))
        case Right(validated)
            if rejectReservedMetadata && isReservedMetadataTarget(validated.path) =>
          Vector(ValidationError(path, s"$label must not target reserved binstaller metadata"))
        case Right(_) => Vector.empty
