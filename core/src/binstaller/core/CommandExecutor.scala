package binstaller.core

import binstaller.config.Diagnostics

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Objects
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import ox.CancellableFork
import ox.OxUnsupervised
import ox.forkCancellable
import ox.unsupervised
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

/**
 * Secret command input that can be written to stdin but never rendered directly.
 *
 * Implements [[AutoCloseable]] so callers can wipe the underlying character buffer via
 * `scala.util.Using.resource` or [[destroy]].
 */
final class SecretText private (private val value: Array[Char]) extends AutoCloseable:
  private var destroyed: Boolean = false

  /** Write the secret as a single UTF-8 line to `output`, zeroing temporary byte buffers. */
  def writeLineTo(output: OutputStream): Unit =
    val _     = Objects.requireNonNull(output, "output must not be null")
    val bytes = this.synchronized:
      if destroyed then throw new IllegalStateException("secret has been destroyed")
      val encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value))
      try
        val copy = Array.ofDim[Byte](encoded.remaining() + 1)
        encoded.get(copy, 0, copy.length - 1)
        copy(copy.length - 1) = '\n'.toByte
        copy
      finally
        // The encoder's backing array holds a copy of the secret bytes; clear it too.
        if encoded.hasArray then java.util.Arrays.fill(encoded.array(), 0.toByte)
    try output.write(bytes)
    finally java.util.Arrays.fill(bytes, 0.toByte)

  /** Replace every occurrence of this secret in `text` with `<redacted>`. */
  def redact(text: String): String = this.synchronized:
    if text == null || destroyed || value.isEmpty then text
    else
      val result = StringBuilder()
      var index  = 0
      while index < text.length do
        if matchesAt(text, index) then
          result.append("<redacted>")
          index += value.length
        else
          result.append(text.charAt(index))
          index += 1
      result.result()

  private def matchesAt(text: String, offset: Int): Boolean =
    offset + value.length <= text.length && value.indices.forall: index =>
      text.charAt(offset + index) == value(index)

  /** Idempotently wipe the backing secret buffer. */
  def destroy(): Unit = this.synchronized:
    if !destroyed then
      destroyed = true
      java.util.Arrays.fill(value, '\u0000')

  /** Alias for [[destroy]] supporting `scala.util.Using.resource`. */
  override def close(): Unit = destroy()

  override def toString: String = "<redacted>"

/** Secret command-input constructors. */
object SecretText:

  /** Wrap a runtime secret while keeping it out of command diagnostics. */
  def fromString(value: String): SecretText =
    val nonNull = Objects.requireNonNull(value, "secret text must not be null")
    fromChars(nonNull.toCharArray)

  /** Copy a mutable character buffer without materializing an immutable password string. */
  def fromChars(value: Array[Char]): SecretText =
    val nonNull = Objects.requireNonNull(value, "secret chars must not be null")
    new SecretText(nonNull.clone())

/** Modeled stdin for structured process invocation. */
enum CommandInput:
  case Empty
  case SecretLine(secret: SecretText)

  /** Write this input to a child process stdin stream. */
  def writeTo(output: OutputStream): Unit = this match
    case CommandInput.Empty              => ()
    case CommandInput.SecretLine(secret) => secret.writeLineTo(output)

  /** Redact any secret carried by this input from `text`. */
  def redact(text: String): String = this match
    case CommandInput.Empty              => text
    case CommandInput.SecretLine(secret) => secret.redact(text)

  /** Redact any secret carried by this input from captured stdout and stderr. */
  def redact(output: CommandOutput): CommandOutput = CommandOutput(
    redact(output.stdout),
    redact(output.stderr)
  )

/** Structured process invocation. `argv` is passed directly, never through shell text. */
final case class CommandSpec(
    argv: Vector[String],
    cwd: Path,
    env: Map[String, String],
    input: CommandInput = CommandInput.Empty
):

  override def toString: String =
    val safeArgv = argv.map(RenderSafety.terminalLine(_)).mkString("Vector(", ", ", ")")
    val safeCwd  = RenderSafety.terminalLine(cwd.toString)
    val safeEnv  = env.toVector
      .sortBy((name, _) => name)
      .map((name, value) =>
        s"${RenderSafety.terminalLine(name)} -> ${RenderSafety.envValue(name, value)}"
      )
      .mkString("Map(", ", ", ")")
    s"CommandSpec(argv=$safeArgv, cwd=$safeCwd, env=$safeEnv, input=$input)"

/** Captured stdout and stderr from a bounded process execution. */
final case class CommandOutput(stdout: String, stderr: String):
  /** Whether either stream contained captured output. */
  def hasOutput: Boolean = stdout.nonEmpty || stderr.nonEmpty

