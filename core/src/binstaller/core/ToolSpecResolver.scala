package binstaller.core

import binstaller.config.ArchiveSpec
import binstaller.config.BinaryToolSpec
import binstaller.config.ChecksumSource
import binstaller.config.ChecksumSpec
import binstaller.config.DownloadSpec
import binstaller.config.ExtractMapping
import binstaller.config.PlanEntry
import binstaller.config.ValidationError

private[core] final class ToolSpecResolver(remoteResolver: RemoteArtifactResolver):

  private final case class ResolvedDownloadOutcome(
      download: ResolvedDownload,
      archiveOutcome: Option[ResolvedArchiveOutcome]
  )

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
      ToolInstallLayoutValidator.validateInstallLayout(
        specPath,
        resolvedCreateDirs,
        downloadOutcome.archiveOutcome,
        resolvedExecs
      )
    )
    val symlinks = acc.record(
      if spec.symlinks.isEmpty then ResolvedValue.valid(Vector.empty)
      else
        val validExecPaths =
          resolvedExecs.collect { case item if item.errors.isEmpty => item.value.path }
        val installTargets = InstallTargetPaths.fromResolved(
          executablePaths = validExecPaths,
          archive = download.archive,
          createDirectories = createDirectories
        )
        ToolSymlinkResolver(specPath, localCtx, installDir, installTargets)
          .resolveAll(spec.symlinks)
    )
    acc.recordErrors(ToolInstallLayoutValidator.directBinaryExecutableErrors(spec, specPath))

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
            value.algorithm,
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
