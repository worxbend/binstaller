package binstaller.core

import java.util.Objects

/** Whether apply should ignore a saved execution state file. */
enum ResetState:
  case Enabled, Disabled

/** Helpers for converting CLI flags into reset-state policy. */
object ResetState:
  /** Convert a boolean CLI flag into [[ResetState]]. */
  def fromFlag(value: Boolean): ResetState = if value then Enabled else Disabled

/** Whether command diagnostics and detailed operation lines should be emitted. */
enum VerboseOutput:
  case Enabled, Disabled

/** Helpers for converting CLI flags into verbose-output policy. */
object VerboseOutput:
  /** Convert a boolean CLI flag into [[VerboseOutput]]. */
  def fromFlag(value: Boolean): VerboseOutput = if value then Enabled else Disabled

/** Whether apply should bypass already-installed skip checks and reinstall every selected tool. */
enum ForceInstalled:
  case Enabled, Disabled

/** Helpers for converting CLI flags into force-installed policy. */
object ForceInstalled:
  /** Convert a boolean CLI flag into [[ForceInstalled]]. */
  def fromFlag(value: Boolean): ForceInstalled = if value then Enabled else Disabled

/** Runtime options specific to the `lock` command. */
final case class LockOptions(outputPath: String)

/** Lock command option defaults. */
object LockOptions:
  /** Default lock file path shared by `lock` and `apply --locked`. */
  val defaultOutputPath: String = "binstaller.lock.json"

/**
 * Legacy CLI-shaped request shared by the rendered command entrypoints.
 *
 * Embedded callers resolving plans or writing locks can use [[PlanRequest]] and [[LockRequest]],
 * which contain only inputs relevant to those operations and model profile origin explicitly.
 */
final case class InstallerOptions(
    configPath: String,
    statePath: Option[String],
    resetState: ResetState,
    verboseOutput: VerboseOutput,
    selection: ToolSelection = ToolSelection.all,
    lockPath: String = LockOptions.defaultOutputPath,
    lockedApply: LockedApplyMode = LockedApplyMode.Disabled,
    applyParallelism: ApplyParallelism = ApplyParallelism.default,
    forceInstalled: ForceInstalled = ForceInstalled.Disabled
)

/**
 * Bounded parallelism for apply-time artifact download and staging.
 *
 * The constructor is private so `value` is guaranteed to be at least 1. Without that guarantee the
 * consumer has to defend against a zero or negative value it was promised could not exist, which is
 * how a type that is supposed to make illegal states unrepresentable turns into a type that
 * documents an intention nobody can rely on.
 */
final case class ApplyParallelism private (value: Int)

/** Constructors and validation for apply parallelism. */
object ApplyParallelism:
  /** Default number of tools prepared concurrently by `apply`. */
  val default: ApplyParallelism = ApplyParallelism(4)

  /** Build a positive parallelism value from CLI or embedded caller input. */
  def fromInt(value: Int): Either[ApplyParallelismError, ApplyParallelism] =
    if value >= 1 then Right(ApplyParallelism(value))
    else Left(ApplyParallelismError.NotPositive(value))

/** Expected failure while building an apply parallelism value. */
enum ApplyParallelismError:
  case NotPositive(value: Int)

/** Rendering helpers for apply parallelism failures. */
object ApplyParallelismError:

  /**
   * Render a parallelism failure into a concise user-facing line.
   *
   * Deliberately without a flag name: `core` does not know how a command line spells this, and
   * embedding "--parallelism" here would be wrong for every caller that is not the CLI.
   */
  def render(error: ApplyParallelismError): String =
    Objects.requireNonNull(error, "error must not be null") match
      case ApplyParallelismError.NotPositive(value) => s"must be at least 1, got $value"

/**
 * Rendered command lines plus the outcome of the run.
 *
 * Deliberately not a process exit code. A POSIX status is a property of how this program is
 * delivered — as a CLI — not of what the installer did, so the translation happens once, in
 * `binstaller.cli.CliExitCode`. A caller embedding core in something that is not a process gets an
 * answer it can act on rather than an integer it has to decode.
 */
final case class InstallerResult(
    lines: Vector[String],
    status: InstallerRunStatus,
    terminalResults: Vector[TerminalToolResult] = Vector.empty,
    skippedTools: Int = 0,
    renderedTerminalLines: Vector[RenderedTerminalLine] = Vector.empty,
    versionRows: Vector[VersionSummaryRow] = Vector.empty,
    versionTransitions: Vector[VersionTransition] = Vector.empty
)

/** Tool selection requested by `--only` and `--skip`. */
final case class ToolSelection(only: Vector[String], skip: Vector[String])

/** Tool-selection constructors. */
object ToolSelection:
  /** Select every resolved tool. */
  def all: ToolSelection = ToolSelection(Vector.empty, Vector.empty)
