package binstaller.cli

import binstaller.core.ApplyParallelism
import binstaller.core.ApplyParallelismError
import binstaller.core.BinaryInstallerService
import binstaller.core.ForceInstalled
import binstaller.core.InstallerOptions
import binstaller.core.InstallerResult
import binstaller.core.InstallerRunStatus
import binstaller.core.LockedApplyMode
import binstaller.core.LockOptions
import binstaller.core.ResetState
import binstaller.core.ToolSelection
import binstaller.core.VerboseOutput
import picocli.CommandLine
import picocli.CommandLine.Command
import picocli.CommandLine.Model.CommandSpec
import picocli.CommandLine.Option as CliOption
import picocli.CommandLine.ScopeType
import picocli.CommandLine.Spec as CliSpec

import java.io.PrintWriter
import java.nio.file.Path
import java.util.concurrent.Callable

private[cli] final case class GlobalOptions(
    configPath: Option[String],
    statePath: Option[String],
    resetState: ResetState,
    verboseOutput: VerboseOutput
)

private[cli] object GlobalOptions:

  def empty: GlobalOptions = GlobalOptions(
    configPath = None,
    statePath = None,
    resetState = ResetState.Disabled,
    verboseOutput = VerboseOutput.Disabled
  )

private[cli] object DefaultConfig:
  def path: String = Path.of("config.yaml").toAbsolutePath.normalize().toString

@Command(
  name = "binstaller",
  mixinStandardHelpOptions = true,
  sortOptions = false,
  synopsisSubcommandLabel = "COMMAND",
  description = Array("Inspect and apply binary installer manifests.")
)
private[cli] final class BinstallerCommand(out: PrintWriter) extends Callable[Integer]:
  private var globalOptions: GlobalOptions     = GlobalOptions.empty
  private var commandSpec: Option[CommandSpec] = None

  // Injected through a method, not a field: the native-image reflect config registers this class's
  // methods but not its fields, so field injection would NPE in the shipped binary.
  @CliSpec
  def setCommandSpec(spec: CommandSpec): Unit = commandSpec = Some(spec)

  @CliOption(
    names = Array("--config"),
    paramLabel = "FILE",
    scope = ScopeType.INHERIT,
    description = Array("YAML profile path. Default: cwd config.yaml.")
  )
  def setConfigPath(value: String): Unit =
    globalOptions = globalOptions.copy(configPath = Some(value))

  @CliOption(
    names = Array("--state"),
    paramLabel = "FILE",
    scope = ScopeType.INHERIT,
    description = Array("Path to the execution state file.")
  )
  def setStatePath(value: String): Unit =
    globalOptions = globalOptions.copy(statePath = Some(value))

  @CliOption(
    names = Array("--reset-state"),
    scope = ScopeType.INHERIT,
    description = Array("Ignore any saved execution state.")
  )
  def setResetState(value: Boolean): Unit =
    globalOptions = globalOptions.copy(resetState = ResetState.fromFlag(value))

  @CliOption(
    names = Array("--verbose"),
    scope = ScopeType.INHERIT,
    description = Array("Show additional command diagnostics.")
  )
  def setVerboseOutput(value: Boolean): Unit =
    globalOptions = globalOptions.copy(verboseOutput = VerboseOutput.fromFlag(value))

  def installerOptions: InstallerOptions = InstallerOptions(
    configPath = globalOptions.configPath.getOrElse(DefaultConfig.path),
    statePath = globalOptions.statePath,
    resetState = globalOptions.resetState,
    verboseOutput = globalOptions.verboseOutput
  )

  override def call(): Integer =
    commandSpec.foreach(_.commandLine().usage(out))
    Integer.valueOf(CommandLine.ExitCode.USAGE)

