package binstaller.cli

import binstaller.core.InstallerEvent
import binstaller.core.InstallerRunStatus
import binstaller.core.RenderSafety
import binstaller.core.RenderedTerminalLine
import binstaller.core.ToolResultStatus
import binstaller.core.VersionTransition
import binstaller.core.VersionTransitionOutcome

private[cli] object CliApplyOutput:

  /**
   * Colour the apply lines that report a tool's outcome, leaving every other line alone.
   *
   * Which lines those are is decided by looking them up among the rendered terminal lines core
   * hands back, each already paired with its status -- not by testing the text for a prefix. A
   * prefix test silently loses its colour the moment core rewords a message, and would colour any
   * future line that happens to begin the same way.
   */
  def colorLines(
      lines: Vector[String],
      renderedTerminalLines: Vector[RenderedTerminalLine],
      outputStyle: CliOutputStyle
  ): Vector[String] =
    // Keyed by rendered text, so byte-identical lines collapse into one entry (the last wins).
    val statusByText = renderedTerminalLines.map(rendered => rendered.text -> rendered.status).toMap
    lines.map: line =>
      statusByText.get(line) match
        case Some(ToolResultStatus.Completed) => outputStyle.color(line)(fansi.Color.Green)
        case Some(ToolResultStatus.Failed)    => outputStyle.color(line)(fansi.Color.Red)
        case None                             => line

  def summary(
      event: InstallerEvent.Summary,
      outputStyle: CliOutputStyle
  ): Vector[String] =
    val status =
      if event.status == InstallerRunStatus.Succeeded then
        outputStyle.color("🎉 apply completed successfully")(fansi.Color.Green)
      else outputStyle.color("💥 apply finished with errors")(fansi.Color.Red)
    Vector(
      "",
      outputStyle.color("✨ Summary")(fansi.Color.Magenta),
      s"  ${outputStyle.color(s"✅ installed: ${event.installed}")(fansi.Color.Green)}",
      s"  ${outputStyle.color(s"❌ failed: ${event.failed}")(fansi.Color.Red)}",
      s"  ${outputStyle.color(s"⏭ skipped: ${event.skipped}")(fansi.Color.Yellow)}"
    ) ++ renderVersionTransitions(event.versionTransitions, outputStyle) ++ Vector(
      s"  ${outputStyle.color(s"🚦 exit code: ${CliExitCode.of(event.status)}")(fansi.Color.Cyan)}",
      s"  $status"
    )

  private def renderVersionTransitions(
      transitions: Vector[VersionTransition],
      outputStyle: CliOutputStyle
  ): Vector[String] =
    if transitions.isEmpty then Vector.empty
    else
      val header = s"  ${outputStyle.color("🔄 versions:")(fansi.Color.Cyan)}"
      header +: transitions.map(renderTransition(_, outputStyle))

  private def renderTransition(
      transition: VersionTransition,
      outputStyle: CliOutputStyle
  ): String =
    val tool     = RenderSafety.terminalLine(transition.toolName.value)
    val previous = transition.previousVersion.map(RenderSafety.terminalLine(_)).getOrElse("none")
    val target   = RenderSafety.terminalLine(transition.targetVersion)
    val outcome  = VersionTransition.outcomeLabel(transition.outcome)
    val line     = s"• $tool: $previous -> $target ($outcome)"
    s"    ${outputStyle.color(line)(transitionColor(transition.outcome))}"

  private def transitionColor(outcome: VersionTransitionOutcome): fansi.Attrs = outcome match
    case VersionTransitionOutcome.Installed   => fansi.Color.Green
    case VersionTransitionOutcome.Updated     => fansi.Color.Cyan
    case VersionTransitionOutcome.Reinstalled => fansi.Color.Magenta
    case VersionTransitionOutcome.Skipped     => fansi.Color.Yellow
    case VersionTransitionOutcome.Failed      => fansi.Color.Red
