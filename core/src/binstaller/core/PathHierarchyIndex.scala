package binstaller.core

import java.nio.file.Path
import scala.collection.mutable

/**
 * Mutable hierarchy tracker for detecting exact and ancestor/descendant collisions across
 * normalized paths in O(depth) per lookup and insertion.
 */
private[core] final class DisjointPathTracker[A]:
  private val byPath          = mutable.HashMap.empty[Path, A]
  private val strictAncestors = mutable.HashMap.empty[Path, mutable.ArrayBuffer[A]]

  def exactOwner(path: Path): Option[A] = byPath.get(path)

  def exactOwnerWhere(path: Path)(predicate: A => Boolean): Option[A] =
    byPath.get(path).filter(predicate)

  /** First recorded owner whose path is a strict ancestor of `path`. */
  def enclosingOwner(path: Path): Option[A] =
    SafePaths.strictAncestors(path).collectFirst(Function.unlift(byPath.get))

  /**
   * First recorded owner whose path is either a strict ancestor or a strict descendant of `path`.
   */
  def nestedConflictOwner(path: Path): Option[A] =
    enclosingOwner(path).orElse(strictAncestors.get(path).flatMap(_.headOption))

  /**
   * First recorded owner matching `predicate` whose path is either a strict ancestor or a strict
   * descendant of `path`.
   */
  def nestedConflictOwnerWhere(path: Path)(predicate: A => Boolean): Option[A] = SafePaths
    .strictAncestors(path)
    .flatMap(byPath.get)
    .find(predicate)
    .orElse(strictAncestors.get(path).flatMap(_.find(predicate)))

  /**
   * First recorded owner matching `predicate` whose path equals, encloses, or is nested under
   * `path`.
   */
  def conflictOwnerWhere(path: Path)(predicate: A => Boolean): Option[A] =
    exactOwnerWhere(path)(predicate).orElse(nestedConflictOwnerWhere(path)(predicate))

  /**
   * Record `path` and every strict ancestor under `owner`, preserving first-recorded owner order.
   */
  def record(path: Path, owner: A): Unit =
    val _ = byPath.getOrElseUpdate(path, owner)
    SafePaths.strictAncestors(path).foreach: ancestor =>
      val owners = strictAncestors.getOrElseUpdate(ancestor, mutable.ArrayBuffer.empty)
      if !owners.contains(owner) then
        val _ = owners += owner

/** An owner recorded in a [[PathOwnerIndex]] together with its stable reporting order. */
private[core] final case class OrderedPathOwner[+A](owner: A, order: Int)

/**
 * Immutable multi-owner path hierarchy index unifying exact/enclosing and strict-descendant lookups
 * with deterministic ordering across `InstallDirectoryValidator` and `SymlinkOwnershipValidator`.
 */
private[core] final class PathOwnerIndex[+A] private (
    byPath: Map[Path, Vector[OrderedPathOwner[A]]],
    underAncestor: Map[Path, Vector[OrderedPathOwner[A]]]
):

  def isEmpty: Boolean = byPath.isEmpty

  /** Owners whose recorded path equals or encloses `path`. */
  def ownersAtOrAbove(path: Path): Iterator[OrderedPathOwner[A]] =
    SafePaths.ancestors(path).flatMap(ancestor => byPath.getOrElse(ancestor, Vector.empty).iterator)

  /** Owners whose recorded path is strictly nested beneath `path`. */
  def ownersStrictlyBelow(path: Path): Iterator[OrderedPathOwner[A]] =
    underAncestor.getOrElse(path, Vector.empty).iterator

private[core] object PathOwnerIndex:

  def build[A](entries: IterableOnce[(Path, A, Int)]): PathOwnerIndex[A] =
    val byPath        = mutable.HashMap.empty[Path, mutable.ArrayBuffer[OrderedPathOwner[A]]]
    val underAncestor = mutable.HashMap.empty[Path, mutable.ArrayBuffer[OrderedPathOwner[A]]]
    entries.iterator.foreach: (path, owner, order) =>
      val indexed = OrderedPathOwner(owner, order)
      val _       = byPath.getOrElseUpdate(path, mutable.ArrayBuffer.empty) += indexed
      SafePaths.strictAncestors(path).foreach: ancestor =>
        val _ = underAncestor.getOrElseUpdate(ancestor, mutable.ArrayBuffer.empty) += indexed
    new PathOwnerIndex(
      byPath.view.mapValues(_.toVector).toMap,
      underAncestor.view.mapValues(_.toVector).toMap
    )

  def fromOrdered[A](entries: IterableOnce[(Path, A)]): PathOwnerIndex[A] = build(
    entries.iterator.zipWithIndex.map:
      case ((path, owner), order) => (path, owner, order)
  )
