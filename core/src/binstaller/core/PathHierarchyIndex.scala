package binstaller.core

import java.nio.file.Path
import scala.collection.mutable

/**
 * Mutable hierarchy tracker for detecting exact and ancestor/descendant collisions across
 * normalized paths in O(depth) per lookup and insertion.
 */
private[core] final class DisjointPathTracker[A]:
  private val byPath          = mutable.HashMap.empty[Path, A]
  private val strictAncestors = mutable.HashMap.empty[Path, mutable.LinkedHashSet[A]]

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
      val _ = strictAncestors.getOrElseUpdate(ancestor, mutable.LinkedHashSet.empty) += owner

/** An owner recorded in a [[PathOwnerIndex]] together with its stable reporting order. */
private[core] final case class OrderedPathOwner[+A](owner: A, order: Int)

/** Direction of a hierarchy overlap reported by [[PathOwnerIndex.orderedOverlaps]]. */
private[core] enum PathOverlapKind:
  case AtOrAbove, StrictlyBelow

/** An overlapping owner match returned in reporting order by [[PathOwnerIndex.orderedOverlaps]]. */
private[core] final case class PathOverlap[+A](kind: PathOverlapKind, owner: A)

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

  /** Owners whose recorded path equals or encloses `path`, sorted by reporting order. */
  def orderedOwnersAtOrAbove(path: Path): Vector[A] = orderedOwnersAtOrAbove(path)(_ => true)

  /**
   * Owners matching `predicate` whose recorded path equals or encloses `path`, sorted by reporting
   * order.
   */
  def orderedOwnersAtOrAbove(path: Path)(predicate: A => Boolean): Vector[A] = ownersAtOrAbove(path)
    .filter(matched => predicate(matched.owner))
    .toVector
    .sortBy(_.order)
    .map(_.owner)

  /**
   * All overlapping owners (equal, enclosing, or strictly nested) for `path`, sorted by reporting
   * order.
   */
  def orderedOverlaps(path: Path): Vector[PathOverlap[A]] = orderedOverlaps(path)(_ => true)

  /**
   * All overlapping owners matching `predicate` (equal, enclosing, or strictly nested) for `path`,
   * sorted by reporting order.
   */
  def orderedOverlaps(path: Path)(predicate: A => Boolean): Vector[PathOverlap[A]] =
    val atOrAbove =
      PathOwnerIndex.taggedOverlaps(ownersAtOrAbove(path), PathOverlapKind.AtOrAbove, predicate)
    val strictlyBelow = PathOwnerIndex.taggedOverlaps(
      ownersStrictlyBelow(path),
      PathOverlapKind.StrictlyBelow,
      predicate
    )
    (atOrAbove ++ strictlyBelow).toVector.sortBy(_.order).map(_.overlap)

private[core] object PathOwnerIndex:

  private final case class OrderedOverlap[+A](order: Int, overlap: PathOverlap[A])

  private def taggedOverlaps[A](
      entries: Iterator[OrderedPathOwner[A]],
      kind: PathOverlapKind,
      predicate: A => Boolean
  ): Iterator[OrderedOverlap[A]] = entries.collect:
    case matched if predicate(matched.owner) =>
      OrderedOverlap(matched.order, PathOverlap(kind, matched.owner))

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
