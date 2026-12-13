package binstaller.core

import binstaller.config.BinaryToolSpec
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.collection.mutable

private[core] final case class ResolvedArchiveMapping(
    index: Int,
    from: ResolvedValue[String],
    to: ResolvedValue[String]
):
  def mapping: ResolvedExtractMapping = ResolvedExtractMapping(from.value, to.value)
  def errors: Vector[ValidationError] = from.errors ++ to.errors

private[core] final case class ResolvedArchiveOutcome(
    archive: ResolvedArchive,
    fileMappings: Vector[ResolvedArchiveMapping],
    directoryMappings: Vector[ResolvedArchiveMapping]
)

/**
 * Pure intra-tool install layout validator checking duplicate archive sources, colliding archive
 * targets, duplicate or nested executables, createDirectories/file conflicts, and direct-binary
 * executable count.
 */
private[core] object ToolInstallLayoutValidator:

  private final case class ValidatedRelativeEntry(path: Path, raw: String, errorPath: String)

  // A direct-binary tool (no archive) stages the single downloaded file at exactly one executable
  // path, so any other count can never install: catch it at plan time with clear guidance instead
  // of the misleading "missing executable" failure the install pass would otherwise emit.
  def directBinaryExecutableErrors(
      spec: BinaryToolSpec,
      specPath: String
  ): Vector[ValidationError] =
    if spec.download.archive.isDefined || spec.executables.size == 1 then Vector.empty
    else
      Vector(ValidationError(
        s"$specPath.executables",
        s"a direct binary tool without an archive must declare exactly one executable " +
          s"(got ${spec.executables.size}); use symlinks to expose it under additional names"
      ))

  def validateInstallLayout(
      specPath: String,
      resolvedCreateDirs: Vector[ResolvedValue[String]],
      archiveOutcome: Option[ResolvedArchiveOutcome],
      resolvedExecs: Vector[ResolvedValue[ResolvedExecutable]]
  ): Vector[ValidationError] =
    val sourceErrors  = archiveOutcome.toVector.flatMap(duplicateArchiveSourceErrors(specPath, _))
    val declaredFiles = DisjointPathTracker[String]()
    val archiveErrors = checkArchiveFileTargets(specPath, archiveOutcome, declaredFiles)
    val execErrors    = checkExecutableFileNesting(specPath, resolvedExecs, declaredFiles)
    val archiveDirErrors =
      checkArchiveDirectoryTargetsAgainstFiles(specPath, archiveOutcome, declaredFiles)
    val dirErrors = checkCreateDirectoriesAgainstFiles(
      specPath,
      resolvedCreateDirs,
      declaredFiles
    )
    sourceErrors ++ archiveErrors ++ execErrors ++ archiveDirErrors ++ dirErrors

  private def duplicateArchiveSourceErrors(
      specPath: String,
      outcome: ResolvedArchiveOutcome
  ): Vector[ValidationError] =
    val seenSources = mutable.HashSet.empty[String]
    val errors      = Vector.newBuilder[ValidationError]
    val filesBase   = s"$specPath.download.archive.extract.files"
    val dirsBase    = s"$specPath.download.archive.extract.directories"
    val candidates  = outcome.fileMappings.map(m => (m, s"$filesBase[${m.index}].from")) ++
      outcome.directoryMappings.map(m => (m, s"$dirsBase[${m.index}].from"))
    candidates.foreach: (mapping, errorPath) =>
      if mapping.from.errors.isEmpty then
        ArchivePathSyntax.normalize(mapping.from.value).toOption.foreach: normalized =>
          if !seenSources.add(normalized) then
            val _ = errors += ValidationError(errorPath, s"duplicate archive source '$normalized'")
    errors.result()

  private def checkArchiveFileTargets(
      specPath: String,
      archiveOutcome: Option[ResolvedArchiveOutcome],
      declaredFiles: DisjointPathTracker[String]
  ): Vector[ValidationError] =
    val filesBase = s"$specPath.download.archive.extract.files"
    val entries   = archiveOutcome.toVector.flatMap(_.fileMappings).flatMap: mapping =>
      if mapping.to.errors.isEmpty then
        normalizedRelativeEntry(mapping.to.value, s"$filesBase[${mapping.index}].to")
      else None
    val errors = Vector.newBuilder[ValidationError]
    entries.foreach: entry =>
      if declaredFiles.exactOwner(entry.path).isDefined then
        val _ = errors +=
          ValidationError(entry.errorPath, s"duplicate archive target '${entry.raw}'")
      else
        declaredFiles.nestedConflictOwner(entry.path).foreach: existing =>
          val _ = errors += ValidationError(
            entry.errorPath,
            s"archive target '${entry.raw}' must not collide with archive target '$existing'"
          )
        declaredFiles.record(entry.path, entry.raw)
    errors.result()

  private def checkExecutableFileNesting(
      specPath: String,
      resolvedExecs: Vector[ResolvedValue[ResolvedExecutable]],
      declaredFiles: DisjointPathTracker[String]
  ): Vector[ValidationError] =
    val entries = resolvedExecs.zipWithIndex.flatMap: (item, index) =>
      if item.errors.isEmpty then
        normalizedRelativeEntry(item.value.path, s"$specPath.executables[$index].path")
      else None
    val seenExecutables = mutable.HashSet.empty[Path]
    val errors          = Vector.newBuilder[ValidationError]
    entries.foreach: entry =>
      if !seenExecutables.add(entry.path) then
        val _ = errors +=
          ValidationError(entry.errorPath, s"duplicate executable path '${entry.raw}'")
      else
        // Executables routinely name the same path as an archive file target; only strict
        // ancestor/descendant nesting between declared files is impossible on a filesystem.
        declaredFiles.nestedConflictOwner(entry.path).foreach: existing =>
          val _ = errors += ValidationError(
            entry.errorPath,
            s"executable path '${entry.raw}' must not collide with declared file '$existing'"
          )
        declaredFiles.record(entry.path, entry.raw)
    errors.result()

  private def checkArchiveDirectoryTargetsAgainstFiles(
      specPath: String,
      archiveOutcome: Option[ResolvedArchiveOutcome],
      declaredFiles: DisjointPathTracker[String]
  ): Vector[ValidationError] =
    val dirsBase = s"$specPath.download.archive.extract.directories"
    val entries  = archiveOutcome.toVector.flatMap(_.directoryMappings).flatMap: mapping =>
      if mapping.to.errors.isEmpty then
        normalizedRelativeEntry(mapping.to.value, s"$dirsBase[${mapping.index}].to")
      else None
    checkDirectoriesAgainstFiles(entries, "archive target", declaredFiles)

  private def checkCreateDirectoriesAgainstFiles(
      specPath: String,
      resolvedCreateDirs: Vector[ResolvedValue[String]],
      declaredFiles: DisjointPathTracker[String]
  ): Vector[ValidationError] =
    val entries = resolvedCreateDirs.zipWithIndex.flatMap: (item, index) =>
      if item.errors.isEmpty then
        normalizedRelativeEntry(item.value, s"$specPath.createDirectories[$index]")
      else None
    checkDirectoriesAgainstFiles(entries, "create directory path", declaredFiles)

  private def checkDirectoriesAgainstFiles(
      entries: Vector[ValidatedRelativeEntry],
      subjectLabel: String,
      declaredFiles: DisjointPathTracker[String]
  ): Vector[ValidationError] = entries.flatMap: entry =>
    declaredFiles.exactOwner(entry.path) match
      case Some(existing) => Vector(ValidationError(
          entry.errorPath,
          s"$subjectLabel '${entry.raw}' must not collide with declared file '$existing'"
        ))
      case None => declaredFiles.enclosingOwner(entry.path).toVector.map: existing =>
          ValidationError(
            entry.errorPath,
            s"$subjectLabel '${entry.raw}' must not be nested under declared file '$existing'"
          )

  private def normalizedRelativeEntry(
      raw: String,
      errorPath: String
  ): Option[ValidatedRelativeEntry] = RelativeInstallPath.fromString(raw).toOption.map: validated =>
    ValidatedRelativeEntry(validated.path, raw, errorPath)
