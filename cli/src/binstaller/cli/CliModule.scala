package binstaller.cli

import binstaller.core.BinaryInstaller
import binstaller.core.BinaryInstallerService
import binstaller.core.InstallerEventObserver
import binstaller.core.InstallerOptions
import binstaller.core.InstallerResult
import binstaller.core.LockOptions
import picocli.CommandLine

import java.io.PrintWriter
import java.util.Objects
import java.util.concurrent.Callable

/** Picocli-backed command boundary for the `binstaller` process. */
object CliModule:

  /** Run the CLI with process stdout/stderr. */
  def run(args: Vector[String]): Int =
    val validArgs = requireValidArgs(args)
    run(
      validArgs,
      PrintWriter(System.out, true),
      PrintWriter(System.err, true),
      CliOutputStyle.forProcessOutput
    )

  /** Run the CLI with injectable writers for tests or alternate launchers. */
  def run(args: Vector[String], out: PrintWriter, err: PrintWriter): Int =
    val validArgs = requireValidArgs(args)
    val validOut  = Objects.requireNonNull(out, "out must not be null")
    val validErr  = Objects.requireNonNull(err, "err must not be null")
    run(validArgs, validOut, validErr, CliOutputStyle.Plain)

  private def requireValidArgs(args: Vector[String]): Vector[String] =
    val validArgs = Objects.requireNonNull(args, "args must not be null")
    if validArgs.exists(_ == null) then
      throw new NullPointerException("args must not contain null elements")
    validArgs

  private[cli] def run(
      args: Vector[String],
      out: PrintWriter,
      err: PrintWriter,
      outputStyle: CliOutputStyle
  ): Int = runWithScope(
    args,
    out,
    err,
    outputStyle,
    new ManagedServiceScope:
      def use[A](action: BinaryInstallerService => A): A =
        BinaryInstaller.useDefault(TerminalSudoCredentialProvider(err))(action)
  )

  private[cli] def runWithScope(
      args: Vector[String],
      out: PrintWriter,
      err: PrintWriter,
      outputStyle: CliOutputStyle,
      scope: ManagedServiceScope
  ): Int = commandLine(ManagedInstallerService(scope), out, err, outputStyle).execute(args*)

  /**
   * Build a single-use root Picocli `CommandLine` wired to an injectable core service.
   *
   * The returned `CommandLine` holds mutable per-invocation Picocli command instances and is
   * intended for one `execute(...)` call; construct a fresh instance for each invocation.
   */
  def commandLine(
      service: BinaryInstallerService,
      out: PrintWriter,
      err: PrintWriter
  ): CommandLine = commandLine(service, out, err, CliOutputStyle.Plain)

  private[cli] def commandLine(
      service: BinaryInstallerService,
      out: PrintWriter,
      err: PrintWriter,
      outputStyle: CliOutputStyle
  ): CommandLine =
    val validService = Objects.requireNonNull(service, "service must not be null")
    val validOut     = Objects.requireNonNull(out, "out must not be null")
    val validErr     = Objects.requireNonNull(err, "err must not be null")
    val root         = BinstallerCommand(validOut)
    val commandLine  = newCommandLine(root, validOut, validErr)
    commandLine.addSubcommand(
      "plan",
      newCommandLine(PlanCommand(root, validService, validOut, validErr), validOut, validErr)
    )
    commandLine.addSubcommand(
      "apply",
      newCommandLine(
        ApplyCommand(root, validService, validOut, validErr, outputStyle),
        validOut,
        validErr
      )
    )
    commandLine.addSubcommand(
      "versions",
      newCommandLine(
        VersionsCommand(root, validService, validOut, validErr, outputStyle),
        validOut,
        validErr
      )
    )
    commandLine.addSubcommand(
      "lock",
      newCommandLine(LockCommand(root, validService, validOut, validErr), validOut, validErr)
    )
    RootHelpLogo.install(commandLine, outputStyle)
    // Left alone, picocli styles help and usage errors by its own terminal detection, which
    // disagrees with CliOutputStyle for TERM=dumb, FORCE_COLOR and CLICOLOR. Set only after the
    // subcommands are added: picocli copies the scheme to the subcommands present at that moment.
    val _ = commandLine.setColorScheme(CommandLine.Help.defaultColorScheme(helpAnsi(outputStyle)))
    commandLine

  private def helpAnsi(outputStyle: CliOutputStyle): CommandLine.Help.Ansi = outputStyle match
    case CliOutputStyle.Ansi  => CommandLine.Help.Ansi.ON
    case CliOutputStyle.Plain => CommandLine.Help.Ansi.OFF

  private def newCommandLine(
      command: Callable[Integer],
      out: PrintWriter,
      err: PrintWriter
  ): CommandLine =
    val commandLine = CommandLine(command)
    commandLine.setOut(out)
    commandLine.setErr(err)
    // Set on the spec, not through @Command(versionProvider): picocli instantiates a provider
    // reflectively, which the native-image reflect config would have to register. Every command
    // mixes in -V, and picocli does not inherit the version text from the parent command.
    val _ = commandLine.getCommandSpec.version(s"binstaller ${BuildInfo.version}")
    commandLine

private[cli] trait ManagedServiceScope:
  def use[A](action: BinaryInstallerService => A): A

private[cli] final class ManagedInstallerService(scope: ManagedServiceScope)
    extends BinaryInstallerService:

  override def planWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult = scope.use(_.planWithEvents(options, eventObserver))

  override def applyWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult = scope.use(_.applyWithEvents(options, eventObserver))

  override def versions(options: InstallerOptions): InstallerResult = scope.use(_.versions(options))

  override def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult =
    scope.use(_.lock(options, lockOptions))
