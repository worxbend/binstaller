package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.ToolName
import binstaller.config.ValidationError

import java.nio.file.Path
import scala.util.Failure
import scala.util.Success
import scala.util.Try

private[core] object InstallDirectoryValidator:

  def validate(
      policy: ResolvedPolicy,
      indexedTools: Vector[IndexedResolvedTool],
      bystanderRawDirs: Vector[BystanderInstallDir]
  ): Vector[ValidationError] =
    val (appsDirResult, normalizedActive) = normalizeActiveTools(policy, indexedTools)
    val containmentAndNesting             = appsDirResult match
      case Left(errors)   => errors
      case Right(appsDir) =>
        val containment = normalizedActive.flatMap: entry =>
          containmentErrors(entry, appsDir)
        containment ++ nestedInstallDirectoryErrors(normalizedActive)
    val bystanderIndex = indexBystanders(bystanderRawDirs)
    containmentAndNesting ++ bystanderOverlapErrors(normalizedActive, bystanderIndex)

  private final case class NormalizedActiveTool(
      tool: ResolvedTool,
      manifestIndex: Int,
      validatedPath: Either[Vector[ValidationError], Path],
      comparablePath: Option[Path]
  )

  private final case class ComparableActiveTool(
      toolName: ToolName,
      manifestIndex: Int,
      installDir: Path
  )

  private final case class OrderedMessage(order: Int, message: String)

  private def installDirPath(index: Int): String = s"spec.plan[$index].spec.installDir"

  private def normalizeActiveTools(
      policy: ResolvedPolicy,
      indexedTools: Vector[IndexedResolvedTool]
  ): (Either[Vector[ValidationError], Path], Vector[NormalizedActiveTool]) =
    val appsDir = normalizedPath(policy.appsDir, "spec.policy.appsDir", "appsDir")
    val entries = indexedTools.map: indexed =>
      val path       = installDirPath(indexed.manifestIndex)
      val validated  = normalizedPath(indexed.tool.installDir, path, "installDir")
      val comparable = validated match
        case Right(resolved) => Some(resolved)
        case Left(_)         => normalizedBarePath(indexed.tool.installDir)
      NormalizedActiveTool(indexed.tool, indexed.manifestIndex, validated, comparable)
    appsDir -> entries

  /**
   * The rule: an install root must live strictly inside appsDir.
   *
   * Equal to appsDir is rejected as well as outside it, because a tool whose installDir *is* the
   * apps root would have the replace step delete every other tool on the next apply.
   */
  private def containmentErrors(
      entry: NormalizedActiveTool,
      appsDir: Path
  ): Vector[ValidationError] =
    val path = installDirPath(entry.manifestIndex)
    entry.validatedPath match
      case Left(errors)                               => errors
      case Right(installDir) if installDir == appsDir =>
        Vector(ValidationError(path, "installDir must be a child of appsDir, not appsDir itself"))
      case Right(installDir) if !installDir.startsWith(appsDir) =>
        Vector(ValidationError(path, "installDir must resolve inside spec.policy.appsDir"))
      case Right(_) => Vector.empty

  private def nestedInstallDirectoryErrors(
      entries: Vector[NormalizedActiveTool]
  ): Vector[ValidationError] =
    val comparable = entries.flatMap: entry =>
      entry.comparablePath.map(ComparableActiveTool(entry.tool.name, entry.manifestIndex, _))
    val activeIndex = PathOwnerIndex.build(
      comparable.map(item => (item.installDir, item.toolName, item.manifestIndex))
    )
    comparable.flatMap: item =>
      nestedErrorsForTool(item, activeIndex)

  private def nestedErrorsForTool(
      item: ComparableActiveTool,
      activeIndex: PathOwnerIndex[ToolName]
  ): Vector[ValidationError] = activeIndex
    .ownersAtOrAbove(item.installDir)
    .filter(_.owner != item.toolName)
    .toVector
    .sortBy(_.order)
    .map: matched =>
      ValidationError(
        installDirPath(item.manifestIndex),
        s"installDir must not be nested inside tool '${matched.owner}' installDir"
      )

  // A bystander whose installDir does not come out as a clean path is left out, because it is not
  // part of this run and must not fail it.
  private def indexBystanders(
      bystanderRawDirs: Vector[BystanderInstallDir]
  ): PathOwnerIndex[ToolName] =
    val normalized = bystanderRawDirs.flatMap: bystander =>
      normalizedPath(bystander.rawInstallDir, "installDir", "installDir")
        .toOption
        .map(_ -> bystander.toolName)
    PathOwnerIndex.fromOrdered(normalized)

  // Only a selected tool can be installed by this run, so only a pair with one in it is reported,
  // and at the selected tool's own path. Both directions destroy an install: the selected tool's
  // replace step swaps out the whole directory it names, whatever lives inside it.
  private def bystanderOverlapErrors(
      entries: Vector[NormalizedActiveTool],
      bystanders: PathOwnerIndex[ToolName]
  ): Vector[ValidationError] =
    if bystanders.isEmpty then Vector.empty
    else entries.flatMap(overlapsForTool(_, bystanders))

  private def overlapsForTool(
      entry: NormalizedActiveTool,
      bystanders: PathOwnerIndex[ToolName]
  ): Vector[ValidationError] = entry.comparablePath match
    case None             => Vector.empty
    case Some(installDir) =>
      val nestedMatches = bystanders.ownersAtOrAbove(installDir).map: matched =>
        OrderedMessage(
          matched.order,
          s"installDir must not be nested inside tool '${matched.owner.value}' installDir"
        )
      val containingMatches = bystanders.ownersStrictlyBelow(installDir).map: matched =>
        OrderedMessage(
          matched.order,
          s"installDir must not contain the installDir of tool '${matched.owner.value}'"
        )
      (nestedMatches ++ containingMatches)
        .toVector
        .sortBy(_.order)
        .map(matched => ValidationError(installDirPath(entry.manifestIndex), matched.message))

  private def normalizedBarePath(value: String): Option[Path] =
    Try(Path.of(value).toAbsolutePath.normalize()).toOption

  /**
   * Normalize a manifest path, or report why it is not a usable path.
   *
   * Both steps have to happen before any two paths can be compared: `pathSyntax` rejects the values
   * that must never reach the filesystem at all, and normalization resolves `.`, `..` and relative
   * segments so that a containment check on the result means what it says.
   */
  private def normalizedPath(
      value: String,
      path: String,
      label: String
  ): Either[Vector[ValidationError], Path] =
    val syntaxErrors = ResolvedPathValidator.pathSyntax(value, path, label)
    if syntaxErrors.nonEmpty then Left(syntaxErrors)
    // No shell expands `~` here: it would become a directory literally named `~` under the cwd.
    else if value == "~" || value.startsWith("~/") then
      Left(Vector(ValidationError(path, s"$label must not start with '~'; use $${HOME}")))
    else
      Try(Path.of(value).toAbsolutePath.normalize()) match
        case Failure(error) =>
          Left(Vector(ValidationError(path, s"invalid $label: ${Diagnostics.describe(error)}")))
        case Success(result) => Right(result)