private[cli] abstract class ConfiguredCommand(
    root: BinstallerCommand,
    out: PrintWriter,
    err: PrintWriter
) extends Callable[Integer]:

  protected def installerOptions: InstallerOptions = root.installerOptions

  protected def executeWithOptions(
      action: InstallerOptions => InstallerResult
  ): Integer = executeWithOptions(action, identity)

  protected def executeWithOptions(
      action: InstallerOptions => InstallerResult,
      transformResult: InstallerResult => InstallerResult
  ): Integer =
    val result = transformResult(action(installerOptions))
    // A failed plan, versions or lock result holds only the reason for the failure. stdout is the
    // stream a caller redirects, so the reason goes to stderr and survives `>/dev/null`. apply
    // calls render itself: its failed report also lists the per-tool results.
    result.status match
      case InstallerRunStatus.Succeeded => render(result)
      case InstallerRunStatus.Failed    => renderTo(err, result)

  protected def render(result: InstallerResult): Integer = renderTo(out, result)

  private def renderTo(writer: PrintWriter, result: InstallerResult): Integer =
    result.lines.foreach(writer.println)
    writer.flush()
    Integer.valueOf(CliExitCode.of(result.status))

private[cli] abstract class SelectableCommand(
    root: BinstallerCommand,
    out: PrintWriter,
    err: PrintWriter
) extends ConfiguredCommand(root, out, err):

  private var onlyTools: Vector[String]        = Vector.empty
  private var skippedTools: Vector[String]     = Vector.empty
  private var commandSpec: Option[CommandSpec] = None

  // Method injection, as in BinstallerCommand: the reflect config registers methods, not fields.
  @CliSpec
  def setCommandSpec(spec: CommandSpec): Unit = commandSpec = Some(spec)

  @CliOption(
    names = Array("--only"),
    paramLabel = "TOOL",
    arity = "1..*",
    split = "[,\\s]+",
    splitSynopsisLabel = ",",
    description = Array(
      "Select only the named tool. Accepts a comma- or space-separated list, and the flag may also be repeated."
    )
  )
  def setOnlyTools(values: Array[String]): Unit =
    onlyTools = toolNames("--only", values, onlyTools.size)

  @CliOption(
    names = Array("--skip"),
    paramLabel = "TOOL",
    arity = "1..*",
    split = "[,\\s]+",
    splitSynopsisLabel = ",",
    description = Array(
      "Omit the named tool. Accepts a comma- or space-separated list, and the flag may also be repeated."
    )
  )
  def setSkippedTools(values: Array[String]): Unit =
    skippedTools = toolNames("--skip", values, skippedTools.size)

  override protected def installerOptions: InstallerOptions =
    super.installerOptions.copy(selection = ToolSelection(onlyTools, skippedTools))

  // Picocli passes every value collected so far on each occurrence of the flag, so the result
  // replaces the stored names. Requiring the non-empty count to grow on every occurrence rejects
  // empty or separator-only values both on first use and on repeated occurrences such as
  // `--only alpha --only ","`.
  private def toolNames(
      flag: String,
      values: Array[String],
      previousCount: Int
  ): Vector[String] =
    val names = values.toVector.filter(_.nonEmpty)
    if names.size > previousCount then names
    else
      val message = s"$flag needs at least one tool name"
      commandSpec match
        case Some(spec) => throw CommandLine.ParameterException(spec.commandLine(), message)
        case None => throw IllegalStateException(s"picocli did not inject the command: $message")

/**
 * A selectable command that can also be pinned to a lock file.
 *
 * `plan` and `apply` both accept `--locked` and `--lock-file`, and previously declared the same two
 * fields, two annotations and two setters each. Picocli picks up annotated setters from a
 * superclass -- which is how `--only`/`--skip` already reach both -- so the flags are declared once
 * here instead of drifting between two copies.
 */
private[cli] abstract class LockAwareCommand(
    root: BinstallerCommand,
    out: PrintWriter,
    err: PrintWriter
) extends SelectableCommand(root, out, err):
  private var lockedApply: LockedApplyMode = LockedApplyMode.Disabled
  private var lockPath: String             = LockOptions.defaultOutputPath

  @CliOption(
    names = Array("--locked"),
    description = Array("Require a compatible JSON lock file before running.")
  )
  def setLockedApply(value: Boolean): Unit = lockedApply = LockedApplyMode.fromFlag(value)

  @CliOption(
    names = Array("--lock-file"),
    paramLabel = "FILE",
    description = Array("Path to the JSON lock file used by --locked.")
  )
  def setLockPath(value: String): Unit = lockPath = value

  override protected def installerOptions: InstallerOptions =
    super.installerOptions.copy(lockPath = lockPath, lockedApply = lockedApply)

