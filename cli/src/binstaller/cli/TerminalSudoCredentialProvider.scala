package binstaller.cli

import binstaller.config.Diagnostics
import binstaller.core.RenderSafety
import binstaller.core.SudoCredentialError
import binstaller.core.SudoCredentialProvider
import binstaller.core.SudoCredentialRequest
import binstaller.core.SudoPassword

import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOError
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import scala.util.Try
import scala.util.control.NonFatal

private[cli] trait TerminalSudoIO:
  def consolePasswordReader(): Option[String => Array[Char]]
  def isDevTtyAvailable: Boolean
  def openDevTtyInput(): InputStream
  def openDevTtyOutput(): OutputStream
  def setDevTtyEcho(enabled: Boolean): Either[String, Unit]

private[cli] object TerminalSudoIO:

  val system: TerminalSudoIO = new TerminalSudoIO:
    override def consolePasswordReader(): Option[String => Array[Char]] =
      Option(System.console()).map(console => prompt => console.readPassword("%s", prompt))

    override def isDevTtyAvailable: Boolean = Files.isReadable(TtyEchoControl.devTtyPath) &&
      Files.isWritable(TtyEchoControl.devTtyPath)

    override def openDevTtyInput(): InputStream = FileInputStream(TtyEchoControl.devTtyPath.toFile)

    override def openDevTtyOutput(): OutputStream =
      FileOutputStream(TtyEchoControl.devTtyPath.toFile)

    override def setDevTtyEcho(enabled: Boolean): Either[String, Unit] =
      TtyEchoControl.setDevTtyEcho(enabled)

private[cli] final class TerminalSudoCredentialProvider(
    err: PrintWriter,
    io: TerminalSudoIO = TerminalSudoIO.system
) extends SudoCredentialProvider:

  def requestSudoPassword(
      request: SudoCredentialRequest
  ): Either[SudoCredentialError, SudoPassword] =
    val safeOperation = RenderSafety.terminalLine(request.operation)
    io.consolePasswordReader() match
      case None         => requestFromDevTty(safeOperation)
      case Some(reader) =>
        TerminalSudoCredentialProvider.readPasswordFromConsole(safeOperation, err, reader)

  private def requestFromDevTty(operation: String): Either[SudoCredentialError, SudoPassword] =
    if !io.isDevTtyAvailable then
      Left(SudoCredentialError.Unavailable(
        "sudo credentials required, but no interactive terminal is available"
      ))
    else
      TerminalSudoCredentialProvider.withDevTtyStreams(
        openInput = () => io.openDevTtyInput(),
        openOutput = () => io.openDevTtyOutput()
      )((input, output) =>
        TerminalSudoCredentialProvider.readPasswordWithEchoToggle(
          operation,
          input,
          output,
          io.setDevTtyEcho
        )
      )

private[cli] object TerminalSudoCredentialProvider:

  /** Hard cap on interactive password length; bounds the caller-owned read buffer. */
  private[cli] val maxPasswordBytes: Int = 4096

  private[cli] val sttyTimeoutMillis: Long = TtyEchoControl.sttyTimeoutMillis

  private[cli] val trustedSttyPaths: Vector[String] = TtyEchoControl.trustedSttyPaths

  private[cli] def resolveSttyExecutable(
      candidates: Vector[String] = trustedSttyPaths
  ): String = TtyEchoControl.resolveSttyExecutable(candidates)

  private[cli] def minimalEnvironment(
      env: Map[String, String] = sys.env
  ): Map[String, String] = TtyEchoControl.minimalEnvironment(env)

  private[cli] def withDeferredInterrupt[A](body: => A): A =
    TtyEchoControl.withDeferredInterrupt(body)

  private[cli] def withEchoRestoreHook[A](
      setEcho: Boolean => Either[String, Unit],
      registerShutdownHook: Thread => Unit,
      unregisterShutdownHook: Thread => Unit
  )(body: => A): A =
    TtyEchoControl.withEchoRestoreHook(setEcho, registerShutdownHook, unregisterShutdownHook)(body)

  private[cli] def runBoundedProcess(
      argv: Vector[String],
      inputFile: Option[Path],
      timeoutMillis: Long
  ): Either[String, Unit] = TtyEchoControl.runBoundedProcess(argv, inputFile, timeoutMillis)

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
    case Right(()) => TtyEchoControl.withEchoRestoreHook(
        setEcho,
        Runtime.getRuntime.addShutdownHook,
        hook => { val _ = Runtime.getRuntime.removeShutdownHook(hook) }
      )(readPasswordFromStream(operation, input, output))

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
