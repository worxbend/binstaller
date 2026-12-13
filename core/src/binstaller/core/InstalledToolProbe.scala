package binstaller.core

import binstaller.config.Sha256Digest
import binstaller.config.SymlinkPrivilege

import java.nio.file.Path
import scala.collection.mutable

/**
 * Shared probe for verifying installed executables, symlinks, and persisted metadata.
 *
 * Used by both [[DirectBinaryInstaller]] and [[StatefulApplyRunner]] so staging verification,
 * on-disk idempotency checks, and state-resume checks all enforce one set of rules.
 */
private[core] object InstalledToolProbe:

  /**
   * Fails on the first declared executable that is not a regular file under `root`.
   *
   * `.iterator` keeps the scan lazy, so it stops at the first failure rather than stat-ing every
   * remaining path.
   */
  def verifyExecutablesUnder(
      tool: ResolvedTool,
      root: Path,
      fileSystem: InstallFileSystem
  ): Either[ToolInstallError, Unit] =
    val normalizedRoot = root.toAbsolutePath.normalize()
    if fileSystem.isSymbolicLink(normalizedRoot) then
      Left(ToolInstallError.StagingFailed(
        tool.name,
        "install directory must not be a symbolic link"
      ))
    else
      tool.executables.iterator
        .map: executable =>
          SafePaths
            .resolveInside(normalizedRoot, executable.path)
            .left.map(message => ToolInstallError.StagingFailed(tool.name, message))
            .flatMap: path =>
              if !SafePaths.hasSymlinkSegmentWith(
                  normalizedRoot,
                  path,
                  fileSystem.isSymbolicLink
                ) &&
                fileSystem.isRegularFile(path)
              then Right(())
              else Left(ToolInstallError.MissingExecutable(tool.name, executable.path))
        .collectFirst:
          case Left(error) => error
        .toLeft(())

  /** Whether every declared executable exists as a regular file under `tool.installDir`. */
  def executablesPresent(tool: ResolvedTool, fileSystem: InstallFileSystem): Boolean =
    verifyExecutablesUnder(tool, Path.of(tool.installDir), fileSystem).isRight

  /** Whether every declared symlink resolves to its expected target under `tool.installDir`. */
  def symlinksMatch(tool: ResolvedTool, fileSystem: InstallFileSystem): Boolean =
    val installRoot = Path.of(tool.installDir).toAbsolutePath.normalize()
    tool.symlinks.forall(installedSymlinkMatches(installRoot, _, fileSystem))

  /**
   * Whether `tool` is already installed and verified up-to-date before downloading its artifact.
   *
   * Unchecksummed dynamic latest-URL tools cannot be proven unchanged before download and return
   * `false` here so they are checked via [[isPostDownloadUpToDate]] after download.
   */
  def isPreDownloadUpToDate(tool: ResolvedTool, fileSystem: InstallFileSystem): Boolean =
    val installDir = Path.of(tool.installDir)
    fileSystem.readInstalledMetadata(installDir).exists: installed =>
      preDownloadVersionMatches(tool, installed) &&
        configuredChecksumMatches(tool, installed) &&
        declaredFilesCoveredByMetadata(tool, installed) &&
        fileSystem.verifyInstalledChecksums(installDir, installed) &&
        artifactsAndLinksPresent(tool, fileSystem)

  /**
   * Whether `tool` is already installed and matches a freshly downloaded artifact digest.
   *
   * Used for unchecksummed dynamic latest-URL tools so an unchanged upstream artifact skips
   * replacing the live install directory.
   */
  def isPostDownloadUpToDate(
      tool: ResolvedTool,
      artifactSha256: Sha256Digest,
      fileSystem: InstallFileSystem
  ): Boolean =
    val installDir = Path.of(tool.installDir)
    fileSystem.readInstalledMetadata(installDir).exists: installed =>
      installed.version == ResolvedVersion.render(tool.version) &&
        installed.artifactSha256 == artifactSha256 &&
        declaredFilesCoveredByMetadata(tool, installed) &&
        fileSystem.verifyInstalledChecksums(installDir, installed) &&
        artifactsAndLinksPresent(tool, fileSystem)

  /**
   * Whether on-disk metadata agrees with `tool` when any metadata file is present.
   *
   * Returns `true` when neither metadata file exists under a non-symlink `installDir` so legacy
   * installs without metadata keep existing state-resume behavior. When either file (or a symlink
   * at its path) is present, both files must be valid, match the planned version and any configured
   * checksum, and pass full file checksum verification.
   */
  def metadataConsistentIfPresent(tool: ResolvedTool, fileSystem: InstallFileSystem): Boolean =
    val installDir = Path.of(tool.installDir).toAbsolutePath.normalize()
    if fileSystem.isSymbolicLink(installDir) then false
    else if !fileSystem.hasInstalledMetadata(installDir) then true
    else
      fileSystem.readInstalledMetadata(installDir).exists: installed =>
        installed.version == ResolvedVersion.render(tool.version) &&
          configuredChecksumMatches(tool, installed) &&
          declaredFilesCoveredByMetadata(tool, installed) &&
          fileSystem.verifyInstalledChecksums(installDir, installed)

  private def declaredFilesCoveredByMetadata(
      tool: ResolvedTool,
      installed: InstalledMetadata
  ): Boolean =
    val declaredPaths = tool.executables.iterator.map(_.path) ++
      tool.download.archive.iterator.flatMap(_.files.iterator).map(_.to)
    val remaining = mutable.HashSet.empty[String]
    var allValid  = true
    while declaredPaths.hasNext && allValid do
      InstalledMetadata.normalizeRelativePathString(declaredPaths.next()) match
        case Some(normalized) => val _ = remaining.add(normalized)
        case None             => allValid = false
    if !allValid then false
    else if remaining.isEmpty then true
    else
      val iter = installed.fileChecksums.iterator
      while iter.hasNext && remaining.nonEmpty do
        val raw = iter.next().relativePath
        if !remaining.remove(raw) && !ArchivePathSyntax.isAlreadyNormalized(raw) then
          InstalledMetadata.normalizeRelativePathString(raw).foreach(remaining.remove)
      remaining.isEmpty

  private def preDownloadVersionMatches(tool: ResolvedTool, installed: InstalledMetadata): Boolean =
    tool.version match
      case ResolvedVersion.Concrete(value, _)  => installed.version == value
      case ResolvedVersion.DynamicLatestUrl(_) =>
        installed.version == ResolvedVersion.render(tool.version) &&
        tool.download.checksum.isDefined

  private def configuredChecksumMatches(tool: ResolvedTool, installed: InstalledMetadata): Boolean =
    tool.download.checksum.forall(expected => installed.artifactSha256 == expected.value)

  private def artifactsAndLinksPresent(tool: ResolvedTool, fileSystem: InstallFileSystem): Boolean =
    executablesPresent(tool, fileSystem) && symlinksMatch(tool, fileSystem)

  private def installedSymlinkMatches(
      installRoot: Path,
      symlink: ResolvedSymlink,
      fileSystem: InstallFileSystem
  ): Boolean =
    // A link that apply would refuse to create cannot be in place, so a `Left` never matches.
    val expectedEnds =
      for
        path   <- SymlinkPaths.linkPath(installRoot, symlink.path, symlink.privilege)
        target <- SymlinkPaths.target(installRoot, symlink.target)
        _      <- SymlinkPaths.distinctEnds(path, target)
      yield path -> target
    expectedEnds.exists: (path, expected) =>
      val safeParent = symlink.privilege match
        case SymlinkPrivilege.Sudo => true
        case SymlinkPrivilege.User =>
          val parent = Option(path.getParent).getOrElse(installRoot)
          !fileSystem.isSymbolicLink(installRoot) &&
          !SafePaths.hasSymlinkSegmentWith(installRoot, parent, fileSystem.isSymbolicLink)
      safeParent && fileSystem.symlinkTarget(path).exists: actualRaw =>
        val actual =
          if actualRaw.isAbsolute then actualRaw.normalize()
          else Option(path.getParent).getOrElse(installRoot).resolve(actualRaw).normalize()
        actual == expected
