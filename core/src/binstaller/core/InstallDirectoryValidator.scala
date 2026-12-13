package binstaller.core

import binstaller.config.BinaryDistributionProfile
import binstaller.config.Diagnostics
import binstaller.config.PlanEntry
import binstaller.config.ToolName
import binstaller.config.ValidationError
import binstaller.config.VersionSource

import java.nio.file.Path
import scala.collection.mutable
import scala.util.Failure
import scala.util.Success
import scala.util.Try

private[core] object InstallDirectoryValidator:

  def validate(
      policy: ResolvedPolicy,
      indexedTools: Vector[(ResolvedTool, Int)],
      bystanders: Vector[(PlanEntry, Int)],
      baseVars: Map[String, String],
      profile: BinaryDistributionProfile,
      unresolvedVersionStandIn: String
  ): Vector[ValidationError] =
    val (appsDirResult, normalizedActive) = normalizeActiveTools(policy, indexedTools)
    val containmentAndNesting             = appsDirResult match
      case Left(errors)   => errors
      case Right(appsDir) =>
        val containment = normalizedActive.flatMap: entry =>
          containmentErrors(entry, appsDir)
        containment ++ nestedInstallDirectoryErrors(normalizedActive)
    val bystanderDirs =
      bystanderInstallDirs(bystanders, baseVars, profile, unresolvedVersionStandIn)
    containmentAndNesting ++ bystanderOverlapErrors(normalizedActive, bystanderDirs)

  private final case class NormalizedActiveTool(
      tool: ResolvedTool,
      index: Int,
      validatedPath: Either[Vector[ValidationError], Path],
      comparablePath: Option[Path]
  )

  private def installDirPath(index: Int): String = s"spec.plan[$index].spec.installDir"

  private def normalizeActiveTools(
      policy: ResolvedPolicy,
      indexedTools: Vector[(ResolvedTool, Int)]
  ): (Either[Vector[ValidationError], Path], Vector[NormalizedActiveTool]) =
    val appsDir = normalizedPath(policy.appsDir, "spec.policy.appsDir", "appsDir")
    val entries = indexedTools.map: (tool, index) =>
      val path       = installDirPath(index)
      val validated  = normalizedPath(tool.installDir, path, "installDir")
      val comparable = validated match
        case Right(resolved) => Some(resolved)
        case Left(_)         => normalizedBarePath(tool.installDir)
      NormalizedActiveTool(tool, index, validated, comparable)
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
    val path = installDirPath(entry.index)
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
      entry.comparablePath.map(path => (entry.tool, entry.index, path))
    val byPath = indexOwnersByPath(comparable)
    comparable.flatMap: (tool, index, installDir) =>
      nestedErrorsForTool(tool.name, index, installDir, byPath)

  private def indexOwnersByPath(
      comparable: Vector[(ResolvedTool, Int, Path)]
  ): Map[Path, Vector[(ToolName, Int)]] =
    val byPath = mutable.HashMap.empty[Path, mutable.ArrayBuffer[(ToolName, Int)]]
    comparable.foreach: (tool, index, path) =>
      val _ = byPath.getOrElseUpdate(path, mutable.ArrayBuffer.empty) += (tool.name -> index)
    byPath.view.mapValues(_.toVector).toMap

  private def nestedErrorsForTool(
      toolName: ToolName,
      index: Int,
      installDir: Path,
      byPath: Map[Path, Vector[(ToolName, Int)]]
  ): Vector[ValidationError] =
    val matched = ancestors(installDir)
      .flatMap(ancestor => byPath.getOrElse(ancestor, Vector.empty).iterator)
      .filter(_._1 != toolName)
      .toVector
      .sortBy(_._2)
    matched.map: (otherName, _) =>
      ValidationError(
        installDirPath(index),
        s"installDir must not be nested inside tool '$otherName' installDir"
      )

  // Placed from the manifest alone, without a request: a pinned version stands as written, any
  // other source takes the stand-in. A bystander whose installDir does not come out as a clean path
  // is left out, because it is not part of this run and must not fail it.
  private def bystanderInstallDirs(
      bystanders: Vector[(PlanEntry, Int)],
      baseVars: Map[String, String],
      profile: BinaryDistributionProfile,
      unresolvedVersionStandIn: String
  ): Vector[(ToolName, Path)] = bystanders.flatMap: (entry, index) =>
    val path = installDirPath(index)
    val vars = baseVars +
      ("version" ->
        offlineVersion(entry.spec.versionRef, baseVars, profile, unresolvedVersionStandIn)) +
      ("tool" -> entry.name.value)
    val installDir = TemplateInterpolator.interpolate(entry.spec.installDir, path, vars)
    if installDir.errors.nonEmpty then None
    else normalizedPath(installDir.value, path, "installDir").toOption.map(entry.name -> _)

  private def offlineVersion(
      versionRef: String,
      vars: Map[String, String],
      profile: BinaryDistributionProfile,
      unresolvedVersionStandIn: String
  ): String = profile.spec.versions.get(versionRef) match
    case Some(VersionSource.Pinned(rawValue)) =>
      val path        = s"spec.versions.$versionRef"
      val resolved    = TemplateInterpolator.interpolate(rawValue, path, vars)
      val valueErrors =
        if resolved.errors.nonEmpty then resolved.errors
        else PlanTemplates.concreteVersionErrors(resolved.value, path, versionRef)
      if resolved.errors.isEmpty && valueErrors.isEmpty then resolved.value
      else unresolvedVersionStandIn
    case Some(VersionSource.Dynamic(_, _) | VersionSource.Resolver(_, _)) | None =>
      unresolvedVersionStandIn

  // Only a selected tool can be installed by this run, so only a pair with one in it is reported,
  // and at the selected tool's own path. Both directions destroy an install: the selected tool's
  // replace step swaps out the whole directory it names, whatever lives inside it.
  private def bystanderOverlapErrors(
      entries: Vector[NormalizedActiveTool],
      bystanders: Vector[(ToolName, Path)]
  ): Vector[ValidationError] =
    if bystanders.isEmpty then Vector.empty
    else
      val (bystandersByPath, bystandersUnderAncestor) = indexBystanders(bystanders)
      entries.flatMap: entry =>
        overlapsForTool(entry, bystandersByPath, bystandersUnderAncestor)

  private def indexBystanders(
      bystanders: Vector[(ToolName, Path)]
  ): (Map[Path, Vector[(ToolName, Int)]], Map[Path, Vector[(ToolName, Int)]]) =
    val bystandersByPath        = mutable.HashMap.empty[Path, mutable.ArrayBuffer[(ToolName, Int)]]
    val bystandersUnderAncestor = mutable.HashMap.empty[Path, mutable.ArrayBuffer[(ToolName, Int)]]
    bystanders.zipWithIndex.foreach:
      case ((name, bystanderDir), bystanderIndex) =>
        val _ = bystandersByPath
          .getOrElseUpdate(bystanderDir, mutable.ArrayBuffer.empty) += (name -> bystanderIndex)
        strictAncestors(bystanderDir).foreach: ancestor =>
          val _ = bystandersUnderAncestor
            .getOrElseUpdate(ancestor, mutable.ArrayBuffer.empty) += (name -> bystanderIndex)
    (
      bystandersByPath.view.mapValues(_.toVector).toMap,
      bystandersUnderAncestor.view.mapValues(_.toVector).toMap
    )

  private def overlapsForTool(
      entry: NormalizedActiveTool,
      bystandersByPath: Map[Path, Vector[(ToolName, Int)]],
      bystandersUnderAncestor: Map[Path, Vector[(ToolName, Int)]]
  ): Vector[ValidationError] = entry.comparablePath match
    case None             => Vector.empty
    case Some(installDir) =>
      val nestedMatches = ancestors(installDir)
        .flatMap(ancestor => bystandersByPath.getOrElse(ancestor, Vector.empty).iterator)
        .map: (name, bystanderIndex) =>
          bystanderIndex -> s"installDir must not be nested inside tool '${name.value}' installDir"
      val containingMatches = bystandersUnderAncestor
        .getOrElse(installDir, Vector.empty)
        .iterator
        .map: (name, bystanderIndex) =>
          bystanderIndex -> s"installDir must not contain the installDir of tool '${name.value}'"
      (nestedMatches ++ containingMatches)
        .toVector
        .sortBy(_._1)
        .map((_, message) => ValidationError(installDirPath(entry.index), message))

  private def ancestors(path: Path): Iterator[Path] =
    Iterator.iterate(path)(_.getParent).takeWhile(_ != null)

  private def strictAncestors(path: Path): Iterator[Path] =
    Option(path.getParent).iterator.flatMap(ancestors)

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