@Command(
  name = "plan",
  mixinStandardHelpOptions = true,
  description = Array("Render the binary installer plan without changing files.")
)
private[cli] final class PlanCommand(
    root: BinstallerCommand,
    service: BinaryInstallerService,
    out: PrintWriter,
    err: PrintWriter
) extends LockAwareCommand(root, out, err):

  override def call(): Integer = executeWithOptions(service.plan)

@Command(
  name = "apply",
  mixinStandardHelpOptions = true,
  description = Array("Apply the binary installer plan.")
)
private[cli] final class ApplyCommand(
    root: BinstallerCommand,
    service: BinaryInstallerService,
    out: PrintWriter,
    err: PrintWriter,
    outputStyle: CliOutputStyle
) extends LockAwareCommand(root, out, err):
  // Stored raw and validated in call(), which reports a bad value on stderr with the usage exit
  // code. Throwing from the setter needs a picocli ParameterException; a plain exception there
  // surfaces as a raw stack trace. An @Spec *field* would also NPE in the shipped binary, because
  // the native-image reflect config registers methods only.
  private var parallelismValue: Int          = ApplyParallelism.default.value
  private var forceInstalled: ForceInstalled = ForceInstalled.Disabled

  @CliOption(
    names = Array("--parallelism"),
    paramLabel = "N",
    description = Array("Number of tools to download and stage concurrently. Default: 4.")
  )
  def setParallelism(value: Int): Unit = parallelismValue = value

  @CliOption(
    names = Array("--force-installed"),
    description = Array(
      "Reinstall tools even when the installed version and checksum already match."
    )
  )
  def setForceInstalled(value: Boolean): Unit = forceInstalled = ForceInstalled.fromFlag(value)

  override def call(): Integer = ApplyParallelism.fromInt(parallelismValue) match
    case Left(error) =>
      // stderr, not stdout: `apply` output is meant to be pipeable, and a usage complaint that
      // lands in the piped stream corrupts it. The flag name is added here because only the CLI
      // knows how this option is spelled.
      err.println(s"--parallelism ${ApplyParallelismError.render(error)}")
      err.flush()
      Integer.valueOf(CommandLine.ExitCode.USAGE)
    case Right(parallelism) =>
      val options = installerOptions.copy(
        applyParallelism = parallelism,
        forceInstalled = forceInstalled
      )
      render(runApply(options))

  private def runApply(options: InstallerOptions): InstallerResult =
    val eventRenderer = CliApplyEventRenderer(out, outputStyle)
    val result        =
      try service.applyWithEvents(options, eventRenderer)
      finally eventRenderer.finish()
    result.copy(lines =
      CliApplyOutput.colorLines(result.lines, result.renderedTerminalLines, outputStyle) ++
        eventRenderer.summaryLines
    )

@Command(
  name = "versions",
  mixinStandardHelpOptions = true,
  description = Array("Resolve and print binary tool versions.")
)
private[cli] final class VersionsCommand(
    root: BinstallerCommand,
    service: BinaryInstallerService,
    out: PrintWriter,
    err: PrintWriter,
    outputStyle: CliOutputStyle
) extends SelectableCommand(root, out, err):

  override def call(): Integer = executeWithOptions(
    service.versions,
    result =>
      if result.status == InstallerRunStatus.Succeeded then
        result.copy(lines = CliVersionsOutput.colorLines(result, outputStyle))
      else result
  )

@Command(
  name = "lock",
  mixinStandardHelpOptions = true,
  description = Array("Resolve and write a JSON lock file without installing tools.")
)
private[cli] final class LockCommand(
    root: BinstallerCommand,
    service: BinaryInstallerService,
    out: PrintWriter,
    err: PrintWriter
) extends SelectableCommand(root, out, err):
  private var outputPath: String = LockOptions.defaultOutputPath

  @CliOption(
    names = Array("--lock-file"),
    paramLabel = "FILE",
    description = Array("Path to the JSON lock file to write.")
  )
  def setOutputPath(value: String): Unit = outputPath = value

  override def call(): Integer =
    executeWithOptions(options => service.lock(options, LockOptions(outputPath)))
