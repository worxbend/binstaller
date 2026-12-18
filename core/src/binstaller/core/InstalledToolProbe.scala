package binstaller.core

import binstaller.config.Sha256Digest
import binstaller.config.SymlinkPrivilege

import java.nio.file.Path
import scala.collection.mutable
import scala.util.control.NonFatal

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
    PathProbe(tool, root.toAbsolutePath.normalize(), fileSystem).verifyExecutables

  /** Whether every declared symlink resolves to its expected target under `tool.installDir`. */
  def symlinksMatch(tool: ResolvedTool, fileSystem: InstallPathProbe): Boolean =
    PathProbe(tool, normalizedInstallRoot(tool), fileSystem).symlinksMatch

  /** How strictly on-disk metadata must be verified for stateful resume skips. */
  enum MetadataVerification:
    case Required, IfPresent

  private final case class DeclaredDirectories(
      prefixes: Set[String],
      requiresAnyFile: Boolean
  )

  private final case class DeclaredTargets(
      files: Set[String],
      dirPrefixes: Set[String],
      requiresAnyFile: Boolean
  )

  /**
   * Whether `tool` is already installed and verified up-to-date before downloading its artifact.
   *
   * Requires the recorded install-spec digest to match `tool`, so a changed download URL or layout
   * reinstalls even an unchecksummed tool whose version is unchanged. Unchecksummed dynamic
   * latest-URL tools cannot be proven unchanged before download and return `false` here so they are
   * checked via [[isPostDownloadUpToDate]] after download.
   */
  def isPreDownloadUpToDate(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort,
      appsDir: Option[Path] = None
  ): Boolean = preDownloadExpectedVersion(tool).exists: expectedVersion =>
    failClosedProbe:
      metadataProbe(tool, fileSystem).isUpToDate(expectedVersion, appsDir)(
        configuredChecksumMatches(tool, _)
      )

  /**
   * Whether `tool` is already installed and matches a freshly downloaded artifact digest.
   *
   * Used for unchecksummed dynamic latest-URL tools so an unchanged upstream artifact skips
   * replacing the live install directory. The recorded install-spec digest must also match, so a
   * layout change replaces the install even when the bytes are unchanged.
   */
  def isPostDownloadUpToDate(
      tool: ResolvedTool,
      artifactSha256: Sha256Digest,
      fileSystem: InstallPathProbe & InstalledMetadataPort,
      appsDir: Option[Path] = None
  ): Boolean = failClosedProbe:
    metadataProbe(tool, fileSystem).isUpToDate(ResolvedVersion.render(tool.version), appsDir)(
      _.artifactSha256 == artifactSha256
    )

  /**
   * Whether `tool`'s installed files, directories, symlinks, and metadata satisfy state-resume skip
   * invariants.
   *
   * Whenever metadata is present it must carry a matching install-spec digest, under both
   * verification modes; see [[metadataConsistentIfPresent]] for installs without metadata.
   */
  def isStatefulInstallPresent(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort,
      metadataVerification: MetadataVerification,
      appsDir: Option[Path] = None
  ): Boolean = failClosedProbe:
    metadataProbe(tool, fileSystem).isStatefulInstallPresent(metadataVerification, appsDir)

  /**
   * Whether on-disk metadata exists and agrees with `tool` under a non-symlink `installDir`.
   *
   * Fails closed when either metadata file is absent, or when the metadata has no matching
   * install-spec digest, so locked or discovered-checksum applies never skip unverified legacy or
   * tampered installs.
   */
  def metadataConsistent(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean = metadataProbe(tool, fileSystem).verifyMetadata(MetadataVerification.Required)

  /**
   * Whether on-disk metadata agrees with `tool` when any metadata file is present.
   *
   * Returns `true` when neither metadata file exists under a non-symlink `installDir` so legacy
   * installs without metadata keep existing state-resume behavior. When either file (or a symlink
   * at its path) is present, both files must be valid, match the planned version, any configured
   * checksum and the install-spec digest, and pass full file checksum verification.
   */
  def metadataConsistentIfPresent(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): Boolean = metadataProbe(tool, fileSystem).verifyMetadata(MetadataVerification.IfPresent)

  private def metadataProbe(
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ): MetadataProbe = MetadataProbe(tool, normalizedInstallRoot(tool), fileSystem)

  private def failClosedProbe(check: => Boolean): Boolean =
    try check
    catch case NonFatal(_) => false

  private def normalizedInstallRoot(tool: ResolvedTool): Path =
    Path.of(tool.installDir).toAbsolutePath.normalize()

  private final class PathProbe(
      tool: ResolvedTool,
      normalizedRoot: Path,
      fileSystem: InstallPathProbe
  ):

    def verifyExecutables: Either[ToolInstallError, Unit] =
      if fileSystem.isSymbolicLink(normalizedRoot) then
        Left(ToolInstallError.StagingFailed(
          tool.name,
          "install directory must not be a symbolic link"
        ))
      else
        tool.executables.iterator
          .map: executable =>
            SafePaths
              .resolveInsideNormalized(normalizedRoot, executable.path)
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

    def artifactsAndLinksPresent: Boolean = installRootPresent &&
      verifyExecutables.isRight &&
      executableModesMatch &&
      declaredArchiveTargetsPresent &&
      createDirectoriesPresent &&
      symlinksMatch

    def symlinksMatch: Boolean = tool.symlinks.forall(installedSymlinkMatches)

    def hasIntermediateSymlink(appsDir: Option[Path]): Boolean = appsDir.exists: root =>
      SafePaths.hasIntermediateSymlinkUnder(root, normalizedRoot, fileSystem.isSymbolicLink)

    // For `executables: []` tools, require a non-symlink directory at `installDir`; keep
    // executable-bearing tools on their existing probe path for `InstallPathProbe` test doubles.
    private def installRootPresent: Boolean =
      if tool.executables.nonEmpty then true
      else !fileSystem.isSymbolicLink(normalizedRoot) && fileSystem.isDirectory(normalizedRoot)

    private def declaredArchiveTargetsPresent: Boolean = tool.download.archive.forall: archive =>
      (archive.files.isEmpty && archive.directories.isEmpty) ||
        (!fileSystem.isSymbolicLink(normalizedRoot) &&
          archive.files.forall(entry => regularFilePresent(entry.to)) &&
          archive.directories.forall(entry => archiveDirectoryPresent(entry.to)))

    private def regularFilePresent(relative: String): Boolean =
      hasSafeEntry(SafePaths.resolveInsideNormalized(normalizedRoot, relative))(
        fileSystem.isRegularFile
      )

    private def archiveDirectoryPresent(relative: String): Boolean = hasSafeEntry(
      SafePaths.resolveInsideNormalized(normalizedRoot, relative, allowCurrentDirectory = true)
    )(fileSystem.isDirectory)

    private def executableModesMatch: Boolean = tool.executables.forall: executable =>
      SafePaths.resolveInsideNormalized(normalizedRoot, executable.path).exists: resolved =>
        val expected = ExecutableInstallMode.fromConfig(executable.mode).permissions
        fileSystem.posixPermissions(resolved).forall(_ == expected)

    private def createDirectoriesPresent: Boolean =
      if tool.createDirectories.isEmpty then true
      else if fileSystem.isSymbolicLink(normalizedRoot) then false
      else
        tool.createDirectories.forall: relative =>
          hasSafeEntry(SafePaths.resolveInsideNormalized(normalizedRoot, relative))(
            fileSystem.isDirectory
          )

    private def hasSafeEntry(resolved: Either[String, Path])(matches: Path => Boolean): Boolean =
      resolved.exists: path =>
        !SafePaths.hasSymlinkSegmentWith(normalizedRoot, path, fileSystem.isSymbolicLink) &&
          matches(path)

    private def installedSymlinkMatches(symlink: ResolvedSymlink): Boolean =
      // A link that apply would refuse to create cannot be in place, so a `Left` never matches.
      val expectedEnds =
        for
          path   <- SymlinkPaths.linkPath(normalizedRoot, symlink.path, symlink.privilege)
          target <- SymlinkPaths.target(normalizedRoot, symlink.target)
          _      <- SymlinkPaths.distinctEnds(path, target)
        yield path -> target
      expectedEnds.exists: (path, expected) =>
        val safeParent = symlink.privilege match
          case SymlinkPrivilege.Sudo => true
          case SymlinkPrivilege.User =>
            val parent = Option(path.getParent).getOrElse(normalizedRoot)
            !fileSystem.isSymbolicLink(normalizedRoot) &&
            !SafePaths.hasSymlinkSegmentWith(normalizedRoot, parent, fileSystem.isSymbolicLink)
        safeParent && fileSystem.symlinkTarget(path).exists: actualRaw =>
          val actual =
            if actualRaw.isAbsolute then actualRaw.normalize()
            else Option(path.getParent).getOrElse(normalizedRoot).resolve(actualRaw).normalize()
          actual == expected

  private final class MetadataProbe(
      tool: ResolvedTool,
      normalizedRoot: Path,
      fileSystem: InstallPathProbe & InstalledMetadataPort
  ):
    private val pathProbe = PathProbe(tool, normalizedRoot, fileSystem)

    // Version, artifact digest and installed files can all match while the manifest now points at
    // another download or layout; only the recorded spec digest tells those installs apart.
    // Metadata written without the digest fails here, so such a tool is reinstalled once.
    private lazy val expectedInstallSpec = InstallSpecFingerprint.of(tool)

    def isUpToDate(
        expectedVersion: String,
        appsDir: Option[Path]
    )(checksumMatches: InstalledMetadata => Boolean): Boolean =
      !pathProbe.hasIntermediateSymlink(appsDir) &&
        matchesVersion(expectedVersion) &&
        pathProbe.artifactsAndLinksPresent &&
        matchesFullMetadata(expectedVersion)(checksumMatches)

    def isStatefulInstallPresent(
        metadataVerification: MetadataVerification,
        appsDir: Option[Path]
    ): Boolean = !pathProbe.hasIntermediateSymlink(appsDir) &&
      pathProbe.artifactsAndLinksPresent &&
      verifyMetadata(metadataVerification)

    def verifyMetadata(verification: MetadataVerification): Boolean =
      if fileSystem.isSymbolicLink(normalizedRoot) then false
      else if !fileSystem.hasInstalledMetadata(normalizedRoot) then
        verification == MetadataVerification.IfPresent &&
        fileSystem.isDirectory(normalizedRoot)
      else
        val expectedVersion = ResolvedVersion.render(tool.version)
        matchesVersion(expectedVersion) &&
        matchesFullMetadata(expectedVersion)(configuredChecksumMatches(tool, _))

    private def matchesVersion(expectedVersion: String): Boolean =
      fileSystem.readInstalledVersion(normalizedRoot).contains(expectedVersion)

    private def matchesFullMetadata(
        expectedVersion: String
    )(checksumMatches: InstalledMetadata => Boolean): Boolean =
      fileSystem.readInstalledMetadata(normalizedRoot).exists: installed =>
        installed.version == expectedVersion &&
          checksumMatches(installed) &&
          matchesInstallSpec(installed) &&
          declaredFilesCoveredByMetadata(tool, installed) &&
          fileSystem.verifyInstalledChecksums(normalizedRoot, installed)

    private def matchesInstallSpec(installed: InstalledMetadata): Boolean =
      installed.installSpecSha256.contains(expectedInstallSpec)

  private def declaredFilesCoveredByMetadata(
      tool: ResolvedTool,
      installed: InstalledMetadata
  ): Boolean = collectDeclaredTargets(tool).exists: targets =>
    if targets.requiresAnyFile && installed.fileChecksums.isEmpty then false
    else if targets.files.isEmpty && targets.dirPrefixes.isEmpty then true
    else allTargetsCovered(targets, installed.fileChecksums)

  private def collectDeclaredTargets(tool: ResolvedTool): Option[DeclaredTargets] =
    for
      files <- collectDeclaredFiles(tool)
      dirs  <- collectDeclaredDirectories(tool)
    yield DeclaredTargets(files, dirs.prefixes, dirs.requiresAnyFile)

  private def collectDeclaredFiles(tool: ResolvedTool): Option[Set[String]] =
    val declaredPaths = tool.executables.iterator.map(_.path) ++
      tool.download.archive.iterator.flatMap(_.files.iterator).map(_.to)
    val files = Set.newBuilder[String]
    var valid = true
    while declaredPaths.hasNext && valid do
      InstalledMetadata.normalizeRelativePathString(declaredPaths.next()) match
        case Some(normalized) => val _ = files += normalized
        case None             => valid = false
    Option.when(valid)(files.result())

  private def collectDeclaredDirectories(
      tool: ResolvedTool
  ): Option[DeclaredDirectories] =
    val declaredDirs    = tool.download.archive.iterator.flatMap(_.directories.iterator).map(_.to)
    val dirPrefixes     = Set.newBuilder[String]
    var requiresAnyFile = false
    var valid           = true
    while declaredDirs.hasNext && valid do
      RelativeInstallPath.fromString(declaredDirs.next(), allowCurrentDirectory = true) match
        case Left(_)          => valid = false
        case Right(validated) =>
          if validated.path.toString.isEmpty then requiresAnyFile = true
          else
            val _ = dirPrefixes += s"${InstalledMetadata.normalizeRelativePath(validated.path)}/"
    Option.when(valid)(DeclaredDirectories(dirPrefixes.result(), requiresAnyFile))

  private def allTargetsCovered(
      targets: DeclaredTargets,
      checksums: Vector[InstalledFileChecksum]
  ): Boolean =
    val remainingFiles = mutable.HashSet.from(targets.files)
    val remainingDirs  = mutable.ArrayBuffer.from(targets.dirPrefixes)
    val iter           = checksums.iterator
    while iter.hasNext && (remainingFiles.nonEmpty || remainingDirs.nonEmpty) do
      InstalledMetadata.normalizeEntryPath(iter.next().relativePath).foreach: path =>
        if remainingFiles.nonEmpty then
          val _ = remainingFiles.remove(path)
        removeCoveredDirPrefixes(path, remainingDirs)
    remainingFiles.isEmpty && remainingDirs.isEmpty

  private def removeCoveredDirPrefixes(
      path: String,
      remainingDirs: mutable.ArrayBuffer[String]
  ): Unit =
    var index = remainingDirs.length - 1
    while index >= 0 do
      if path.startsWith(remainingDirs(index)) then
        val last = remainingDirs.length - 1
        if index != last then remainingDirs(index) = remainingDirs(last)
        val _ = remainingDirs.remove(last)
      index -= 1

  private def preDownloadExpectedVersion(tool: ResolvedTool): Option[String] = tool.version match
    case ResolvedVersion.Concrete(value, _)  => Some(value)
    case ResolvedVersion.DynamicLatestUrl(_) =>
      Option.when(tool.download.checksum.isDefined)(ResolvedVersion.render(tool.version))

  // `forall` passes an unchecksummed tool on purpose: nothing pins its artifact bytes, and which
  // download it came from is covered by the install-spec digest that every skip also requires.
  private def configuredChecksumMatches(tool: ResolvedTool, installed: InstalledMetadata): Boolean =
    tool.download.checksum.forall(expected => installed.artifactSha256 == expected.value)