/** Command-output constructors. */
object CommandOutput:
  /** Empty command output. */
  val empty: CommandOutput = CommandOutput("", "")

/** Expected process execution failure with the structured command that produced it. */
final case class CommandExecutionError(
    spec: CommandSpec,
    message: String,
    exitCode: Option[Int],
    output: CommandOutput = CommandOutput.empty
):

  override def toString: String =
    val safeMessage = RenderSafety.terminalLine(spec.input.redact(message))
    val safeStdout  = RenderSafety.terminalLine(spec.input.redact(output.stdout))
    val safeStderr  = RenderSafety.terminalLine(spec.input.redact(output.stderr))
    s"CommandExecutionError(spec=$spec, message=$safeMessage, exitCode=$exitCode, " +
      s"output=CommandOutput(stdout=$safeStdout, stderr=$safeStderr))"

private[core] object CommandFailureDetails:

  def render(error: CommandExecutionError): String =
    render("command", error.spec, error.message, error.exitCode, error.output)

  def render(
      context: String,
      spec: CommandSpec,
      message: String,
      exitCode: Option[Int],
      output: CommandOutput
  ): String =
    val command     = renderArgv(spec.argv)
    val safeMessage = spec.input.redact(message)
    val details     = Vector(s"  command: $command") ++
      Vector(s"  cwd: ${spec.cwd}") ++
      renderEnv(spec.env) ++
      exitCode.map(code => s"  exit code: $code").toVector ++
      renderOutputTail("stdout", spec.input.redact(output.stdout)) ++
      renderOutputTail("stderr", spec.input.redact(output.stderr))
    (s"$context: $command: $safeMessage" +: details).mkString("\n")

  private def renderArgv(argv: Vector[String]): String =
    argv.map(ShellRendering.quote).mkString(" ")

  private def renderEnv(env: Map[String, String]): Vector[String] =
    if env.isEmpty then Vector("  env: <empty>")
    else
      val rendered = env.toVector
        .sortBy((name, _) => name)
        .map((name, value) =>
          s"${RenderSafety.terminalLine(name)}=${RenderSafety.envValue(name, value)}"
        )
        .mkString(", ")
      Vector(s"  env: $rendered")

  private def renderOutputTail(label: String, text: String): Vector[String] =
    val maxRenderedLines = 40
    val lines            = text.linesIterator.toVector.filterNot(_.isBlank)
    val omitted          =
      if lines.length > maxRenderedLines then
        Vector(s"  $label: ... omitted ${lines.length - maxRenderedLines} earlier line(s)")
      else Vector.empty
    omitted ++
      lines.takeRight(maxRenderedLines).map(line => s"  $label: ${RenderSafety.display(line)}")

/** Boundary for process executions used to create sudo symlinks. */
trait CommandExecutor:
  /** Run a structured command, returning expected process failures as data. */
  def run(spec: CommandSpec): Either[CommandExecutionError, Unit]

/** Process command executor constructors. */
object CommandExecutor:
  /** Process executor with the production timeout. */
  def process: CommandExecutor = processWithTimeout(Duration.ofMinutes(15))

  /** Process executor with an explicit timeout for tests and specialized runtimes. */
  def processWithTimeout(timeout: Duration): CommandExecutor = ProcessCommandExecutor(timeout)

private[core] object CommandEnvironment:
  val trustedSystemPath: String = "/usr/bin:/bin:/usr/sbin:/sbin"

  def baselineFor(env: Map[String, String]): Map[String, String] =
    Map("PATH" -> env.get("PATH").filter(_.trim.nonEmpty).getOrElse("/usr/bin:/bin"))

  val baseline: Map[String, String] = baselineFor(sys.env)

  val sudoBaseline: Map[String, String] = Map("PATH" -> trustedSystemPath)

private[core] object TrustedExecutables:
  val trustedSudoPaths: Vector[String] = Vector("/usr/bin/sudo", "/bin/sudo", "/usr/local/bin/sudo")

  def resolveSudo(candidates: Vector[String] = trustedSudoPaths): String = candidates
    .find: candidate =>
      val path = Path.of(candidate)
      Files.isRegularFile(path) && Files.isExecutable(path)
    .getOrElse("sudo")

