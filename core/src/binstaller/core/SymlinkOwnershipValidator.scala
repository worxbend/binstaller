package binstaller.core

import binstaller.config.ToolName
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.collection.mutable
import scala.util.Try

/**
 * Plan-level symlink ownership validator.
 *
 * Enforces cross-tool boundaries that per-tool validation cannot observe:
 *   1. No active tool's symlink may equal, be an ancestor of, or resolve inside another active or
 *      bystander tool's `installDir`.
 *   2. No two active tools may declare duplicate or ancestor/descendant symlink destinations.
 */
private[core] object SymlinkOwnershipValidator:

  def validate(
      indexedTools: Vector[(ResolvedTool, Int)],
      bystanderRawDirs: Vector[(ToolName, String)]
  ): Vector[ValidationError] =
    val (installDirsByPath, installDirsUnderAncestor) =
      indexInstallDirs(indexedTools, bystanderRawDirs)
    val seenByPath          = mutable.HashMap.empty[Path, ToolName]
    val seenStrictAncestors = mutable.HashMap.empty[Path, ToolName]
    val errors              = Vector.newBuilder[ValidationError]

    indexedTools.foreach: (tool, toolIndex) =>
      val resolvedLinks = resolveToolSymlinks(tool)
      resolvedLinks.foreach: (symlinkIndex, symlink, normalizedLink) =>
        val errorPath = s"spec.plan[$toolIndex].spec.symlinks[$symlinkIndex].path"
        val _         = errors ++= installDirConflictErrors(
          tool.name,
          symlink.path,
          normalizedLink,
          errorPath,
          installDirsByPath,
          installDirsUnderAncestor
        )
        crossToolSymlinkConflict(
          tool.name,
          normalizedLink,
          seenByPath,
          seenStrictAncestors
        ).foreach: owner =>
          val _ = errors += ValidationError(
            errorPath,
            s"symlink path '${symlink.path}' collides with symlink from tool '${owner.value}'"
          )
      // Record this tool's symlinks only after checking all of them so intra-tool conflicts are
      // never reported twice (ToolSpecResolver already checks intra-tool duplicates and nesting).
      resolvedLinks.foreach: (_, _, normalizedLink) =>
        val _ = seenByPath.getOrElseUpdate(normalizedLink, tool.name)
        strictAncestors(normalizedLink).foreach: ancestor =>
          val _ = seenStrictAncestors.getOrElseUpdate(ancestor, tool.name)

    errors.result()

  private def resolveToolSymlinks(
      tool: ResolvedTool
  ): Vector[(Int, ResolvedSymlink, Path)] =
    Try(Path.of(tool.installDir).toAbsolutePath.normalize()).toOption match
      case None              => Vector.empty
      case Some(installRoot) => tool.symlinks.zipWithIndex.flatMap: (symlink, symlinkIndex) =>
          SymlinkPaths
            .linkPath(installRoot, symlink.path, symlink.privilege)
            .toOption
            .map(link => (symlinkIndex, symlink, link.toAbsolutePath.normalize()))

  private def indexInstallDirs(
      indexedTools: Vector[(ResolvedTool, Int)],
      bystanderRawDirs: Vector[(ToolName, String)]
  ): (Map[Path, Vector[(ToolName, Int)]], Map[Path, Vector[(ToolName, Int)]]) =
    val byPath        = mutable.HashMap.empty[Path, mutable.ArrayBuffer[(ToolName, Int)]]
    val underAncestor = mutable.HashMap.empty[Path, mutable.ArrayBuffer[(ToolName, Int)]]
    var order         = 0

    def register(name: ToolName, rawInstallDir: String): Unit =
      Try(Path.of(rawInstallDir).toAbsolutePath.normalize()).toOption.foreach: dir =>
        val currentOrder = order
        order += 1
        val _ = byPath.getOrElseUpdate(dir, mutable.ArrayBuffer.empty) += (name -> currentOrder)
        strictAncestors(dir).foreach: ancestor =>
          val _ = underAncestor.getOrElseUpdate(ancestor, mutable.ArrayBuffer.empty) +=
            (name -> currentOrder)

    indexedTools.foreach: (tool, _) =>
      register(tool.name, tool.installDir)
    bystanderRawDirs.foreach: (name, rawDir) =>
      register(name, rawDir)

    (
      byPath.view.mapValues(_.toVector).toMap,
      underAncestor.view.mapValues(_.toVector).toMap
    )

  private def installDirConflictErrors(
      ownerName: ToolName,
      rawSymlinkPath: String,
      normalizedLink: Path,
      errorPath: String,
      installDirsByPath: Map[Path, Vector[(ToolName, Int)]],
      installDirsUnderAncestor: Map[Path, Vector[(ToolName, Int)]]
  ): Vector[ValidationError] =
    val insideMatches = ancestors(normalizedLink)
      .flatMap(ancestor => installDirsByPath.getOrElse(ancestor, Vector.empty).iterator)
      .filter(_._1 != ownerName)
      .map: (otherName, order) =>
        order ->
          s"symlink path '$rawSymlinkPath' must not target tool '${otherName.value}' installDir"
    val ancestorMatches = installDirsUnderAncestor
      .getOrElse(normalizedLink, Vector.empty)
      .iterator
      .filter(_._1 != ownerName)
      .map: (otherName, order) =>
        order ->
          s"symlink path '$rawSymlinkPath' must not collide with ancestor of tool '${otherName.value}' installDir"
    (insideMatches ++ ancestorMatches)
      .toVector
      .sortBy(_._1)
      .map((_, message) => ValidationError(errorPath, message))

  private def crossToolSymlinkConflict(
      ownerName: ToolName,
      normalizedLink: Path,
      seenByPath: mutable.HashMap[Path, ToolName],
      seenStrictAncestors: mutable.HashMap[Path, ToolName]
  ): Option[ToolName] = seenByPath
    .get(normalizedLink)
    .filter(_ != ownerName)
    .orElse:
      strictAncestors(normalizedLink)
        .collectFirst(Function.unlift(seenByPath.get))
        .filter(_ != ownerName)
    .orElse:
      seenStrictAncestors.get(normalizedLink).filter(_ != ownerName)

  private def ancestors(path: Path): Iterator[Path] =
    Iterator.iterate(path)(_.getParent).takeWhile(_ != null)

  private def strictAncestors(path: Path): Iterator[Path] =
    Option(path.getParent).iterator.flatMap(ancestors)
