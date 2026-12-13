package binstaller.core

import java.io.OutputStream
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Objects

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
          result.append(RenderSafety.redactedPlaceholder)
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

  override def toString: String = RenderSafety.redactedPlaceholder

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
    val effectiveInput                = if input == null then CommandInput.Empty else input
    def redact(value: String): String =
      if value == null then "<null>"
      else RenderSafety.terminalLine(effectiveInput.redact(value))
    val safeArgv =
      if argv == null then "null"
      else argv.map(redact).mkString("Vector(", ", ", ")")
    val safeCwd = if cwd == null then "null" else redact(cwd.toString)
    val safeEnv =
      if env == null then "null"
      else
        env.toVector
          .sortBy((name, _) => Option(name).getOrElse(""))
          .map: (name, value) =>
            val safeName = redact(name)
            val safeVal  =
              if name == null then RenderSafety.redactedPlaceholder
              else RenderSafety.envValue(name, effectiveInput.redact(value))
            s"$safeName -> $safeVal"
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
    val effectiveInput =
      if spec == null || spec.input == null then CommandInput.Empty else spec.input
    val safeMessage = RenderSafety.terminalLine(effectiveInput.redact(message))
    val safeOutput  =
      if output == null then "null"
      else
        val safeStdout = RenderSafety.terminalLine(effectiveInput.redact(output.stdout))
        val safeStderr = RenderSafety.terminalLine(effectiveInput.redact(output.stderr))
        s"CommandOutput(stdout=$safeStdout, stderr=$safeStderr)"
    s"CommandExecutionError(spec=$spec, message=$safeMessage, exitCode=$exitCode, " +
      s"output=$safeOutput)"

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
