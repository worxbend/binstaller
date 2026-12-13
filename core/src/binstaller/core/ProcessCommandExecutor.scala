package binstaller.core

import binstaller.config.Diagnostics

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

private[core] final class ProcessCommandExecutor(
    timeout: Duration,
    resolveSudoExecutable: () => String = () => TrustedExecutables.resolveSudo()
) extends CommandExecutor:
  private val reapTimeoutMillis       = 200L
  private val postExitDrainGraceNanos = Duration.ofSeconds(2).toNanos

  private enum ProcessExit:
    case Exited(code: Int)
    case TimedOut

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
    private val safeInput          = effectiveInput(spec)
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
        try Using.resource(process.getOutputStream)(safeInput.writeTo)
        catch
          // An early-exiting child (e.g., cached sudo or immediate CLI error) may close stdin
          // before we finish writing; absorb IOException so stdout/stderr and the real exit
          // status are still collected instead of failing with "Broken pipe".
          case _: java.io.IOException => ()
      val stdout =
        forkCancellable(BoundedPipeReader(process.getInputStream, drainDeadlineNanos).readAll())
      val stderr =
        forkCancellable(BoundedPipeReader(process.getErrorStream, drainDeadlineNanos).readAll())
      ProcessPipes(stdin, stdout, stderr)

    private def waitForExit(abort: () => Unit): ProcessExit =
      try
        if process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS) then
          ProcessExit.Exited(process.exitValue())
        else ProcessExit.TimedOut
      catch
        case interrupted: InterruptedException =>
          abort()
          throw interrupted
      finally
        destroyProcessTree(process)
        val _ = Try(process.getOutputStream.close())

    private def collectOutput(
        outcome: ProcessExit,
        pipes: ProcessPipes,
        abort: () => Unit
    ): CommandOutput = outcome match
      case ProcessExit.TimedOut =>
        // Timed out: stop draining immediately and close pipes before joining.
        drainDeadlineNanos.set(Some(System.nanoTime()))
        closeStreamsQuietly(process)
        joinRedactedOutput(pipes, abort)
      case ProcessExit.Exited(_) =>
        // Normal exit: drain remaining buffered output up to a short post-exit grace window bounded
        // by the remaining command timeout; `BoundedPipeReader` uses non-blocking `available()`
        // polling so it never holds ProcessPipeInputStream's monitor inside a blocking Linux
        // read(fd) when a reparented grandchild retains stdout/stderr.
        val remainingNanos = (timeoutNanos - (System.nanoTime() - startNanos)).max(0L)
        val drainNanos     = remainingNanos.min(postExitDrainGraceNanos)
        drainDeadlineNanos.set(Some(System.nanoTime() + drainNanos))
        try joinRedactedOutput(pipes, abort)
        finally closeStreamsQuietly(process)

    private def joinRedactedOutput(pipes: ProcessPipes, abort: () => Unit): CommandOutput =
      try
        val _ = pipes.stdin.join()
        safeInput.redact(CommandOutput(pipes.stdout.join(), pipes.stderr.join()))
      catch
        case interrupted: InterruptedException =>
          abort()
          throw interrupted

    private def outcomeToResult(
        outcome: ProcessExit,
        output: CommandOutput
    ): Either[CommandExecutionError, Unit] = outcome match
      case ProcessExit.Exited(0)    => Right(())
      case ProcessExit.Exited(exit) => Left(
          CommandExecutionError(
            spec,
            safeInput.redact(s"command exited with status $exit"),
            Some(exit),
            output
          )
        )
      case ProcessExit.TimedOut =>
        Left(CommandExecutionError(spec, safeInput.redact(timeoutMessage), None, output))

  def run(spec: CommandSpec): Either[CommandExecutionError, Unit] =
    if spec == null then
      Left(CommandExecutionError(null, "command spec must not be null", None))
    else
      val safeInput = effectiveInput(spec)
      if timeout == null then
        Left(CommandExecutionError(
          spec,
          safeInput.redact("command timeout must not be null"),
          None
        ))
      else if TimeoutDuration.isNonPositive(timeout) then
        Left(CommandExecutionError(spec, safeInput.redact(timeoutMessage), None))
      else
        Try(runWithPositiveTimeout(spec)) match
          case Success(result) => result
          case Failure(error)  =>
            Left(CommandExecutionError(spec, safeInput.redact(Diagnostics.describe(error)), None))

  private def effectiveInput(spec: CommandSpec): CommandInput =
    if spec.input == null then CommandInput.Empty else spec.input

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
