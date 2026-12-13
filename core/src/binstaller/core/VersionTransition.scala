package binstaller.core

import binstaller.config.ToolName

import java.nio.file.Path
import java.util.Objects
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
    val validToolName        = Objects.requireNonNull(toolName, "toolName must not be null")
    val validPreviousVersion = requirePreviousVersion(previousVersion, "previousVersion")
    val validTargetVersion = Objects.requireNonNull(targetVersion, "targetVersion must not be null")
    val outcome            = validPreviousVersion match
      case None                                     => VersionTransitionOutcome.Installed
      case Some(prev) if prev == validTargetVersion => VersionTransitionOutcome.Reinstalled
      case Some(_)                                  => VersionTransitionOutcome.Updated
    VersionTransition(validToolName, validPreviousVersion, validTargetVersion, outcome)

  /** Render a transition in `tool: prev -> target (outcome)` form. */
  def render(transition: VersionTransition): String =
    render(transition, SensitiveValueRedactions.empty)

  /** Render a transition in `tool: prev -> target (outcome)` form with redactions applied. */
  def render(
      transition: VersionTransition,
      redactions: SensitiveValueRedactions
  ): String =
    val validTransition = Objects.requireNonNull(transition, "transition must not be null")
    val validToolName   =
      Objects.requireNonNull(validTransition.toolName, "transition.toolName must not be null")
    val validPrevious =
      requirePreviousVersion(validTransition.previousVersion, "transition.previousVersion")
    val validTarget = Objects.requireNonNull(
      validTransition.targetVersion,
      "transition.targetVersion must not be null"
    )
    val validOutcome =
      Objects.requireNonNull(validTransition.outcome, "transition.outcome must not be null")
    val tool     = RenderSafety.terminalLine(validToolName.value, redactions)
    val previous = RenderSafety.terminalLine(validPrevious.getOrElse("none"), redactions)
    val target   = RenderSafety.terminalLine(validTarget, redactions)
    s"$tool: $previous -> $target (${outcomeLabel(validOutcome)})"

  /** Stable lowercase label for a transition outcome. */
  def outcomeLabel(outcome: VersionTransitionOutcome): String =
    Objects.requireNonNull(outcome, "outcome must not be null") match
      case VersionTransitionOutcome.Installed   => "installed"
      case VersionTransitionOutcome.Updated     => "updated"
      case VersionTransitionOutcome.Reinstalled => "reinstalled"
      case VersionTransitionOutcome.Skipped     => "skipped"
      case VersionTransitionOutcome.Failed      => "failed"

  private def requirePreviousVersion(
      previousVersion: Option[String],
      label: String
  ): Option[String] =
    val valid = Objects.requireNonNull(previousVersion, s"$label must not be null")
    valid match
      case Some(value) =>
        val _ = Objects.requireNonNull(value, s"$label must not contain null")
        valid
      case None => valid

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
