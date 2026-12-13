package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.SymlinkPrivilege

import java.nio.file.Path
import scala.collection.mutable
import scala.util.Try

/**
 * Declared install-tree targets checked for collisions against symlink destinations at both plan
 * time and apply time.
 */
private[core] final case class InstallTargetPaths(
    executablePaths: Vector[String] = Vector.empty,
    archiveFilePaths: Vector[String] = Vector.empty,
    createDirectories: Vector[String] = Vector.empty,
    archiveDirectoryPaths: Vector[String] = Vector.empty
)

private[core] object InstallTargetPaths:

  def fromTool(tool: ResolvedTool): InstallTargetPaths = fromResolved(
    executablePaths = tool.executables.map(_.path),
    archive = tool.download.archive,
    createDirectories = tool.createDirectories
  )

  def fromResolved(
      executablePaths: Vector[String],
      archive: Option[ResolvedArchive],
      createDirectories: Vector[String]
  ): InstallTargetPaths = InstallTargetPaths(
    executablePaths = executablePaths,
    archiveFilePaths = archive.toVector.flatMap(_.files.map(_.to)),
    createDirectories = createDirectories,
    archiveDirectoryPaths = archive.toVector.flatMap(_.directories.map(_.to))
  )

/**
 * The one rule for where the two ends of a manifest symlink point.
 *
 * Plan validation, plan output, apply and the resume check all ask here. Each of them used to carry
 * its own copy, and the copies drifted: the plan accepted and printed a relative sudo link that
 * apply then refused.
 */
