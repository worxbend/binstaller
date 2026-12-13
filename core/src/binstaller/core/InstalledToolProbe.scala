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
      fileSystem: InstallPathProbe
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
  def executablesPresent(tool: ResolvedTool, fileSystem: InstallPathProbe): Boolean =
    verifyExecutablesUnder(tool, Path.of(tool.installDir), fileSystem).isRight

  /** Whether every declared `createDirectories` entry exists as a non-symlink directory. */
  def createDirectoriesPresent(tool: ResolvedTool, fileSystem: InstallPathProbe): Boolean =
    if tool.createDirectories.isEmpty then true
    else
      val normalizedRoot = Path.of(tool.installDir).toAbsolutePath.normalize()
      if fileSystem.isSymbolicLink(normalizedRoot) then false
      else
        tool.createDirectories.forall: relative =>
          SafePaths.resolveInsideNormalized(normalizedRoot, relative).exists: dir =>
            !SafePaths.hasSymlinkSegmentWith(normalizedRoot, dir, fileSystem.isSymbolicLink) &&
              fileSystem.isDirectory(dir)

  /** Whether every declared symlink resolves to its expected target under `tool.installDir`. */
  def symlinksMatch(tool: ResolvedTool, fileSystem: InstallPathProbe): Boolean =
    val installRoot = Path.of(tool.installDir).toAbsolutePath.normalize()
    tool.symlinks.forall(installedSymlinkMatches(installRoot, _, fileSystem))

  /**
   * Whether `tool` is already installed and verified up-to-date before downloading its artifact.
   *
   * Unchecksummed dynamic latest-URL tools cannot be proven unchanged before download and return
   * `false` here so they are checked via [[isPostDownloadUpToDate]] after download.
   */
  def isPreDownloadUpToDate(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean = preDownloadExpectedVersion(tool).exists: expectedVersion =>
    val installDir = Path.of(tool.installDir)
    fileSystem.readInstalledVersion(installDir).contains(expectedVersion) &&
    artifactsAndLinksPresent(tool, fileSystem) &&
    fileSystem.readInstalledMetadata(installDir).exists: installed =>
      installed.version == expectedVersion &&
        configuredChecksumMatches(tool, installed) &&
        declaredFilesCoveredByMetadata(tool, installed) &&
        fileSystem.verifyInstalledChecksums(installDir, installed)

  /**
   * Whether `tool` is already installed and matches a freshly downloaded artifact digest.
   *
   * Used for unchecksummed dynamic latest-URL tools so an unchanged upstream artifact skips
   * replacing the live install directory.
   */
  def isPostDownloadUpToDate(
      tool: ResolvedTool,
      artifactSha256: Sha256Digest,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean =
    val expectedVersion = ResolvedVersion.render(tool.version)
    val installDir      = Path.of(tool.installDir)
    fileSystem.readInstalledVersion(installDir).contains(expectedVersion) &&
    artifactsAndLinksPresent(tool, fileSystem) &&
    fileSystem.readInstalledMetadata(installDir).exists: installed =>
      installed.version == expectedVersion &&
        installed.artifactSha256 == artifactSha256 &&
        declaredFilesCoveredByMetadata(tool, installed) &&
        fileSystem.verifyInstalledChecksums(installDir, installed)

  /**
   * Whether on-disk metadata exists and agrees with `tool` under a non-symlink `installDir`.
   *
   * Fails closed when either metadata file is absent so locked or discovered-checksum applies never
   * skip unverified legacy or tampered installs.
   */
  def metadataConsistent(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean =
    val installDir = Path.of(tool.installDir).toAbsolutePath.normalize()
    !fileSystem.isSymbolicLink(installDir) &&
    fileSystem.hasInstalledMetadata(installDir) &&
    verifyInstalledMetadata(tool, installDir, fileSystem)

  /**
   * Whether on-disk metadata agrees with `tool` when any metadata file is present.
   *
   * Returns `true` when neither metadata file exists under a non-symlink `installDir` so legacy
   * installs without metadata keep existing state-resume behavior. When either file (or a symlink
   * at its path) is present, both files must be valid, match the planned version and any configured
   * checksum, and pass full file checksum verification.
   */
  def metadataConsistentIfPresent(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean =
    val installDir = Path.of(tool.installDir).toAbsolutePath.normalize()
    if fileSystem.isSymbolicLink(installDir) then false
    else if !fileSystem.hasInstalledMetadata(installDir) then true
    else verifyInstalledMetadata(tool, installDir, fileSystem)

  private def verifyInstalledMetadata(
      tool: ResolvedTool,
      installDir: Path,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean =
    val expectedVersion = ResolvedVersion.render(tool.version)
    fileSystem.readInstalledVersion(installDir).contains(expectedVersion) &&
    fileSystem.readInstalledMetadata(installDir).exists: installed =>
      installed.version == expectedVersion &&
        configuredChecksumMatches(tool, installed) &&
        declaredFilesCoveredByMetadata(tool, installed) &&
        fileSystem.verifyInstalledChecksums(installDir, installed)

  private def declaredFilesCoveredByMetadata(
      tool: ResolvedTool,
      installed: InstalledMetadata
  ): Boolean =
    val declaredPaths = tool.executables.iterator.map(_.path) ++
      tool.download.archive.iterator.flatMap(_.files.iterator).map(_.to)
    val remainingFiles = mutable.HashSet.empty[String]
    var allValid       = true
    while declaredPaths.hasNext && allValid do
      InstalledMetadata.normalizeRelativePathString(declaredPaths.next()) match
        case Some(normalized) => val _ = remainingFiles.add(normalized)
        case None             => allValid = false

    val declaredDirs = tool.download.archive.iterator.flatMap(_.directories.iterator).map(_.to)
    val remainingDirPrefix = mutable.HashSet.empty[String]
    var requiresAnyFile    = false
    while declaredDirs.hasNext && allValid do
      RelativeInstallPath.fromString(declaredDirs.next(), allowCurrentDirectory = true) match
        case Left(_)          => allValid = false
        case Right(validated) =>
          if validated.path.toString.isEmpty then requiresAnyFile = true
          else
            val prefix = s"${InstalledMetadata.normalizeRelativePath(validated.path)}/"
            val _      = remainingDirPrefix.add(prefix)

    if !allValid then false
    else if requiresAnyFile && installed.fileChecksums.isEmpty then false
    else if remainingFiles.isEmpty && remainingDirPrefix.isEmpty then true
    else
      val iter = installed.fileChecksums.iterator
      while iter.hasNext && (remainingFiles.nonEmpty || remainingDirPrefix.nonEmpty) do
        val raw = iter.next().relativePath
        InstalledMetadata.normalizeEntryPath(raw).foreach: path =>
          val _ = remainingFiles.remove(path)
          if remainingDirPrefix.nonEmpty then
            remainingDirPrefix.filterInPlace(prefix => !path.startsWith(prefix))
      remainingFiles.isEmpty && remainingDirPrefix.isEmpty

  private def preDownloadExpectedVersion(tool: ResolvedTool): Option[String] = tool.version match
    case ResolvedVersion.Concrete(value, _)  => Some(value)
    case ResolvedVersion.DynamicLatestUrl(_) =>
      Option.when(tool.download.checksum.isDefined)(ResolvedVersion.render(tool.version))

  private def configuredChecksumMatches(tool: ResolvedTool, installed: InstalledMetadata): Boolean =
    tool.download.checksum.forall(expected => installed.artifactSha256 == expected.value)

  private def artifactsAndLinksPresent(tool: ResolvedTool, fileSystem: InstallPathProbe): Boolean =
    executablesPresent(tool, fileSystem) &&
      createDirectoriesPresent(tool, fileSystem) &&
      symlinksMatch(tool, fileSystem)

  private def installedSymlinkMatches(
      installRoot: Path,
      symlink: ResolvedSymlink,
      fileSystem: InstallPathProbe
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
