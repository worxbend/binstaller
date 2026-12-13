package binstaller.cli

import binstaller.config.Diagnostics
import binstaller.core.CommandEnvironment
import binstaller.core.TrustedExecutables

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

private[cli] object TtyEchoControl:

  private[cli] val devTtyPath: Path = Path.of("/dev/tty")

  /** Bounded timeout for `stty` so a wedged PTY or SIGTTOU cannot hang prompts or JVM shutdown. */
  private[cli] val sttyTimeoutMillis: Long = 5_000L

  /** Brief bounded wait after `destroyForcibly` to reap a timed-out or interrupted child. */
  private val reapTimeoutMillis: Long = 200L

  private[cli] val trustedSttyPaths: Vector[String] = Vector("/bin/stty", "/usr/bin/stty")

  private[cli] def resolveSttyExecutable(
      candidates: Vector[String] = trustedSttyPaths
  ): String = TrustedExecutables.resolve(candidates, "stty")

  private[cli] def minimalEnvironment(
      env: Map[String, String] = sys.env
  ): Map[String, String] = CommandEnvironment.baselineFor(env)

  private[cli] def withDeferredInterrupt[A](body: => A): A =
    val wasInterrupted = Thread.interrupted()
    try body
    finally if wasInterrupted then Thread.currentThread().interrupt()

  /**
   * Turn terminal echo on or off, reporting why it failed rather than only that it did.
   *
   * Turning echo *off* is a precondition for reading a password, so its failure reason reaches the
   * user. Turning it back *on* is best-effort cleanup and its result is deliberately discarded —
   * there is nothing useful to do about a failure there, and throwing would mask the real error.
   */
  private[cli] def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
    val mode = if enabled then "echo" else "-echo"
    runBoundedProcess(
      argv = Vector(resolveSttyExecutable(), mode),
      inputFile = Some(devTtyPath),
      timeoutMillis = sttyTimeoutMillis
    )

  private[cli] def withEchoRestoreHook[A](
      setEcho: Boolean => Either[String, Unit],
      registerShutdownHook: Thread => Unit,
      unregisterShutdownHook: Thread => Unit
  )(body: => A): A =
    def restoreEchoBestEffort(): Unit =
      try
        val _ = withDeferredInterrupt(setEcho(true))
      catch case NonFatal(_) => ()
    val restoreHook = Thread(() => restoreEchoBestEffort(), "restore-tty-echo")
    try
      // Register the hook inside the try so a shutdown-in-progress IllegalStateException cannot
      // skip the finally that re-enables echo and leaves the terminal wedged.
      try registerShutdownHook(restoreHook)
      catch case _: IllegalStateException => ()
      body
    finally
      restoreEchoBestEffort()
      try unregisterShutdownHook(restoreHook)
      catch case _: IllegalStateException => ()

  private[cli] def runBoundedProcess(
      argv: Vector[String],
      inputFile: Option[Path],
      timeoutMillis: Long
  ): Either[String, Unit] =
    val label = argv.mkString(" ")
    if Thread.currentThread().isInterrupted then Left(s"$label interrupted")
    else
      try
        val process = startIsolatedProcess(argv, inputFile)
        awaitBoundedProcess(process, label, timeoutMillis)
      catch case NonFatal(error) => Left(s"$label failed (${Diagnostics.describe(error)})")

  private def startIsolatedProcess(argv: Vector[String], inputFile: Option[Path]): Process =
    val builder = ProcessBuilder(argv.asJava)
    inputFile.foreach: path =>
      val _ = builder.redirectInput(path.toFile)
    val _   = builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
    val _   = builder.redirectError(ProcessBuilder.Redirect.DISCARD)
    val env = builder.environment()
    // Isolate from inherited shell/linker variables (ENV, BASH_ENV, LD_PRELOAD, etc.).
    env.clear()
    minimalEnvironment().foreach:
      case (name, value) => val _ = env.put(name, value)
    builder.start()

  private def awaitBoundedProcess(
      process: Process,
      label: String,
      timeoutMillis: Long
  ): Either[String, Unit] =
    try
      val completed = process.waitFor(timeoutMillis.max(1L), TimeUnit.MILLISECONDS)
      if !completed then
        terminateAndReap(process)
        Left(s"$label timed out")
      else
        process.exitValue() match
          case 0    => Right(())
          case code => Left(s"$label exited with status $code")
    catch
      case _: InterruptedException =>
        terminateAndReap(process)
        Thread.currentThread().interrupt()
        Left(s"$label interrupted")
    finally
      if process.isAlive then terminateAndReap(process)
      val _ = Try(process.getOutputStream.close())
      val _ = Try(process.getInputStream.close())
      val _ = Try(process.getErrorStream.close())

  private def terminateAndReap(process: Process): Unit =
    val _ = process.destroyForcibly()
    withDeferredInterrupt:
      try
        val _ = process.waitFor(reapTimeoutMillis, TimeUnit.MILLISECONDS)
      catch case _: InterruptedException => Thread.currentThread().interrupt()
