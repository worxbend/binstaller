package binstaller.core

import binstaller.config.ToolName

import java.nio.file.Path
import scala.util.control.NonFatal

/** Outcome classification for a tool's version transition during an apply run. */
enum VersionTransitionOutcome:
  case Installed, Updated, Reinstalled, Skipped, Failed

/** Version-to-version transition recorded for a single tool during an apply run. */
final case class VersionTransition(
    toolName: ToolName,
    previousVersion: Option[String],
    targetVersion: String,
    outcome: VersionTransitionOutcome
)

/** Constructors, rendering, and internal ordering helpers for [[VersionTransition]]. */
object VersionTransition:

  /** Classify a completed install by comparing the previously installed version to the target. */
  def forCompleted(
      toolName: ToolName,
      previousVersion: Option[String],
      targetVersion: String
  ): VersionTransition =
    val outcome = previousVersion match
      case None                                => VersionTransitionOutcome.Installed
      case Some(prev) if prev == targetVersion => VersionTransitionOutcome.Reinstalled
      case Some(_)                             => VersionTransitionOutcome.Updated
    VersionTransition(toolName, previousVersion, targetVersion, outcome)

  /** Render a transition in `tool: prev -> target (outcome)` form. */
  def render(transition: VersionTransition): String =
    render(transition, SensitiveValueRedactions.empty)

  /** Render a transition in `tool: prev -> target (outcome)` form with redactions applied. */
  def render(
      transition: VersionTransition,
      redactions: SensitiveValueRedactions
  ): String =
    val tool     = RenderSafety.terminalLine(transition.toolName.value, redactions)
    val previous =
      RenderSafety.terminalLine(transition.previousVersion.getOrElse("none"), redactions)
    val target = RenderSafety.terminalLine(transition.targetVersion, redactions)
    s"$tool: $previous -> $target (${outcomeLabel(transition.outcome)})"

  /** Stable lowercase label for a transition outcome. */
  def outcomeLabel(outcome: VersionTransitionOutcome): String = outcome match
    case VersionTransitionOutcome.Installed   => "installed"
    case VersionTransitionOutcome.Updated     => "updated"
    case VersionTransitionOutcome.Reinstalled => "reinstalled"
    case VersionTransitionOutcome.Skipped     => "skipped"
    case VersionTransitionOutcome.Failed      => "failed"

  private[core] def targetVersion(
      tool: ResolvedTool,
      redactions: SensitiveValueRedactions
  ): String = RenderSafety.display(ResolvedVersion.render(tool.version), redactions)

  private[core] def readPreviousVersion(
      tool: ResolvedTool,
      fileSystem: InstalledMetadataPort,
      redactions: SensitiveValueRedactions
  ): Option[String] =
    try
      fileSystem.readInstalledVersion(Path.of(tool.installDir)).map(RenderSafety.display(
        _,
        redactions
      ))
    catch case NonFatal(_) => None

  private[core] def skipped(
      tool: ResolvedTool,
      fileSystem: InstalledMetadataPort,
      redactions: SensitiveValueRedactions
  ): VersionTransition = VersionTransition(
    tool.name,
    readPreviousVersion(tool, fileSystem, redactions),
    targetVersion(tool, redactions),
    VersionTransitionOutcome.Skipped
  )

  private[core] def orderByManifest(
      tools: Vector[ResolvedTool],
      transitions: Vector[VersionTransition]
  ): Vector[VersionTransition] =
    val byTool = transitions.map(transition => transition.toolName -> transition).toMap
    tools.flatMap(tool => byTool.get(tool.name))
