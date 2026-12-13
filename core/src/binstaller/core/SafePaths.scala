package binstaller.core

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import scala.collection.mutable
import scala.util.Try

/** Audited filesystem primitives shared by every staging, archive, and symlink boundary. */
private[core] object SafePaths:

  def resolveInside(
      root: Path,
      relative: String,
      allowCurrentDirectory: Boolean = false
  ): Either[String, Path] =
    resolveInsideNormalized(root.toAbsolutePath.normalize(), relative, allowCurrentDirectory)

  def resolveInsideNormalized(
      normalizedRoot: Path,
      relative: String,
      allowCurrentDirectory: Boolean = false
  ): Either[String, Path] =
    RelativeInstallPath.fromString(relative, allowCurrentDirectory).flatMap: validated =>
      val resolved = normalizedRoot.resolve(validated.path).normalize()
      if resolved.startsWith(normalizedRoot) then Right(resolved)
      else Left(s"path escapes root: $relative")

  /**
   * Whether any path segment between `root` (exclusive) and `resolved` (inclusive) is a symlink.
   */
  def hasSymlinkSegment(root: Path, resolved: Path): Boolean =
    hasSymlinkSegmentWith(root, resolved, Files.isSymbolicLink)

  /**
   * Whether any path segment between `root` (exclusive) and `resolved` (inclusive) satisfies
   * `isSymlink`.
   */
  def hasSymlinkSegmentWith(
      root: Path,
      resolved: Path,
      isSymlink: Path => Boolean
  ): Boolean =
    val normalizedRoot     = root.toAbsolutePath.normalize()
    val normalizedResolved = resolved.toAbsolutePath.normalize()
    if !normalizedResolved.startsWith(normalizedRoot) then true
    else if normalizedResolved == normalizedRoot then false
    else
      val relative = normalizedRoot.relativize(normalizedResolved)
      var current  = normalizedRoot
      val segments = relative.iterator()
      var found    = false
      while segments.hasNext && !found do
        val segment = segments.next()
        if segment.toString.nonEmpty then
          current = current.resolve(segment)
          if isSymlink(current) then found = true
      found

  /**
   * Whether any intermediate directory strictly between `appsRoot` and `installRoot` satisfies
   * `isSymbolicLink`.
   *
   * Allows `appsRoot` itself to be a symlink and leaves leaf-symlink checks on `installRoot` to the
   * caller.
   */
  private[core] def hasIntermediateSymlinkUnder(
      appsRoot: Path,
      installRoot: Path,
      isSymbolicLink: Path => Boolean
  ): Boolean =
    val normalizedApps    = appsRoot.toAbsolutePath.normalize()
    val normalizedInstall = installRoot.toAbsolutePath.normalize()
    normalizedInstall != normalizedApps &&
    normalizedInstall.startsWith(normalizedApps) &&
    Option(normalizedInstall.getParent).exists: parent =>
      parent != normalizedApps &&
        hasSymlinkSegmentWith(normalizedApps, parent, isSymbolicLink)

  /**
   * Whether any parent directory strictly between `normalizedRoot` and already-normalized
   * `normalizedResolved` is a symbolic link, memoizing verified non-symlink parents.
   *
   * Callers that immediately probe the leaf with `LinkOption.NOFOLLOW_LINKS` (such as
   * `Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)`) can use this to avoid a redundant
   * second `lstat` on the leaf itself.
   */
  def hasSymlinkParent(
      normalizedRoot: Path,
      normalizedResolved: Path,
      verifiedNonSymlinkDirs: mutable.HashSet[Path]
  ): Boolean =
    if !normalizedResolved.startsWith(normalizedRoot) then true
    else if normalizedResolved == normalizedRoot then false
    else
      val parent = normalizedResolved.getParent
      if parent == null || parent == normalizedRoot || verifiedNonSymlinkDirs.contains(parent) then
        false
      else scanUnverifiedParents(parent, normalizedRoot, verifiedNonSymlinkDirs)

  private def scanUnverifiedParents(
      firstParent: Path,
      normalizedRoot: Path,
      verifiedNonSymlinkDirs: mutable.HashSet[Path]
  ): Boolean =
    val pending = Vector.newBuilder[Path]
    var parent  = firstParent
    var found   = false
    while !found && isUnverifiedStrictDescendant(parent, normalizedRoot, verifiedNonSymlinkDirs) do
      if Files.isSymbolicLink(parent) then found = true
      else
        val _ = pending += parent
        parent = parent.getParent
    if found then true
    else
      verifiedNonSymlinkDirs ++= pending.result()
      false

  private def isUnverifiedStrictDescendant(
      candidate: Path,
      normalizedRoot: Path,
      verifiedNonSymlinkDirs: mutable.HashSet[Path]
  ): Boolean = candidate != null &&
    candidate != normalizedRoot &&
    candidate.startsWith(normalizedRoot) &&
    !verifiedNonSymlinkDirs.contains(candidate)

  /** Parent directory of `path`, or the normalized current working directory when it has none. */
  def parentOrCwd(path: Path): Path =
    Option(path.getParent).getOrElse(Path.of("").toAbsolutePath.normalize())

  /** `path` followed by each parent directory up to its root. */
  def ancestors(path: Path): Iterator[Path] =
    Iterator.iterate(path)(_.getParent).takeWhile(_ != null)

  /** Strict parent directories of `path`, excluding `path` itself. */
  def strictAncestors(path: Path): Iterator[Path] =
    Option(path.getParent).iterator.flatMap(ancestors)

  /**
   * Move `source` onto `target` atomically where supported, falling back to a plain replacing move
   * when the filesystem raises `AtomicMoveNotSupportedException`.
   */
  def moveReplacing(source: Path, target: Path): Path =
    try
      Files.move(
        source,
        target,
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING
      )
    catch
      case _: AtomicMoveNotSupportedException =>
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)

  /**
   * Best-effort recursive delete without following symlinks; returns paths that could not be
   * removed.
   *
   * Uses `Files.walkFileTree` so an unreadable subdirectory does not abort cleanup of readable
   * siblings, and checks `LinkOption.NOFOLLOW_LINKS` so dangling symlinks are deleted rather than
   * skipped.
   */
  def deleteRecursively(path: Path): Vector[Path] =
    if !Files.exists(path, LinkOption.NOFOLLOW_LINKS) then Vector.empty
    else
      val residue = Vector.newBuilder[Path]
      val visitor = new SimpleFileVisitor[Path]:
        private def deleteOrRecord(target: Path): FileVisitResult =
          if Try(Files.deleteIfExists(target)).isFailure then
            val _ = residue += target
          FileVisitResult.CONTINUE

        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          deleteOrRecord(file)

        override def visitFileFailed(file: Path, exc: IOException): FileVisitResult =
          deleteOrRecord(file)

        override def postVisitDirectory(dir: Path, exc: IOException): FileVisitResult =
          deleteOrRecord(dir)

      val walk      = Try(Files.walkFileTree(path, visitor))
      val collected = residue.result()
      if walk.isFailure && collected.isEmpty then Vector(path)
      else collected

private[core] object ShellRendering:
  def quote(value: String): String = s"'${value.replace("'", "'\"'\"'")}'"
