package binstaller.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import scala.collection.immutable.VectorMap
import scala.collection.mutable

private[core] enum ArchiveEntryKind:
  case File, Directory

private[core] final case class ArchiveExtractionLimits(
    maxExtractedBytes: Long,
    maxInflatedBytes: Long,
    maxEntries: Int,
    timeBudgetMillis: Long
)

private[core] object ArchivePathSyntax:

  def normalize(value: String): Either[String, String] =
    // Archive names are treated as POSIX-like relative paths independent of host OS. The shared
    // syntax rules reject empties, controls, backslashes, drive prefixes, and traversal; POSIX
    // absolute roots are rejected purely on the string without calling host-OS Path.of.
    if value == "." || value == "./" then Right(".")
    else
      PathSyntaxRules.validate(value).left.map(archivePathViolation(_, value)).flatMap: _ =>
        if value.startsWith("/") then Left(s"archive path is absolute: $value")
        else if isAlreadyNormalized(value) then Right(value)
        else
          val normalized = value.split('/').toVector
            .filterNot(segment => segment.isEmpty || segment == ".")
          if normalized.isEmpty then Right(".")
          else Right(normalized.mkString("/"))

  def resolveInside(root: Path, relative: String): Either[String, Path] =
    val clean = if relative.isEmpty then "." else relative
    validateRelativeTarget(clean).flatMap: _ =>
      SafePaths.resolveInside(root, clean, allowCurrentDirectory = true)

  /**
   * Whether `value` is already a canonical relative POSIX path (no leading/trailing slash, no empty
   * `//` segments, and no `.` segments).
   */
  private[core] def isAlreadyNormalized(value: String): Boolean =
    val len = value.length
    if len == 0 || value.charAt(0) == '/' || value.charAt(len - 1) == '/' then false
    else
      var start = 0
      var clean = true
      while start < len && clean do
        var end = value.indexOf('/', start)
        if end < 0 then end = len
        val segLen = end - start
        if segLen == 0 || (segLen == 1 && value.charAt(start) == '.') then clean = false
        start = end + 1
      clean

  private def validateRelativeTarget(value: String): Either[String, Unit] =
    if value == "." then Right(())
    else normalize(value).map(_ => ())

  private def archivePathViolation(violation: PathSyntaxRules.Violation, value: String): String =
    violation match
      case PathSyntaxRules.Violation.Empty             => "archive path must not be empty"
      case PathSyntaxRules.Violation.ControlCharacters =>
        s"archive path contains control character: $value"
      case PathSyntaxRules.Violation.Backslashes       => s"archive path contains backslash: $value"
      case PathSyntaxRules.Violation.DrivePrefixed     => s"archive path is drive-prefixed: $value"
      case PathSyntaxRules.Violation.TraversalSegments =>
        s"archive path escapes staging directory: $value"

private[core] final case class ArchiveDirPrefix(
    source: String,
    targetRoot: Path,
    origin: String
):
  // Member names are normalized without "." segments, so none starts with "./". The archive root
  // therefore covers every member through the empty prefix.
  val prefix: String = if source == "." then "" else s"$source/"

private[core] final case class ArchiveFileTarget(target: Path, origin: String)

private[core] final case class ArchiveCopyPlan(
    files: VectorMap[String, ArchiveFileTarget],
    directoryPrefixes: Vector[ArchiveDirPrefix]
)

private[core] object ArchiveCopyPlan:

  def build(archive: ResolvedArchive, stagingDir: Path): Either[String, ArchiveCopyPlan] =
    for
      files <- collectEither(archive.files.map: mapping =>
        for
          source <- ArchivePathSyntax.normalize(mapping.from)
          target <- ArchivePathSyntax.resolveInside(stagingDir, mapping.to)
        yield source -> ArchiveFileTarget(target, mapping.from))
      directories <- collectEither(archive.directories.map: mapping =>
        for
          source     <- ArchivePathSyntax.normalize(mapping.from)
          targetRoot <- ArchivePathSyntax.resolveInside(stagingDir, mapping.to)
        yield ArchiveDirPrefix(source, targetRoot, mapping.from))
      _ <- rejectDuplicateSources(files.map(_._1) ++ directories.map(_.source))
    yield ArchiveCopyPlan(VectorMap.from(files), directories)

  private def rejectDuplicateSources(sources: Vector[String]): Either[String, Unit] =
    val seen = mutable.HashSet.empty[String]
    sources.find(source => !seen.add(source)) match
      case Some(source) => Left(s"duplicate archive source: $source")
      case None         => Right(())

  private def collectEither[A](values: Vector[Either[String, A]]): Either[String, Vector[A]] =
    val builder = Vector.newBuilder[A]
    var failure = Option.empty[String]
    val iter    = values.iterator
    while iter.hasNext && failure.isEmpty do
      iter.next() match
        case Right(value)  => val _ = builder += value
        case Left(message) => failure = Some(message)
    failure.toLeft(builder.result())

