package binstaller.core

import binstaller.config.SymlinkSpec
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.util.Try

/**
 * Resolves and validates one tool's declared symlinks, rejecting duplicate destinations,
 * ancestor/descendant symlink nesting, self-looping targets, and collisions with declared install
 * tree targets.
 */
private[core] final class ToolSymlinkResolver(
    specPath: String,
    template: TemplateContext,
    installDir: String,
    targets: InstallTargetPaths
):
  private val installRoot         = Try(Path.of(installDir).toAbsolutePath.normalize()).toOption
  private lazy val collisionIndex = installRoot.map(SymlinkPaths.collisionIndex(_, targets))
  private val seenLinks           = DisjointPathTracker[String]()

  def resolveAll(symlinks: Vector[SymlinkSpec]): ResolvedValue[Vector[ResolvedSymlink]] =
    val resolved = symlinks.zipWithIndex.map: (symlink, index) =>
      resolveOne(symlink, index)
    ResolvedValue.sequence(resolved)

  private def resolveOne(symlink: SymlinkSpec, index: Int): ResolvedValue[ResolvedSymlink] =
    val acc        = ResolvedValue.Accumulator()
    val pathPath   = s"$specPath.symlinks[$index].path"
    val targetPath = s"$specPath.symlinks[$index].target"

    val interpolatedPath = template.resolve(symlink.path, pathPath)
    val linkResult       = validateLinkPath(interpolatedPath, pathPath, symlink)
    linkResult.left.foreach(acc.recordErrors)

    val interpolatedTarget = template.resolve(symlink.target, targetPath)
    val targetResult       = validateTargetPath(interpolatedTarget, targetPath)
    targetResult.left.foreach(acc.recordErrors)

    val resolvedSymlink =
      ResolvedSymlink(interpolatedPath.value, interpolatedTarget.value, symlink.privilege)
    linkResult.foreach: normalizedLink =>
      acc.recordErrors(checkAndRecordLinkPath(normalizedLink, resolvedSymlink.path, pathPath))
      acc.recordErrors(targetAndInstallCollisions(normalizedLink, targetResult, pathPath))
    acc.result(resolvedSymlink)

  private def validateLinkPath(
      interpolatedPath: ResolvedValue[String],
      pathPath: String,
      symlink: SymlinkSpec
  ): Either[Vector[ValidationError], Path] =
    if interpolatedPath.errors.nonEmpty then Left(interpolatedPath.errors)
    else
      ResolvedPathValidator.validateAndResolveSymlinkPath(
        interpolatedPath.value,
        pathPath,
        installRoot,
        installDir,
        symlink.privilege
      )

  private def validateTargetPath(
      interpolatedTarget: ResolvedValue[String],
      targetPath: String
  ): Either[Vector[ValidationError], Path] =
    if interpolatedTarget.errors.nonEmpty then Left(interpolatedTarget.errors)
    else
      ResolvedPathValidator.validateAndResolveSymlinkTarget(
        interpolatedTarget.value,
        targetPath,
        installRoot,
        installDir
      )

  private def checkAndRecordLinkPath(
      normalizedLink: Path,
      rawLinkPath: String,
      pathPath: String
  ): Vector[ValidationError] =
    if seenLinks.exactOwner(normalizedLink).isDefined then
      Vector(ValidationError(pathPath, s"duplicate symlink path '$rawLinkPath'"))
    else
      val nested = seenLinks.nestedConflictOwner(normalizedLink).toVector.map: existingRaw =>
        ValidationError(
          pathPath,
          s"symlink path '$rawLinkPath' must not collide with symlink path '$existingRaw'"
        )
      seenLinks.record(normalizedLink, rawLinkPath)
      nested

  private def targetAndInstallCollisions(
      normalizedLink: Path,
      targetResult: Either[Vector[ValidationError], Path],
      pathPath: String
  ): Vector[ValidationError] =
    // Comparing the ends means anything only once each end resolved on its own.
    val distinctErrors = targetResult.fold(
      _ => Vector.empty,
      normalizedTarget =>
        ResolvedPathValidator.distinctSymlinkEnds(normalizedLink, normalizedTarget, pathPath)
    )
    if distinctErrors.nonEmpty then distinctErrors
    else
      collisionIndex
        .flatMap(_.installCollision(normalizedLink))
        .map(ValidationError(pathPath, _))
        .toVector
