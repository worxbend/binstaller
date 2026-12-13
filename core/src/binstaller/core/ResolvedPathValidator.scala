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

  // Checked at plan time with the rule apply uses, because apply reaches its own check only after
  // it has replaced the install. A sudo link lands outside installDir by design, so the two
  // privileges follow different rules.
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
      else if InstalledMetadata.isReservedMetadataPathNormalized(root, normalizedLink) then
        Left(Vector(ValidationError(path, s"$label must not target reserved binstaller metadata")))
      else Right(normalizedLink)

  def validateAndResolveSymlinkTarget(
      value: String,
      path: String,
      normalizedInstallRoot: Option[Path],
      installDir: String
  ): Either[Vector[ValidationError], Path] = symlinkEnd(value, path, "symlink target") {
    val root = normalizedInstallRoot.getOrElse(Path.of(installDir).toAbsolutePath.normalize())
    SymlinkPaths.target(root, value)
  }

  def distinctSymlinkEnds(
      normalizedLink: Path,
      normalizedTarget: Path,
      path: String
  ): Vector[ValidationError] = SymlinkPaths.distinctEnds(normalizedLink, normalizedTarget) match
    case Left(message) => Vector(ValidationError(path, s"symlink path $message"))
    case Right(())     => Vector.empty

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
