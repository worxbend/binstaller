package binstaller.core

import binstaller.config.ArchiveSpec
import binstaller.config.BinaryToolSpec
import binstaller.config.ChecksumSource
import binstaller.config.ChecksumSpec
import binstaller.config.DownloadSpec
import binstaller.config.ExtractMapping
import binstaller.config.PlanEntry
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.collection.mutable

private[core] final class ToolSpecResolver(remoteResolver: RemoteArtifactResolver):

  private final case class ResolvedArchiveMapping(
      index: Int,
      from: ResolvedValue[String],
      to: ResolvedValue[String]
  ):
    def mapping: ResolvedExtractMapping = ResolvedExtractMapping(from.value, to.value)
    def errors: Vector[ValidationError] = from.errors ++ to.errors

  private final case class ResolvedArchiveOutcome(
      archive: ResolvedArchive,
      fileMappings: Vector[ResolvedArchiveMapping],
      directoryMappings: Vector[ResolvedArchiveMapping]
  )

  private final case class ResolvedDownloadOutcome(
      download: ResolvedDownload,
      archiveOutcome: Option[ResolvedArchiveOutcome]
  )

  private final case class ValidatedRelativeEntry(path: Path, raw: String, errorPath: String)

  def resolveTool(
      entry: PlanEntry,
      index: Int,
      baseVars: Map[String, String],
      versions: Map[String, ResolvedVersion]
  ): ResolvedValue[ResolvedTool] =
    val acc         = ResolvedValue.Accumulator()
    val spec        = entry.spec
    val version     = versions.getOrElse(spec.versionRef, ResolvedVersion.Concrete(""))
    val versionVars = concreteVersionVars(version)
    val baseCtx  = TemplateContext(baseVars ++ versionVars + ("tool" -> entry.name.value), version)
    val specPath = s"spec.plan[$index].spec"
    val installDir         = acc.record(baseCtx.resolve(spec.installDir, s"$specPath.installDir"))
    val localCtx           = baseCtx.withVar("installDir", installDir)
    val resolvedCreateDirs =
      resolveCreateDirectories(spec.createDirectories, s"$specPath.createDirectories", localCtx)
    val createDirectories = acc.record(ResolvedValue.sequence(resolvedCreateDirs))
    val downloadOutcome   = acc.record(resolveDownload(spec.download, specPath, localCtx))
    val download          = downloadOutcome.download
    val resolvedExecs     = resolveExecutables(spec, specPath, localCtx)
    val executables       = acc.record(ResolvedValue.sequence(resolvedExecs))
    acc.recordErrors(
      validateInstallLayout(
        specPath,
        resolvedCreateDirs,
        downloadOutcome.archiveOutcome,
        resolvedExecs
      )
    )
    val validExecPaths =
      resolvedExecs.collect { case item if item.errors.isEmpty => item.value.path }
    val installTargets = InstallTargetPaths.fromResolved(
      executablePaths = validExecPaths,
      archive = download.archive,
      createDirectories = createDirectories
    )
    val symlinks = acc.record(
      ToolSymlinkResolver(specPath, localCtx, installDir, installTargets).resolveAll(spec.symlinks)
    )
    acc.recordErrors(directBinaryExecutableErrors(spec, specPath))

    acc.result(
      ResolvedTool(
        name = entry.name,
        description = entry.description,
        version = version,
        installDir = installDir,
        createDirectories = createDirectories,
        download = download,
        executables = executables,
        symlinks = symlinks
      )
    )

  // A direct-binary tool (no archive) stages the single downloaded file at exactly one executable
  // path, so any other count can never install: catch it at plan time with clear guidance instead
  // of the misleading "missing executable" failure the install pass would otherwise emit.
  private def directBinaryExecutableErrors(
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

  private def concreteVersionVars(version: ResolvedVersion): Map[String, String] = version match
    case ResolvedVersion.Concrete(value, _) if value.nonEmpty => Map("version" -> value)
    case ResolvedVersion.Concrete(_, _) | ResolvedVersion.DynamicLatestUrl(_) => Map.empty

  private def resolveDownload(
      download: DownloadSpec,
      specPath: String,
      template: TemplateContext
  ): ResolvedValue[ResolvedDownloadOutcome] =
    val acc  = ResolvedValue.Accumulator()
    val path = s"$specPath.download"
    val url = acc.record(template.resolve(download.url, s"$path.url", PlanTemplates.httpsUrlErrors))
    val filenameResult = template.resolve(
      download.filename,
      s"$path.filename",
      ResolvedPathValidator.downloadFilename
    )
    val filename = acc.record(filenameResult)
    val checksum = acc.record(resolveChecksum(download.checksum, path, template, filenameResult))
    val archiveOutcome = acc.record(resolveArchive(download.archive, path, template))
    acc.result(ResolvedDownloadOutcome(
      ResolvedDownload(url, filename, checksum, archiveOutcome.map(_.archive)),
      archiveOutcome
    ))

  private def resolveChecksum(
      checksum: Option[ChecksumSpec],
      downloadPath: String,
      template: TemplateContext,
      resolvedFilename: ResolvedValue[String]
  ): ResolvedValue[Option[ResolvedChecksum]] = checksum match
    case None        => ResolvedValue.valid(None)
    case Some(value) => value.source match
        case ChecksumSource.Literal(literal) => ResolvedValue.valid(Some(ResolvedChecksum(
            value.algorithm,
            literal,
            ResolvedChecksumSource.Configured
          )))
        case ChecksumSource.Discovery(discovery) => remoteResolver.resolveDiscoveredChecksum(
            value,
            discovery,
            downloadPath,
            template,
            resolvedFilename
          )

  private def resolveArchive(
      archive: Option[ArchiveSpec],
      downloadPath: String,
      template: TemplateContext
  ): ResolvedValue[Option[ResolvedArchiveOutcome]] = archive match
    case None        => ResolvedValue.valid(None)
    case Some(value) =>
      val acc          = ResolvedValue.Accumulator()
      val fileMappings = resolveExtractMappings(
        value.extract.files,
        s"$downloadPath.archive.extract.files",
        template,
        ResolvedPathValidator.archiveFileSourcePath,
        ResolvedPathValidator.installRelativePath
      )
      fileMappings.foreach(mapping => acc.recordErrors(mapping.errors))
      val directoryMappings = resolveExtractMappings(
        value.extract.directories,
        s"$downloadPath.archive.extract.directories",
        template,
        ResolvedPathValidator.archivePath,
        ResolvedPathValidator.archiveTargetPath
      )
      directoryMappings.foreach(mapping => acc.recordErrors(mapping.errors))
      val resolved = ResolvedArchive(
        value,
        fileMappings.map(_.mapping),
        directoryMappings.map(_.mapping)
      )
      acc.result(Some(ResolvedArchiveOutcome(resolved, fileMappings, directoryMappings)))

  // A file mapping names a file on both sides. Only a directory mapping may name the current
  // directory: the archive root as its source, the install directory as its target.
  private def resolveExtractMappings(
      mappings: Vector[ExtractMapping],
      path: String,
      template: TemplateContext,
      validateFrom: (String, String, String) => Vector[ValidationError],
      validateTo: (String, String, String) => Vector[ValidationError]
  ): Vector[ResolvedArchiveMapping] = mappings.zipWithIndex.map:
    case (mapping, index) =>
      val fromPath = s"$path[$index].from"
      val toPath   = s"$path[$index].to"
      val from     = template.resolve(mapping.from, fromPath, validateFrom(_, _, "archive source"))
      val to       = template.resolve(mapping.to, toPath, validateTo(_, _, "archive target"))
      ResolvedArchiveMapping(index, from, to)

  private def resolveExecutables(
      spec: BinaryToolSpec,
      specPath: String,
      template: TemplateContext
  ): Vector[ResolvedValue[ResolvedExecutable]] = spec.executables.zipWithIndex.map:
    case (executable, index) =>
      val path  = s"$specPath.executables[$index].path"
      val value = template.resolve(
        executable.path,
        path,
        ResolvedPathValidator.installRelativePath(_, _, "executable path")
      )
      ResolvedValue(ResolvedExecutable(value.value, executable.mode), value.errors)

  private def resolveCreateDirectories(
      values: Vector[String],
      path: String,
      template: TemplateContext
  ): Vector[ResolvedValue[String]] = values.zipWithIndex.map:
    case (value, index) =>
      val itemPath = s"$path[$index]"
      template.resolve(
        value,
        itemPath,
        ResolvedPathValidator.installRelativePath(_, _, "create directory path")
      )

  private def validateInstallLayout(
      specPath: String,
      resolvedCreateDirs: Vector[ResolvedValue[String]],
      archiveOutcome: Option[ResolvedArchiveOutcome],
      resolvedExecs: Vector[ResolvedValue[ResolvedExecutable]]
  ): Vector[ValidationError] =
    val sourceErrors  = archiveOutcome.toVector.flatMap(duplicateArchiveSourceErrors(specPath, _))
    val declaredFiles = DisjointPathTracker[String]()
    val archiveErrors = checkArchiveFileTargets(specPath, archiveOutcome, declaredFiles)
    val execErrors    = checkExecutableFileNesting(specPath, resolvedExecs, declaredFiles)
    val dirErrors     = checkCreateDirectoriesAgainstFiles(
      specPath,
      resolvedCreateDirs,
      declaredFiles
    )
    sourceErrors ++ archiveErrors ++ execErrors ++ dirErrors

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
    val errors = Vector.newBuilder[ValidationError]
    entries.foreach: entry =>
      // Executables routinely name the same path as an archive file target; only strict
      // ancestor/descendant nesting between declared files is impossible on a filesystem.
      declaredFiles.nestedConflictOwner(entry.path).foreach: existing =>
        val _ = errors += ValidationError(
          entry.errorPath,
          s"executable path '${entry.raw}' must not collide with declared file '$existing'"
        )
      declaredFiles.record(entry.path, entry.raw)
    errors.result()

  private def checkCreateDirectoriesAgainstFiles(
      specPath: String,
      resolvedCreateDirs: Vector[ResolvedValue[String]],
      declaredFiles: DisjointPathTracker[String]
  ): Vector[ValidationError] =
    val entries = resolvedCreateDirs.zipWithIndex.flatMap: (item, index) =>
      if item.errors.isEmpty then
        normalizedRelativeEntry(item.value, s"$specPath.createDirectories[$index]")
      else None
    entries.flatMap: entry =>
      declaredFiles.exactOwner(entry.path) match
        case Some(existing) => Vector(ValidationError(
            entry.errorPath,
            s"create directory path '${entry.raw}' must not collide with declared file '$existing'"
          ))
        case None => declaredFiles.enclosingOwner(entry.path).toVector.map: existing =>
            ValidationError(
              entry.errorPath,
              s"create directory path '${entry.raw}' must not be nested under declared file '$existing'"
            )

  private def normalizedRelativeEntry(
      raw: String,
      errorPath: String
  ): Option[ValidatedRelativeEntry] = RelativeInstallPath.fromString(raw).toOption.map: validated =>
    ValidatedRelativeEntry(validated.path, raw, errorPath)