private[core] final class ProcessCommandExecutor(
    timeout: Duration,
    resolveSudoExecutable: () => String = () => TrustedExecutables.resolveSudo()
) extends CommandExecutor:
  private val capturedOutputLimitBytes = 64 * 1024
  private val reapTimeoutMillis        = 200L
  private val postExitDrainGraceNanos  = Duration.ofSeconds(2).toNanos
  private val postExitIdleSettleNanos  = Duration.ofMillis(25).toNanos
  private val pipePollMillis           = 2L

  private final case class ProcessPipes(
      stdin: CancellableFork[Unit],
      stdout: CancellableFork[String],
      stderr: CancellableFork[String]
  ):

    def cancelAll(): Unit =
      stdin.cancelNow()
      stdout.cancelNow()
      stderr.cancelNow()

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    if timeout == null then
      Left(CommandExecutionError(spec, spec.input.redact("command timeout must not be null"), None))
    else if timeout.isZero || timeout.isNegative then
      Left(CommandExecutionError(spec, spec.input.redact(timeoutMessage), None))
    else
      Try(runWithPositiveTimeout(spec)) match
        case Success(result) => result
        case Failure(error)  =>
          Left(CommandExecutionError(spec, spec.input.redact(Diagnostics.describe(error)), None))

  private def timeoutMessage: String =
    s"command timed out after ${RuntimeHttpBody.formatTimeout(timeout)}"

  private def runWithPositiveTimeout(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    val startNanos         = System.nanoTime()
    val timeoutNanos       = RuntimeHttpBody.clampPositiveNanos(timeout)
    val process            = startProcess(spec)
    val drainDeadlineNanos = AtomicReference[Option[Long]](None)
    try
      unsupervised:
        try
          val pipes = startPipes(spec, process, drainDeadlineNanos)
          val abort = () =>
            drainDeadlineNanos.set(Some(System.nanoTime()))
            destroyProcessTree(process)
            closeStreamsQuietly(process)
            pipes.cancelAll()
          val outcome = waitForExit(process, timeoutNanos, abort)
          val output  = collectOutput(
            spec,
            process,
            outcome,
            startNanos,
            timeoutNanos,
            drainDeadlineNanos,
            pipes,
            abort
          )
          outcomeToResult(spec, outcome, output)
        finally
          // Always signal pipe readers, kill the process tree, and close pipes BEFORE
          // `unsupervised` exits and joins stdout/stderr forks.
          val _ = drainDeadlineNanos.compareAndSet(None, Some(System.nanoTime()))
          destroyProcessTree(process)
          closeStreamsQuietly(process)
    finally
      destroyProcessTree(process)
      closeStreamsQuietly(process)

  private def startProcess(spec: CommandSpec): Process =
    val effectiveArgv = spec.argv match
      case "sudo" +: rest => resolveSudoExecutable() +: rest
      case other          => other
    val builder = ProcessBuilder(effectiveArgv.asJava)
    val _       = builder.directory(spec.cwd.toFile)
    val env     = builder.environment()
    // Commands receive only the modeled environment. Parent secrets must not leak into sudo
    // process boundaries or later diagnostics.
    env.clear()
    spec.env.foreach:
      case (name, value) => val _ = env.put(name, value)
    builder.start()

  private def startPipes(
      spec: CommandSpec,
      process: Process,
      drainDeadlineNanos: AtomicReference[Option[Long]]
  )(using OxUnsupervised): ProcessPipes =
    val stdin = forkCancellable:
      try Using.resource(process.getOutputStream)(spec.input.writeTo)
      catch
        // An early-exiting child (e.g., cached sudo or immediate CLI error) may close stdin
        // before we finish writing; absorb IOException so stdout/stderr and the real exit
        // status are still collected instead of failing with "Broken pipe".
        case _: java.io.IOException => ()
    val stdout = forkCancellable(readBounded(process.getInputStream, drainDeadlineNanos))
    val stderr = forkCancellable(readBounded(process.getErrorStream, drainDeadlineNanos))
    ProcessPipes(stdin, stdout, stderr)

  private def waitForExit(
      process: Process,
      timeoutNanos: Long,
      abort: () => Unit
  ): Option[Int] =
    try
      if process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS) then Some(process.exitValue())
      else None
    catch
      case interrupted: InterruptedException =>
        abort()
        throw interrupted
    finally
      destroyProcessTree(process)
      val _ = Try(process.getOutputStream.close())

  private def collectOutput(
      spec: CommandSpec,
      process: Process,
      outcome: Option[Int],
      startNanos: Long,
      timeoutNanos: Long,
      drainDeadlineNanos: AtomicReference[Option[Long]],
      pipes: ProcessPipes,
      abort: () => Unit
  ): CommandOutput =
    if outcome.isEmpty then
      // Timed out: stop draining immediately and close pipes before joining.
      drainDeadlineNanos.set(Some(System.nanoTime()))
      closeStreamsQuietly(process)
      joinRedactedOutput(spec, pipes, abort)
    else
      // Normal exit: drain remaining buffered output up to a short post-exit grace window bounded
      // by the remaining command timeout; `readBounded` uses non-blocking `available()` polling so
      // it never holds ProcessPipeInputStream's monitor inside a blocking Linux read(fd) when a
      // reparented grandchild retains stdout/stderr.
      val remainingNanos = (timeoutNanos - (System.nanoTime() - startNanos)).max(0L)
      val drainNanos     = remainingNanos.min(postExitDrainGraceNanos)
      drainDeadlineNanos.set(Some(System.nanoTime() + drainNanos))
      try joinRedactedOutput(spec, pipes, abort)
      finally closeStreamsQuietly(process)

  private def joinRedactedOutput(
      spec: CommandSpec,
      pipes: ProcessPipes,
      abort: () => Unit
  ): CommandOutput =
    try
      val _ = pipes.stdin.join()
      spec.input.redact(CommandOutput(pipes.stdout.join(), pipes.stderr.join()))
    catch
      case interrupted: InterruptedException =>
        abort()
        throw interrupted

  private def outcomeToResult(
      spec: CommandSpec,
      outcome: Option[Int],
      output: CommandOutput
  ): Either[CommandExecutionError, Unit] = outcome match
    case Some(0)    => Right(())
    case Some(exit) => Left(
        CommandExecutionError(
          spec,
          spec.input.redact(s"command exited with status $exit"),
          Some(exit),
          output
        )
      )
    case None => Left(CommandExecutionError(spec, spec.input.redact(timeoutMessage), None, output))

  private def destroyProcessTree(process: Process): Unit =
    val handle      = process.toHandle
    val descendants = Try:
      Using.resource(handle.descendants())(_.iterator().asScala.toVector)
    .getOrElse(Vector.empty)
    descendants.reverseIterator.foreach: descendant =>
      val _ = Try(descendant.destroyForcibly())
    val _ = Try(handle.destroyForcibly())
    if process.isAlive then
      try
        val _ = process.waitFor(reapTimeoutMillis, TimeUnit.MILLISECONDS)
      catch case _: InterruptedException => Thread.currentThread().interrupt()

  private def closeStreamsQuietly(process: Process): Unit =
    val _ = Try(process.getOutputStream.close())
    val _ = Try(process.getInputStream.close())
    val _ = Try(process.getErrorStream.close())

  // Gate reads on `input.available()` so the reader never sits inside an uninterruptible Linux
  // `read(fd)` holding ProcessPipeInputStream's monitor; that keeps `processExited()` free to
  // close the OS pipe fd on child exit and bounds post-exit draining even when a reparented
  // grandchild retains stdio.
  private def readBounded(
      input: InputStream,
      drainDeadlineNanos: AtomicReference[Option[Long]]
  ): String =
    val output         = ByteArrayOutputStream()
    val buffer         = Array.ofDim[Byte](8 * 1024)
    var stored         = 0
    var clipped        = false
    var eof            = false
    var idleSinceNanos = Long.MinValue
    try
      while !eof do
        val available =
          try input.available()
          catch case _: java.io.IOException => -1
        if available < 0 then eof = true
        else if available > 0 then
          idleSinceNanos = Long.MinValue
          val expired = drainDeadlineNanos.get().exists(deadline =>
            System.nanoTime() - deadline >= 0L
          )
          if expired then eof = true
          else
            val read =
              try input.read(buffer, 0, available.min(buffer.length))
              catch
                // Forced process destruction on timeout/exit can close the pipe mid-read; keep
                // bytes already captured so a secondary stream error never masks the primary exit.
                case _: java.io.IOException => -1
            if read <= 0 then eof = true
            else
              val remaining = capturedOutputLimitBytes - stored
              if remaining > 0 then
                val writable = read.min(remaining)
                output.write(buffer, 0, writable)
                stored += writable
                clipped = clipped || writable < read
              else clipped = true
        else
          drainDeadlineNanos.get() match
            case None =>
              try Thread.sleep(pipePollMillis)
              catch case _: InterruptedException => eof = true
            case Some(deadline) =>
              val now = System.nanoTime()
              if now - deadline >= 0L then eof = true
              else
                if idleSinceNanos == Long.MinValue then idleSinceNanos = now
                if now - idleSinceNanos >= postExitIdleSettleNanos then eof = true
                else
                  try Thread.sleep(pipePollMillis)
                  catch case _: InterruptedException => eof = true
    finally
      val _ = Try(input.close())
    val suffix =
      if clipped then s"\n... output truncated after $capturedOutputLimitBytes bytes ..."
      else ""
    output.toString(StandardCharsets.UTF_8) + suffix