private[core] final class ExtractionRun(
    plan: ArchiveCopyPlan,
    stagingDir: Path,
    limits: ArchiveExtractionLimits
):
  val budget: ExtractedByteBudget = ExtractedByteBudget(limits)
  val copyBuffer: Array[Byte]     = Array.ofDim[Byte](ArchiveExtractor.copyBufferBytes)

  private val normalizedStagingDir: Path = stagingDir.toAbsolutePath.normalize()

  private val deadlineNanos: Long = System.nanoTime() +
    TimeUnit.MILLISECONDS.toNanos(limits.timeBudgetMillis)

  private val seenSources        = mutable.HashSet.empty[String]
  private val usedTargets        = mutable.HashSet.empty[Path]
  private val matchedFiles       = mutable.HashSet.empty[String]
  private val matchedDirectories = mutable.HashSet.empty[String]
  private val createdParents     = mutable.HashSet.empty[Path]
  private var entryCount         = 0

  def beginEntry(): Unit =
    entryCount += 1
    if entryCount > limits.maxEntries then
      throw IllegalArgumentException("archive exceeds max entry count")
    checkDeadline()

  // nanoTime rather than currentTimeMillis: the budget measures elapsed work and must not move
  // with wall-clock adjustments. Subtraction is overflow-safe across a nanoTime wrap.
  def checkDeadline(): Unit = if System.nanoTime() - deadlineNanos > 0L then
    throw IllegalArgumentException("archive extraction exceeded time budget")

  def register(name: String): Unit = if !seenSources.add(name) then
    throw IllegalArgumentException(s"duplicate archive member: $name")

  def ensureParent(target: Path): Unit = Option(target.getParent).foreach: parent =>
    if !createdParents.contains(parent) then
      val _ = Files.createDirectories(parent)
      val _ = createdParents.add(parent)

  def targetsFor(name: String): Vector[Path] =
    val fileTarget = plan.files.get(name) match
      case Some(entry) =>
        val _ = matchedFiles.add(name)
        Vector(entry.target)
      case None => Vector.empty
    val directoryTargets = plan.directoryPrefixes.flatMap: prefix =>
      if name.startsWith(prefix.prefix) then
        val _        = matchedDirectories.add(prefix.prefix)
        val relative = name.stripPrefix(prefix.prefix)
        // `name` has already passed ArchivePathSyntax.normalize (POSIX relative, no traversal or
        // control chars) and `prefix.targetRoot` passed resolveInside(stagingDir, mapping.to).
        val target =
          if relative.isEmpty || relative == "." then prefix.targetRoot
          else
            val resolved = prefix.targetRoot.resolve(relative).normalize()
            if resolved.startsWith(prefix.targetRoot) &&
              resolved.startsWith(normalizedStagingDir)
            then resolved
            else throw IllegalArgumentException(s"archive path escapes staging directory: $name")
        Vector(target)
      else Vector.empty
    val targets = fileTarget ++ directoryTargets
    targets.foreach: target =>
      if !usedTargets.add(target) then
        throw IllegalArgumentException(s"multiple archive members map to $target")
    targets

  def finish(): Unit =
    plan.files.foreach: (source, entry) =>
      if !matchedFiles.contains(source) then
        throw IllegalArgumentException(s"archive member not found: ${entry.origin}")
    plan.directoryPrefixes.foreach: prefix =>
      if !matchedDirectories.contains(prefix.prefix) then
        throw IllegalArgumentException(s"archive directory not found: ${prefix.origin}")

private[core] final class ExtractedByteBudget private (val limits: ArchiveExtractionLimits):
  private var extracted = 0L
  private var inflated  = 0L

  /** Charge bytes that are inflated AND written to disk (a copied member). */
  def extract(bytes: Long): Unit =
    inflate(bytes)
    extracted = plus(extracted, bytes)
    validateExtractedSize(extracted, limits.maxExtractedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  /** Charge bytes written by a disk-to-disk copy without charging inflation a second time. */
  def writeCopy(bytes: Long): Unit =
    extracted = plus(extracted, bytes)
    validateExtractedSize(extracted, limits.maxExtractedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  /** Charge bytes that are inflated but not written (a skipped, drained, or metadata member). */
  def inflate(bytes: Long): Unit =
    inflated = plus(inflated, bytes)
    validateInflatedSize(inflated, limits.maxInflatedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  def checkDeclaredInflated(bytes: Long): Unit =
    validateInflatedSize(bytes, limits.maxInflatedBytes).left.foreach: message =>
      throw IllegalArgumentException(message)

  private def plus(current: Long, bytes: Long): Long =
    if bytes < 0L || current > Long.MaxValue - bytes then -1L else current + bytes

  private def validateExtractedSize(bytes: Long, limit: Long): Either[String, Unit] =
    if bytes >= 0 && bytes <= limit then Right(())
    else Left(s"archive exceeds extracted byte limit of $limit bytes")

  private def validateInflatedSize(bytes: Long, limit: Long): Either[String, Unit] =
    if bytes >= 0 && bytes <= limit then Right(())
    else Left(s"archive exceeds inflated byte limit of $limit bytes")

private[core] object ExtractedByteBudget:

  def apply(limits: ArchiveExtractionLimits): ExtractedByteBudget = new ExtractedByteBudget(limits)
