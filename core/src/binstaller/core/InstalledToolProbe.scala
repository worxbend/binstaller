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

  /** How strictly on-disk metadata must be verified for stateful resume skips. */
  enum MetadataVerification:
    case Required, IfPresent

  private final case class DeclaredTargets(
      files: mutable.HashSet[String],
      dirPrefixes: mutable.HashSet[String],
      requiresAnyFile: Boolean
  )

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
    val installDir = Path.of(tool.installDir).toAbsolutePath.normalize()
    metadataMatches(
      tool,
      installDir,
      expectedVersion,
      fileSystem,
      beforeFullCheck = artifactsAndLinksPresent(tool, fileSystem)
    )(configuredChecksumMatches(tool, _))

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
    val installDir      = Path.of(tool.installDir).toAbsolutePath.normalize()
    metadataMatches(
      tool,
      installDir,
      expectedVersion,
      fileSystem,
      beforeFullCheck = artifactsAndLinksPresent(tool, fileSystem)
    )(_.artifactSha256 == artifactSha256)

  /**
   * Whether `tool`'s installed files, directories, symlinks, and metadata satisfy state-resume skip
   * invariants.
   */
  def isStatefulInstallPresent(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort,
      metadataVerification: MetadataVerification
  ): Boolean =
    val metadataOk = metadataVerification match
      case MetadataVerification.Required  => metadataConsistent(tool, fileSystem)
      case MetadataVerification.IfPresent => metadataConsistentIfPresent(tool, fileSystem)
    artifactsAndLinksPresent(tool, fileSystem) && metadataOk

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
    metadataMatches(tool, installDir, ResolvedVersion.render(tool.version), fileSystem)(
      configuredChecksumMatches(tool, _)
    )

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
    else
      metadataMatches(tool, installDir, ResolvedVersion.render(tool.version), fileSystem)(
        configuredChecksumMatches(tool, _)
      )

  private def metadataMatches(
      tool: ResolvedTool,
      normalizedInstallDir: Path,
      expectedVersion: String,
      fileSystem: InstalledMetadataPort,
      beforeFullCheck: => Boolean = true
  )(checksumMatches: InstalledMetadata => Boolean): Boolean =
    fileSystem.readInstalledVersion(normalizedInstallDir).contains(expectedVersion) &&
      beforeFullCheck &&
      fileSystem.readInstalledMetadata(normalizedInstallDir).exists: installed =>
        installed.version == expectedVersion &&
          checksumMatches(installed) &&
          declaredFilesCoveredByMetadata(tool, installed) &&
          fileSystem.verifyInstalledChecksums(normalizedInstallDir, installed)

  private def declaredFilesCoveredByMetadata(
      tool: ResolvedTool,
      installed: InstalledMetadata
  ): Boolean = collectDeclaredTargets(tool).exists: targets =>
    if targets.requiresAnyFile && installed.fileChecksums.isEmpty then false
    else if targets.files.isEmpty && targets.dirPrefixes.isEmpty then true
    else allTargetsCovered(targets, installed.fileChecksums)

  private def collectDeclaredTargets(tool: ResolvedTool): Option[DeclaredTargets] =
    for
      files                      <- collectDeclaredFiles(tool)
      (dirPrefixes, requiresAny) <- collectDeclaredDirectories(tool)
    yield DeclaredTargets(files, dirPrefixes, requiresAny)

  private def collectDeclaredFiles(tool: ResolvedTool): Option[mutable.HashSet[String]] =
    val declaredPaths = tool.executables.iterator.map(_.path) ++
      tool.download.archive.iterator.flatMap(_.files.iterator).map(_.to)
    val files = mutable.HashSet.empty[String]
    var valid = true
    while declaredPaths.hasNext && valid do
      InstalledMetadata.normalizeRelativePathString(declaredPaths.next()) match
        case Some(normalized) => val _ = files.add(normalized)
        case None             => valid = false
    Option.when(valid)(files)

  private def collectDeclaredDirectories(
      tool: ResolvedTool
  ): Option[(mutable.HashSet[String], Boolean)] =
    val declaredDirs    = tool.download.archive.iterator.flatMap(_.directories.iterator).map(_.to)
    val dirPrefixes     = mutable.HashSet.empty[String]
    var requiresAnyFile = false
    var valid           = true
    while declaredDirs.hasNext && valid do
      RelativeInstallPath.fromString(declaredDirs.next(), allowCurrentDirectory = true) match
        case Left(_)          => valid = false
        case Right(validated) =>
          if validated.path.toString.isEmpty then requiresAnyFile = true
          else
            val _ = dirPrefixes.add(s"${InstalledMetadata.normalizeRelativePath(validated.path)}/")
    Option.when(valid)(dirPrefixes -> requiresAnyFile)

  private def allTargetsCovered(
      targets: DeclaredTargets,
      checksums: Vector[InstalledFileChecksum]
  ): Boolean =
    val iter = checksums.iterator
    while iter.hasNext && (targets.files.nonEmpty || targets.dirPrefixes.nonEmpty) do
      InstalledMetadata.normalizeEntryPath(iter.next().relativePath).foreach: path =>
        val _ = targets.files.remove(path)
        if targets.dirPrefixes.nonEmpty then
          targets.dirPrefixes.filterInPlace(prefix => !path.startsWith(prefix))
    targets.files.isEmpty && targets.dirPrefixes.isEmpty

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
