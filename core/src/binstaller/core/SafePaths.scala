package binstaller.core

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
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
    RelativeInstallPath.fromString(relative, allowCurrentDirectory).flatMap: validated =>
      val normalizedRoot = root.toAbsolutePath.normalize()
      val resolved       = normalizedRoot.resolve(validated.path).normalize()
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
   * Like [[hasSymlinkSegment(root, resolved)]], memoizing verified non-symlink parent directories
   * across a batch of paths under the same already-normalized `normalizedRoot`.
   */
  def hasSymlinkSegment(
      normalizedRoot: Path,
      resolved: Path,
      verifiedNonSymlinkDirs: mutable.HashSet[Path]
  ): Boolean =
    val normalizedResolved = resolved.toAbsolutePath.normalize()
    if !normalizedResolved.startsWith(normalizedRoot) then true
    else if normalizedResolved == normalizedRoot then false
    else if Files.isSymbolicLink(normalizedResolved) then true
    else
      var parent  = normalizedResolved.getParent
      val pending = Vector.newBuilder[Path]
      var found   = false
      while parent != null && parent != normalizedRoot && parent.startsWith(normalizedRoot) &&
        !verifiedNonSymlinkDirs.contains(parent) && !found
      do
        if Files.isSymbolicLink(parent) then found = true
        else
          val _ = pending += parent
          parent = parent.getParent
      if found then true
      else
        verifiedNonSymlinkDirs ++= pending.result()
        false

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
        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          if Try(Files.deleteIfExists(file)).isFailure then
            val _ = residue += file
          FileVisitResult.CONTINUE

        override def visitFileFailed(file: Path, exc: IOException): FileVisitResult =
          if Try(Files.deleteIfExists(file)).isFailure then
            val _ = residue += file
          FileVisitResult.CONTINUE

        override def postVisitDirectory(dir: Path, exc: IOException): FileVisitResult =
          if Try(Files.deleteIfExists(dir)).isFailure then
            val _ = residue += dir
          FileVisitResult.CONTINUE

      val walk      = Try(Files.walkFileTree(path, visitor))
      val collected = residue.result()
      if walk.isFailure && collected.isEmpty then Vector(path)
      else collected

private[core] object ShellRendering:
  def quote(value: String): String = s"'${value.replace("'", "'\"'\"'")}'"
