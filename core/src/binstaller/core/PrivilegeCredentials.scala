package binstaller.core

import binstaller.config.ToolName

import java.util.Objects

/** Context shown to a user before requesting credentials for a sudo operation. */
final case class SudoCredentialRequest(
    toolName: ToolName,
    destinationPath: String,
    targetPath: String,
    operation: String
)

/**
 * Password supplied by an injected credential boundary.
 *
 * Implements [[AutoCloseable]] so callers can wipe the underlying character buffer via
 * `scala.util.Using.resource` or [[destroy]].
 */
final class SudoPassword private (private[core] val secret: SecretText) extends AutoCloseable:
  private[core] def commandInput: CommandInput = CommandInput.SecretLine(secret)

  /** Idempotently wipe the backing secret buffer. */
  def destroy(): Unit = secret.destroy()

  /** Alias for [[destroy]] supporting `scala.util.Using.resource`. */
  override def close(): Unit = destroy()

  override def toString: String = RenderSafety.redactedPlaceholder

/** Sudo password constructors. */
object SudoPassword:

  /** Wrap a runtime password while keeping it out of diagnostics and command argv. */
  def fromString(value: String): SudoPassword =
    val nonNull = Objects.requireNonNull(value, "sudo password must not be null")
    new SudoPassword(SecretText.fromString(nonNull))

  /** Copy a terminal-provided character buffer without creating an immutable String. */
  def fromChars(value: Array[Char]): SudoPassword =
    val nonNull = Objects.requireNonNull(value, "sudo password chars must not be null")
    new SudoPassword(SecretText.fromChars(nonNull))

/** Expected credential-request outcomes. */
enum SudoCredentialError:
  case Canceled
  case Unavailable(message: String)

/**
 * Boundary for requesting sudo credentials without letting sudo read directly from the terminal.
 */
trait SudoCredentialProvider:

  /** Request a password for one privileged operation. */
  def requestSudoPassword(
      request: SudoCredentialRequest
  ): Either[SudoCredentialError, SudoPassword]

/** Sudo credential provider constructors. */
object SudoCredentialProvider:

  /** Non-interactive provider used until a caller injects a UI-specific credential boundary. */
  val unavailable: SudoCredentialProvider = request =>
    val validRequest = Objects.requireNonNull(request, "request must not be null")
    Left(SudoCredentialError.Unavailable(
      s"sudo credentials required for ${validRequest.operation}, but no credential provider is available"
    ))
