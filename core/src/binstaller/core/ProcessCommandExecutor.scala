package binstaller.core

import binstaller.config.Diagnostics

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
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

private[binstaller] object CommandEnvironment:
  val trustedSystemPath: String = "/usr/bin:/bin:/usr/sbin:/sbin"

  def baselineFor(env: Map[String, String]): Map[String, String] =
    Map("PATH" -> env.get("PATH").filter(_.trim.nonEmpty).getOrElse("/usr/bin:/bin"))

  val baseline: Map[String, String] = baselineFor(sys.env)

  val sudoBaseline: Map[String, String] = Map("PATH" -> trustedSystemPath)

private[binstaller] object TrustedExecutables:
  val trustedSudoPaths: Vector[String] = Vector("/usr/bin/sudo", "/bin/sudo", "/usr/local/bin/sudo")

  def resolve(candidates: Vector[String], fallback: String): String = candidates
    .find: candidate =>
      val path = Path.of(candidate)
      Files.isRegularFile(path) && Files.isExecutable(path)
    .getOrElse(fallback)

  def resolveSudo(candidates: Vector[String] = trustedSudoPaths): String =
    resolve(candidates, "sudo")

private[core] final class ProcessCommandExecutor(
    timeout: Duration,
    resolveSudoExecutable: () => String = () => TrustedExecutables.resolveSudo()
) extends CommandExecutor:
  private val capturedOutputLimitBytes = 64 * 1024
  private val pipeReadBufferBytes      = 8 * 1024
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

  private final class ProcessExecution(
      spec: CommandSpec,
      process: Process,
      startNanos: Long,
      timeoutNanos: Long
  ):
    private val drainDeadlineNanos = AtomicReference[Option[Long]](None)

    def run(): Either[CommandExecutionError, Unit] =
      try
        unsupervised:
          try
            val pipes = startPipes()
            val abort = () =>
              drainDeadlineNanos.set(Some(System.nanoTime()))
              destroyProcessTree(process)
              closeStreamsQuietly(process)
              pipes.cancelAll()
            val outcome = waitForExit(abort)
            val output  = collectOutput(outcome, pipes, abort)
            outcomeToResult(outcome, output)
          finally
            // Always collapse any active post-exit drain deadline, kill the process tree, and close
            // pipes BEFORE `unsupervised` exits and joins stdout/stderr forks.
            drainDeadlineNanos.set(Some(System.nanoTime()))
            destroyProcessTree(process)
            closeStreamsQuietly(process)
      finally
        destroyProcessTree(process)
        closeStreamsQuietly(process)

    private def startPipes()(using OxUnsupervised): ProcessPipes =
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

    private def waitForExit(abort: () => Unit): Option[Int] =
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
        outcome: Option[Int],
        pipes: ProcessPipes,
        abort: () => Unit
    ): CommandOutput =
      if outcome.isEmpty then
        // Timed out: stop draining immediately and close pipes before joining.
        drainDeadlineNanos.set(Some(System.nanoTime()))
        closeStreamsQuietly(process)
        joinRedactedOutput(pipes, abort)
      else
        // Normal exit: drain remaining buffered output up to a short post-exit grace window bounded
        // by the remaining command timeout; `readBounded` uses non-blocking `available()` polling
        // so it never holds ProcessPipeInputStream's monitor inside a blocking Linux read(fd) when
        // a reparented grandchild retains stdout/stderr.
        val remainingNanos = (timeoutNanos - (System.nanoTime() - startNanos)).max(0L)
        val drainNanos     = remainingNanos.min(postExitDrainGraceNanos)
        drainDeadlineNanos.set(Some(System.nanoTime() + drainNanos))
        try joinRedactedOutput(pipes, abort)
        finally closeStreamsQuietly(process)

    private def joinRedactedOutput(pipes: ProcessPipes, abort: () => Unit): CommandOutput =
      try
        val _ = pipes.stdin.join()
        spec.input.redact(CommandOutput(pipes.stdout.join(), pipes.stderr.join()))
      catch
        case interrupted: InterruptedException =>
          abort()
          throw interrupted

    private def outcomeToResult(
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
      case None =>
        Left(CommandExecutionError(spec, spec.input.redact(timeoutMessage), None, output))

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    if timeout == null then
      Left(CommandExecutionError(spec, spec.input.redact("command timeout must not be null"), None))
    else if TimeoutDuration.isNonPositive(timeout) then
      Left(CommandExecutionError(spec, spec.input.redact(timeoutMessage), None))
    else
      Try(runWithPositiveTimeout(spec)) match
        case Success(result) => result
        case Failure(error)  =>
          Left(CommandExecutionError(spec, spec.input.redact(Diagnostics.describe(error)), None))

  private def timeoutMessage: String = s"command timed out after ${TimeoutDuration.format(timeout)}"

  private def runWithPositiveTimeout(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    if Thread.currentThread().isInterrupted then
      throw new InterruptedException("command execution interrupted")
    val startNanos   = System.nanoTime()
    val timeoutNanos = TimeoutDuration.clampPositiveNanos(timeout)
    val process      = startProcess(spec)
    ProcessExecution(spec, process, startNanos, timeoutNanos).run()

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

  private def destroyProcessTree(process: Process): Unit =
    val handle      = process.toHandle
    val descendants = Try:
      Using.resource(handle.descendants())(_.iterator().asScala.toVector)
    .getOrElse(Vector.empty)
    if process.isAlive || descendants.nonEmpty then
      descendants.reverseIterator.foreach: descendant =>
        val _ = Try(descendant.destroyForcibly())
      val _ = Try(handle.destroyForcibly())
      if process.isAlive then
        val wasInterrupted = Thread.interrupted()
        try
          val _ = process.waitFor(reapTimeoutMillis, TimeUnit.MILLISECONDS)
        catch case _: InterruptedException => Thread.currentThread().interrupt()
        finally if wasInterrupted then Thread.currentThread().interrupt()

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
  ): String = BoundedPipeReader(input, drainDeadlineNanos).readAll()

  private final class BoundedPipeReader(
      input: InputStream,
      drainDeadlineNanos: AtomicReference[Option[Long]]
  ):
    private val output         = ByteArrayOutputStream()
    private val buffer         = Array.ofDim[Byte](pipeReadBufferBytes)
    private var stored         = 0
    private var clipped        = false
    private var idleSinceNanos = Long.MinValue

    def readAll(): String =
      try
        var continue = true
        while continue do continue = step()
      finally
        val _ = Try(input.close())
      val suffix =
        if clipped then s"\n... output truncated after $capturedOutputLimitBytes bytes ..."
        else ""
      output.toString(StandardCharsets.UTF_8) + suffix

    private def step(): Boolean =
      val available = availableBytes()
      if available < 0 then false
      else if available > 0 then drainAvailableChunk(available)
      else awaitDataOrSettle()

    private def availableBytes(): Int =
      try input.available()
      catch case _: java.io.IOException => -1

    private def drainAvailableChunk(available: Int): Boolean =
      idleSinceNanos = Long.MinValue
      if isDrainExpired(System.nanoTime()) then false
      else
        val read = readChunk(available.min(buffer.length))
        if read <= 0 then false
        else
          appendBounded(read)
          true

    private def readChunk(length: Int): Int =
      try input.read(buffer, 0, length)
      catch
        // Forced process destruction on timeout/exit can close the pipe mid-read; keep
        // bytes already captured so a secondary stream error never masks the primary exit.
        case _: java.io.IOException => -1

    private def appendBounded(read: Int): Unit =
      val remaining = capturedOutputLimitBytes - stored
      if remaining > 0 then
        val writable = read.min(remaining)
        output.write(buffer, 0, writable)
        stored += writable
        clipped = clipped || writable < read
      else clipped = true

    private def awaitDataOrSettle(): Boolean = drainDeadlineNanos.get() match
      case None           => sleepPoll()
      case Some(deadline) =>
        val now = System.nanoTime()
        if isPastDeadline(now, deadline) then false
        else
          if idleSinceNanos == Long.MinValue then idleSinceNanos = now
          if now - idleSinceNanos >= postExitIdleSettleNanos then false
          else sleepPoll()

    private def isDrainExpired(now: Long): Boolean =
      drainDeadlineNanos.get().exists(isPastDeadline(now, _))

    private def isPastDeadline(now: Long, deadline: Long): Boolean = now - deadline >= 0L

    private def sleepPoll(): Boolean =
      try
        Thread.sleep(pipePollMillis)
        true
      catch case _: InterruptedException => false
