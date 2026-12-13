package binstaller.core

import binstaller.config.ArchiveSpec
import binstaller.config.BinaryToolSpec
import binstaller.config.ChecksumSource
import binstaller.config.ChecksumSpec
import binstaller.config.DownloadSpec
import binstaller.config.ExtractMapping
import binstaller.config.PlanEntry
import binstaller.config.SymlinkSpec
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.collection.mutable
import scala.util.Try

private[core] final class ToolSpecResolver(remoteResolver: RemoteArtifactResolver):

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
    val installDir        = acc.record(baseCtx.resolve(spec.installDir, s"$specPath.installDir"))
    val localCtx          = baseCtx.withVar("installDir", installDir)
    val createDirectories = acc.record(
      resolveStringVector(spec.createDirectories, s"$specPath.createDirectories", localCtx)
    )
    val download       = acc.record(resolveDownload(spec.download, specPath, localCtx))
    val resolvedExecs  = resolveExecutables(spec, specPath, localCtx)
    val executables    = acc.record(ResolvedValue.sequence(resolvedExecs))
    val validExecPaths =
      resolvedExecs.collect { case item if item.errors.isEmpty => item.value.path }
    val installTargets = InstallTargetPaths.fromResolved(
      executablePaths = validExecPaths,
      archive = download.archive,
      createDirectories = createDirectories
    )
    val symlinks = acc.record(
      resolveSymlinks(spec, specPath, localCtx, installDir, installTargets)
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
  ): ResolvedValue[ResolvedDownload] =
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
    val archive  = acc.record(resolveArchive(download.archive, path, template))
    acc.result(ResolvedDownload(url, filename, checksum, archive))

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
  ): ResolvedValue[Option[ResolvedArchive]] = archive match
    case None        => ResolvedValue.valid(None)
    case Some(value) =>
      val acc   = ResolvedValue.Accumulator()
      val files = acc.record(resolveExtractMappings(
        value.extract.files,
        s"$downloadPath.archive.extract.files",
        template,
        ResolvedPathValidator.archiveFileSourcePath,
        ResolvedPathValidator.installRelativePath
      ))
      val directories = acc.record(resolveExtractMappings(
        value.extract.directories,
        s"$downloadPath.archive.extract.directories",
        template,
        ResolvedPathValidator.archivePath,
        ResolvedPathValidator.archiveTargetPath
      ))
      acc.result(Some(ResolvedArchive(value, files, directories)))

  // A file mapping names a file on both sides. Only a directory mapping may name the current
  // directory: the archive root as its source, the install directory as its target.
  private def resolveExtractMappings(
      mappings: Vector[ExtractMapping],
      path: String,
      template: TemplateContext,
      validateFrom: (String, String, String) => Vector[ValidationError],
      validateTo: (String, String, String) => Vector[ValidationError]
  ): ResolvedValue[Vector[ResolvedExtractMapping]] =
    val resolved = mappings.zipWithIndex.map:
      case (mapping, index) =>
        val acc      = ResolvedValue.Accumulator()
        val fromPath = s"$path[$index].from"
        val toPath   = s"$path[$index].to"
        val from     = acc.record(
          template.resolve(mapping.from, fromPath, validateFrom(_, _, "archive source"))
        )
        val to = acc.record(
          template.resolve(mapping.to, toPath, validateTo(_, _, "archive target"))
        )
        acc.result(ResolvedExtractMapping(from, to))
    ResolvedValue.sequence(resolved)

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

  private def resolveSymlinks(
      spec: BinaryToolSpec,
      specPath: String,
      template: TemplateContext,
      installDir: String,
      targets: InstallTargetPaths
  ): ResolvedValue[Vector[ResolvedSymlink]] =
    val installRoot    = Try(Path.of(installDir).toAbsolutePath.normalize()).toOption
    val collisionIndex = installRoot.map(SymlinkPaths.collisionIndex(_, targets))
    val resolver       = SymlinkResolutionState(
      specPath = specPath,
      template = template,
      installDir = installDir,
      installRoot = installRoot,
      collisionIndex = collisionIndex
    )
    val resolved = spec.symlinks.zipWithIndex.map:
      case (symlink, index) => resolver.resolveOne(symlink, index)
    ResolvedValue.sequence(resolved)

  private final class SymlinkResolutionState(
      specPath: String,
      template: TemplateContext,
      installDir: String,
      installRoot: Option[Path],
      collisionIndex: Option[SymlinkPaths.CollisionIndex]
  ):
    private val seenLinkPaths       = mutable.HashMap.empty[Path, String]
    private val seenStrictAncestors = mutable.HashMap.empty[Path, String]

    def resolveOne(symlink: SymlinkSpec, index: Int): ResolvedValue[ResolvedSymlink] =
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
        recordLinkConflicts(acc, normalizedLink, targetResult, resolvedSymlink.path, pathPath)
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

    private def recordLinkConflicts(
        acc: ResolvedValue.Accumulator,
        normalizedLink: Path,
        targetResult: Either[Vector[ValidationError], Path],
        rawLinkPath: String,
        pathPath: String
    ): Unit =
      if seenLinkPaths.contains(normalizedLink) then
        acc.recordErrors(Vector(ValidationError(
          pathPath,
          s"duplicate symlink path '$rawLinkPath'"
        )))
      else
        findNestedSymlinkConflict(normalizedLink).foreach: existingRaw =>
          acc.recordErrors(Vector(ValidationError(
            pathPath,
            s"symlink path '$rawLinkPath' must not collide with symlink path '$existingRaw'"
          )))
        val _ = seenLinkPaths.put(normalizedLink, rawLinkPath)
        recordStrictAncestors(normalizedLink, rawLinkPath)
      // Comparing the ends means anything only once each end resolved on its own.
      val distinctErrors = targetResult.fold(
        _ => Vector.empty,
        normalizedTarget =>
          ResolvedPathValidator.distinctSymlinkEnds(normalizedLink, normalizedTarget, pathPath)
      )
      acc.recordErrors(distinctErrors)
      if distinctErrors.isEmpty then
        collisionIndex
          .flatMap(_.installCollision(normalizedLink))
          .foreach(message => acc.recordErrors(Vector(ValidationError(pathPath, message))))

    private def findNestedSymlinkConflict(normalizedLink: Path): Option[String] =
      val parentConflict = Iterator
        .iterate(normalizedLink.getParent)(_.getParent)
        .takeWhile(_ != null)
        .collectFirst(Function.unlift(seenLinkPaths.get))
      parentConflict.orElse(seenStrictAncestors.get(normalizedLink))

    private def recordStrictAncestors(normalizedLink: Path, rawPath: String): Unit =
      var ancestor = normalizedLink.getParent
      while ancestor != null do
        val _ = seenStrictAncestors.getOrElseUpdate(ancestor, rawPath)
        ancestor = ancestor.getParent

  private def resolveStringVector(
      values: Vector[String],
      path: String,
      template: TemplateContext
  ): ResolvedValue[Vector[String]] =
    val resolved = values.zipWithIndex.map:
      case (value, index) =>
        val itemPath = s"$path[$index]"
        template.resolve(
          value,
          itemPath,
          ResolvedPathValidator.installRelativePath(_, _, "create directory path")
        )
    ResolvedValue.sequence(resolved)
