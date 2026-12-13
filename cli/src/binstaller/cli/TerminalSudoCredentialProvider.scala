package binstaller.cli

import binstaller.config.Diagnostics
import binstaller.core.CommandEnvironment
import binstaller.core.RenderSafety
import binstaller.core.SudoCredentialError
import binstaller.core.SudoCredentialProvider
import binstaller.core.SudoCredentialRequest
import binstaller.core.SudoPassword
import binstaller.core.TrustedExecutables

import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOError
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

private[cli] final class TerminalSudoCredentialProvider(err: PrintWriter)
    extends SudoCredentialProvider:

  def requestSudoPassword(
      request: SudoCredentialRequest
  ): Either[SudoCredentialError, SudoPassword] =
    val safeOperation = RenderSafety.terminalLine(request.operation)
    Option(System.console()) match
      case None          => requestFromDevTty(safeOperation)
      case Some(console) => TerminalSudoCredentialProvider.readPasswordFromConsole(
          safeOperation,
          err,
          prompt => console.readPassword("%s", prompt)
        )

  private def requestFromDevTty(operation: String): Either[SudoCredentialError, SudoPassword] =
    val tty = Path.of("/dev/tty")
    if !Files.isReadable(tty) || !Files.isWritable(tty) then
      Left(SudoCredentialError.Unavailable(
        "sudo credentials required, but no interactive terminal is available"
      ))
    else
      TerminalSudoCredentialProvider.withDevTtyStreams(
        openInput = () => FileInputStream(tty.toFile),
        openOutput = () => FileOutputStream(tty.toFile)
      )((input, output) =>
        TerminalSudoCredentialProvider.readPasswordWithEchoToggle(
          operation,
          input,
          output,
          setDevTtyEcho
        )
      )

  /**
   * Turn terminal echo on or off, reporting why it failed rather than only that it did.
   *
   * Turning echo *off* is a precondition for reading a password, so its failure reason reaches the
   * user. Turning it back *on* is best-effort cleanup and its result is deliberately discarded —
   * there is nothing useful to do about a failure there, and throwing would mask the real error.
   */
  private def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
    val mode = if enabled then "echo" else "-echo"
    TerminalSudoCredentialProvider.runBoundedProcess(
      argv = Vector(TerminalSudoCredentialProvider.resolveSttyExecutable(), mode),
      inputFile = Some(Path.of("/dev/tty")),
      timeoutMillis = TerminalSudoCredentialProvider.sttyTimeoutMillis
    )

private[cli] object TerminalSudoCredentialProvider:

  /** Hard cap on interactive password length; bounds the caller-owned read buffer. */
  private[cli] val maxPasswordBytes: Int = 4096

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

  private[cli] def withDevTtyStreams(
      openInput: () => InputStream,
      openOutput: () => OutputStream
  )(
      use: (InputStream, OutputStream) => Either[SudoCredentialError, SudoPassword]
  ): Either[SudoCredentialError, SudoPassword] =
    try
      val input = openInput()
      try
        val output = openOutput()
        try use(input, output)
        finally
          val _ = Try(output.close())
      finally
        val _ = Try(input.close())
    catch case NonFatal(error) => unavailable(error)

  private[cli] def readPasswordWithEchoToggle(
      operation: String,
      input: InputStream,
      output: OutputStream,
      setEcho: Boolean => Either[String, Unit]
  ): Either[SudoCredentialError, SudoPassword] = setEcho(false) match
    case Left(reason) => Left(SudoCredentialError.Unavailable(
        s"sudo credentials required, but terminal password input is unavailable ($reason)"
      ))
    case Right(()) => withEchoRestoreHook(
        setEcho,
        Runtime.getRuntime.addShutdownHook,
        hook => { val _ = Runtime.getRuntime.removeShutdownHook(hook) }
      )(readPasswordFromStream(operation, input, output))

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

  private[cli] def readPasswordFromConsole(
      operation: String,
      err: PrintWriter,
      readPassword: String => Array[Char]
  ): Either[SudoCredentialError, SudoPassword] =
    val safeOperation = RenderSafety.terminalLine(operation)
    err.println(s"sudo password required for $safeOperation")
    err.flush()
    try passwordFromChars(Option(readPassword("sudo password: ")))
    catch
      case error: IOError  => unavailable(error)
      case NonFatal(error) => unavailable(error)

  private[cli] def unavailable(error: Throwable): Either[SudoCredentialError, SudoPassword] =
    Left(SudoCredentialError.Unavailable(
      "sudo credentials required, but terminal password input is unavailable " +
        s"(${Diagnostics.describe(error)})"
    ))

  private[cli] def readPasswordFromStream(
      operation: String,
      input: InputStream,
      output: OutputStream
  ): Either[SudoCredentialError, SudoPassword] =
    val safeOperation = RenderSafety.terminalLine(operation)
    output.write(
      s"sudo password required for $safeOperation\nsudo password: "
        .getBytes(StandardCharsets.UTF_8)
    )
    output.flush()
    // Caller-owned fixed buffer, zeroed unconditionally, so no password bytes linger on the
    // heap (unlike a growable stream whose reallocated backing arrays are never cleared).
    val buffer = Array.ofDim[Byte](maxPasswordBytes)
    try
      val readResult = readPasswordBytes(input, buffer)
      output.write('\n')
      output.flush()
      readResult.flatMap(length => passwordFromBytes(buffer, length))
    finally java.util.Arrays.fill(buffer, 0.toByte)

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

  private def readPasswordBytes(
      input: InputStream,
      buffer: Array[Byte]
  ): Either[SudoCredentialError, Int] =
    var length   = 0
    var done     = false
    var overflow = false
    while !done do
      input.read() match
        case -1          => done = true
        case '\n' | '\r' => done = true
        case value       =>
          // An over-long password keeps draining to the line end: returning immediately would
          // leave the tail (and its newline) queued in /dev/tty, where the parent shell would
          // read it as its next command line.
          if length >= buffer.length then overflow = true
          else
            buffer(length) = value.toByte
            length += 1
    if overflow then
      Left(SudoCredentialError.Unavailable(
        "sudo credentials required, but the entered password exceeds the supported length"
      ))
    else Right(length)

  private def passwordFromBytes(
      bytes: Array[Byte],
      length: Int
  ): Either[SudoCredentialError, SudoPassword] =
    // REPLACE actions so malformed UTF-8 cannot throw across this boundary and leak via a stack
    // trace.
    val decoder = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
      .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
    val charBuffer = decoder.decode(java.nio.ByteBuffer.wrap(bytes, 0, length))
    val chars      = Array.ofDim[Char](charBuffer.remaining())
    // A named binding avoids Scala 3.10 inspecting JDK-internal buffer fields for `val _`.
    val consumedBuffer = charBuffer.get(chars)
    if consumedBuffer.hasArray then java.util.Arrays.fill(consumedBuffer.array(), ' ')
    passwordFromChars(Some(chars))

  def passwordFromChars(charsOption: Option[Array[Char]])
      : Either[SudoCredentialError, SudoPassword] = charsOption match
    case Some(chars) =>
      try
        if chars.isEmpty then Left(SudoCredentialError.Canceled)
        else Right(SudoPassword.fromChars(chars))
      finally java.util.Arrays.fill(chars, '\u0000')
    case None => Left(SudoCredentialError.Canceled)