private[core] object SymlinkPaths:

  /**
   * Where the link is created: inside the install for a user link, at an absolute path for a sudo
   * link.
   *
   * Here and in [[target]], a `Left` is a message fragment such as "must be absolute". The caller
   * puts its own label in front.
   */
  def linkPath(
      installDir: Path,
      path: String,
      privilege: SymlinkPrivilege
  ): Either[String, Path] = PathSyntaxRules.validate(path).left.map(_.message).flatMap: _ =>
    if path.endsWith("/") then Left("must not end with '/'")
    else
      privilege match
        case SymlinkPrivilege.User => SafePaths.resolveInside(installDir, path)
        case SymlinkPrivilege.Sudo => resolveSudoLinkPath(path)

  private def resolveSudoLinkPath(path: String): Either[String, Path] = Try(Path.of(path)).toEither
    .left.map(error => s"is invalid: ${Diagnostics.describe(error)}")
    .flatMap: destination =>
      // A privileged write must name its destination outright. A relative one would depend
      // on the process working directory, and the filesystem root cannot be a symlink.
      if !destination.isAbsolute then Left("must be absolute")
      else
        val normalized = destination.normalize()
        if normalized.getNameCount == 0 then Left("must not be filesystem root")
        else Right(normalized)

  /** What the link points at: an absolute value or one taken from installDir, always inside it. */
  def target(installDir: Path, target: String): Either[String, Path] =
    val installRoot = installDir.toAbsolutePath.normalize()
    PathSyntaxRules.validate(target) match
      case Left(PathSyntaxRules.Violation.TraversalSegments) =>
        Try(installRoot.resolve(target).normalize()).toOption match
          case Some(resolved) if !resolved.startsWith(installRoot) =>
            Left("must resolve inside installDir")
          case _ => Left(PathSyntaxRules.Violation.TraversalSegments.message)
      case Left(violation) => Left(violation.message)
      case Right(())       =>
        // `resolve` returns an absolute value unchanged, which is the rule: an absolute target
        // stands as written, a relative one hangs off the install directory.
        Try(installRoot.resolve(target).normalize()).toEither
          .left.map(error => s"is invalid: ${Diagnostics.describe(error)}")
          .flatMap: resolved =>
            // Targets stay inside the installed tool tree, so a manifest cannot expose arbitrary
            // user files through a local or sudo link.
            if resolved.startsWith(installRoot) then Right(resolved)
            else Left("must resolve inside installDir")

  /**
   * The two resolved ends of one link must differ.
   *
   * Creating the link deletes whatever is at its path first. A link that is its own target would
   * delete the installed file it was meant to expose and leave a link that loops onto itself.
   */
  def distinctEnds(linkPath: Path, target: Path): Either[String, Unit] =
    if linkPath.toAbsolutePath.normalize() == target.toAbsolutePath.normalize() then
      Left("must not equal its target")
    else Right(())

  /**
   * Pre-indexed install targets under one normalized `installRoot` so plan-time and apply-time
   * symlink collision checks run in O(S + E) with one source of truth for conflict rules.
   */
  final class CollisionIndex private[SymlinkPaths] (
      val installRoot: Path,
      executables: TargetIndex,
      archiveFiles: TargetIndex,
      createDirectories: TargetIndex,
      archiveDirectories: TargetIndex
  ):

    /**
     * Check installDir equality, strict-ancestor conflicts, and declared file/directory collisions
     * for `normalizedLink`.
     */
    def installCollision(normalizedLink: Path): Option[String] =
      if normalizedLink == installRoot then Some("symlink path must not equal installDir")
      else
        executables
          .collisionFor(normalizedLink)
          .orElse(archiveFiles.collisionFor(normalizedLink))
          .orElse(createDirectories.collisionFor(normalizedLink))
          .orElse(archiveDirectories.collisionFor(normalizedLink))
          .orElse(
            Option.when(installRoot.startsWith(normalizedLink))(
              "symlink path must not collide with ancestor of installDir"
            )
          )

  private enum TargetKind:
    case File, Directory

    def allowCurrentDirectory: Boolean = this match
      case TargetKind.File      => false
      case TargetKind.Directory => true

    def rejectNested: Boolean = this match
      case TargetKind.File      => true
      case TargetKind.Directory => false

  private final class TargetIndex(
      installRoot: Path,
      label: String,
      firstRaw: Option[String],
      exact: Map[Path, (Int, String)],
      strictAncestors: Map[Path, (Int, String)],
      kind: TargetKind
  ):

    def collisionFor(normalizedLink: Path): Option[String] =
      if installRoot.startsWith(normalizedLink) then
        firstRaw.map(raw => s"symlink path must not collide with ancestor of $label '$raw'")
      else if !normalizedLink.startsWith(installRoot) then None
      else
        var bestIndex                                      = Int.MaxValue
        var bestMessage                                    = Option.empty[String]
        def consider(index: Int, message: => String): Unit = if index < bestIndex then
          bestIndex = index
          bestMessage = Some(message)

        exact.get(normalizedLink).foreach: (idx, raw) =>
          consider(idx, s"symlink path must not overwrite $label '$raw'")
        strictAncestors.get(normalizedLink).foreach: (idx, raw) =>
          consider(idx, s"symlink path must not collide with ancestor of $label '$raw'")
        if kind.rejectNested then
          var parent = normalizedLink.getParent
          while parent != null && parent != installRoot && parent.startsWith(installRoot) do
            exact.get(parent).foreach: (idx, raw) =>
              consider(idx, s"symlink path must not be nested under $label '$raw'")
            parent = parent.getParent
        bestMessage

  /** Build a pre-indexed collision checker for one tool's normalized `installRoot`. */
  def collisionIndex(
      normalizedRoot: Path,
      targets: InstallTargetPaths
  ): CollisionIndex = new CollisionIndex(
    installRoot = normalizedRoot,
    executables = buildTargetIndex(
      normalizedRoot,
      targets.executablePaths,
      label = "declared executable",
      kind = TargetKind.File
    ),
    archiveFiles = buildTargetIndex(
      normalizedRoot,
      targets.archiveFilePaths,
      label = "declared archive file",
      kind = TargetKind.File
    ),
    createDirectories = buildTargetIndex(
      normalizedRoot,
      targets.createDirectories,
      label = "declared directory",
      kind = TargetKind.Directory
    ),
    archiveDirectories = buildTargetIndex(
      normalizedRoot,
      targets.archiveDirectoryPaths,
      label = "declared archive directory",
      kind = TargetKind.Directory
    )
  )

  /** Check reserved-metadata conflict for a normalized link path under `normalizedRoot`. */
  def reservedMetadataConflict(normalizedRoot: Path, normalizedLink: Path): Option[String] =
    Option.when(InstalledMetadata.isReservedMetadataPathNormalized(normalizedRoot, normalizedLink))(
      "symlink path must not target reserved binstaller metadata"
    )

  private def buildTargetIndex(
      normalizedRoot: Path,
      relativePaths: Vector[String],
      label: String,
      kind: TargetKind
  ): TargetIndex =
    val exact           = mutable.HashMap.empty[Path, (Int, String)]
    val strictAncestors = mutable.HashMap.empty[Path, (Int, String)]
    var firstRaw        = Option.empty[String]
    var index           = 0
    relativePaths.foreach: raw =>
      SafePaths
        .resolveInsideNormalized(
          normalizedRoot,
          raw,
          allowCurrentDirectory = kind.allowCurrentDirectory
        )
        .toOption
        .map(_.toAbsolutePath.normalize())
        .filter(resolved => !kind.allowCurrentDirectory || resolved != normalizedRoot)
        .foreach: resolved =>
          if firstRaw.isEmpty then firstRaw = Some(raw)
          val _        = exact.getOrElseUpdate(resolved, index -> raw)
          var ancestor = resolved.getParent
          while ancestor != null && ancestor != normalizedRoot &&
            ancestor.startsWith(normalizedRoot)
          do
            val _ = strictAncestors.getOrElseUpdate(ancestor, index -> raw)
            ancestor = ancestor.getParent
      index += 1
    TargetIndex(
      installRoot = normalizedRoot,
      label = label,
      firstRaw = firstRaw,
      exact = exact.toMap,
      strictAncestors = strictAncestors.toMap,
      kind = kind
    )

  /**
   * The text `plan` prints for either end: an absolute value as written, a relative one under
   * installDir.
   *
   * It stays textual on purpose. The plan prints paths as the manifest wrote them, and resolving
   * here would turn a relative installDir into an absolute path on the symlink lines only.
   */
  def planText(installDir: String, value: String): String =
    val isAbsolute = Try(Path.of(value).isAbsolute).getOrElse(value.startsWith("/"))
    if isAbsolute then value else s"${installDir.stripSuffix("/")}/$value"
