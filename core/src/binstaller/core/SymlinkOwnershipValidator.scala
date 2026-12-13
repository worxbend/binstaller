package binstaller.core

import binstaller.config.ToolName
import binstaller.config.ValidationError

import java.nio.file.Path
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

  private final case class IndexedSymlink(
      symlinkIndex: Int,
      symlink: ResolvedSymlink,
      normalizedLink: Path
  )

  private final case class OrderedMessage(order: Int, message: String)

  def validate(
      indexedTools: Vector[IndexedResolvedTool],
      bystanderRawDirs: Vector[BystanderInstallDir]
  ): Vector[ValidationError] =
    val installDirs  = indexInstallDirs(indexedTools, bystanderRawDirs)
    val seenSymlinks = DisjointPathTracker[ToolName]()
    val errors       = Vector.newBuilder[ValidationError]

    indexedTools.foreach: indexed =>
      val tool          = indexed.tool
      val resolvedLinks = resolveToolSymlinks(tool)
      resolvedLinks.foreach: link =>
        val errorPath =
          s"spec.plan[${indexed.manifestIndex}].spec.symlinks[${link.symlinkIndex}].path"
        val _ = errors ++= installDirConflictErrors(
          tool.name,
          link,
          errorPath,
          installDirs
        )
        seenSymlinks.conflictOwnerWhere(link.normalizedLink)(_ != tool.name).foreach: owner =>
          val _ = errors += ValidationError(
            errorPath,
            s"symlink path '${link.symlink.path}' collides with symlink from tool '${owner.value}'"
          )
      // Record this tool's symlinks only after checking all of them so intra-tool conflicts are
      // never reported twice (ToolSymlinkResolver already checks intra-tool duplicates and nesting).
      resolvedLinks.foreach: link =>
        seenSymlinks.record(link.normalizedLink, tool.name)

    errors.result()

  private def resolveToolSymlinks(tool: ResolvedTool): Vector[IndexedSymlink] =
    normalizedPath(tool.installDir) match
      case None              => Vector.empty
      case Some(installRoot) => tool.symlinks.zipWithIndex.flatMap: (symlink, symlinkIndex) =>
          SymlinkPaths
            .linkPath(installRoot, symlink.path, symlink.privilege)
            .toOption
            .map(link => IndexedSymlink(symlinkIndex, symlink, link.toAbsolutePath.normalize()))

  private def indexInstallDirs(
      indexedTools: Vector[IndexedResolvedTool],
      bystanderRawDirs: Vector[BystanderInstallDir]
  ): PathOwnerIndex[ToolName] =
    val activeDirs = indexedTools.flatMap: indexed =>
      normalizedPath(indexed.tool.installDir).map(_ -> indexed.tool.name)
    val bystanderDirs = bystanderRawDirs.flatMap: bystander =>
      normalizedPath(bystander.rawInstallDir).map(_ -> bystander.toolName)
    PathOwnerIndex.fromOrdered(activeDirs ++ bystanderDirs)

  private def installDirConflictErrors(
      ownerName: ToolName,
      link: IndexedSymlink,
      errorPath: String,
      installDirs: PathOwnerIndex[ToolName]
  ): Vector[ValidationError] =
    val rawSymlinkPath = link.symlink.path
    val insideMatches  = installDirs
      .ownersAtOrAbove(link.normalizedLink)
      .filter(_.owner != ownerName)
      .map: matched =>
        OrderedMessage(
          matched.order,
          s"symlink path '$rawSymlinkPath' must not target tool '${matched.owner.value}' installDir"
        )
    val ancestorMatches = installDirs
      .ownersStrictlyBelow(link.normalizedLink)
      .filter(_.owner != ownerName)
      .map: matched =>
        OrderedMessage(
          matched.order,
          s"symlink path '$rawSymlinkPath' must not collide with ancestor of tool '${matched.owner.value}' installDir"
        )
    (insideMatches ++ ancestorMatches)
      .toVector
      .sortBy(_.order)
      .map(matched => ValidationError(errorPath, matched.message))

  private def normalizedPath(raw: String): Option[Path] =
    Try(Path.of(raw).toAbsolutePath.normalize()).toOption
