package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.ToolName

import java.nio.file.Path
import java.nio.file.InvalidPathException
import java.util.Objects
import scala.util.control.NonFatal
import upickle.default.*

import binstaller.core.ToolNameCodec.given

/** Expected state-file failures during apply resume. */
enum ApplyStateError:
  case InvalidPath(path: String, message: String)
  case ReadFailed(path: Path, message: String)
  case WriteFailed(path: Path, message: String)
  case DecodeFailed(path: Path, message: String)
  case UnsupportedSchema(path: Path, expected: Int, actual: Int)

  case IncompatibleState(
      path: Path,
      expectedProfileName: String,
      actualProfileName: String,
      expectedFingerprint: String,
      actualFingerprint: String
  )

/** Rendering helpers for expected state-file failures. */
object ApplyStateError:

  /** Render a state failure into a concise scrubbed user-facing line. */
  def render(error: ApplyStateError): String = render(error, SensitiveValueRedactions.empty)

  /** Render a state failure into a concise scrubbed and redacted user-facing line. */
  def render(error: ApplyStateError, redactions: SensitiveValueRedactions): String =
    val raw = Objects.requireNonNull(error, "error must not be null") match
      case ApplyStateError.InvalidPath(path, message)  => s"state path '$path' is invalid: $message"
      case ApplyStateError.ReadFailed(path, message)   => s"state read failed for $path: $message"
      case ApplyStateError.WriteFailed(path, message)  => s"state write failed for $path: $message"
      case ApplyStateError.DecodeFailed(path, message) => s"state decode failed for $path: $message"
      case ApplyStateError.UnsupportedSchema(path, expected, actual) =>
        s"state file $path uses schema version $actual, expected $expected; " +
          "rerun with --reset-state to ignore saved state"
      case ApplyStateError.IncompatibleState(
            path,
            expectedProfileName,
            actualProfileName,
            expectedFingerprint,
            actualFingerprint
          ) =>
        s"state file $path does not match this manifest: expected profile '$expectedProfileName' " +
          s"with fingerprint $expectedFingerprint, found profile '$actualProfileName' with " +
          s"fingerprint $actualFingerprint; rerun with --reset-state to ignore saved state"
    RenderSafety.display(raw, redactions)

/** Serialized apply state tied to a profile name and manifest fingerprint. */
final case class ApplyState(
    schemaVersion: Int,
    profileName: String,
    manifestFingerprint: String,
    tools: Vector[ApplyStateTool]
)

/** Typed status for a single tool in the apply state file. */
enum ApplyStateToolStatus(val value: String):
  case Completed extends ApplyStateToolStatus("completed")
  case Failed    extends ApplyStateToolStatus("failed")

/** Apply-state tool status constructors and JSON codec. */
object ApplyStateToolStatus:

  /** Parse a serialized status, or `None` if the string is not one this version writes. */
  def fromString(value: String): Option[ApplyStateToolStatus] =
    ApplyStateToolStatus.values.find(_.value == value)

  given ReadWriter[ApplyStateToolStatus] = PersistedJson.strictReadWriter(
    readwriter[String].bimap[ApplyStateToolStatus](
      _.value,
      value =>
        fromString(value).getOrElse(
          throw upickle.core.Abort(s"unknown apply state tool status: $value")
        )
    ),
    "apply state tool status"
  )(_ => ())

/** Serialized status for a single tool in the apply state file. */
final case class ApplyStateTool(
    name: ToolName,
    status: ApplyStateToolStatus,
    installDir: Option[String],
    message: Option[String],
    download: Option[UrlProvenance] = None
)

/** Apply-state JSON codecs and constructors. */
object ApplyState:
  /** Current apply-state schema version. */
  val schemaVersion: Int = 1

  /** JSON codec for individual tool state rows. */
  given ReadWriter[ApplyStateTool] =
    PersistedJson.strictReadWriter(macroRW[ApplyStateTool], "apply state tool"): tool =>
      PersistedJson.requireField(tool.name, "name")
      PersistedJson.requireField(tool.status, "status")
      PersistedJson.requireOptionField(tool.installDir, "installDir")
      PersistedJson.requireOptionField(tool.message, "message")
      PersistedJson.requireOptionField(tool.download, "download")

  /** JSON codec for the complete apply state. */
  given ReadWriter[ApplyState] =
    PersistedJson.strictReadWriter(macroRW[ApplyState], "apply state"): state =>
      PersistedJson.requireField(state.profileName, "profileName")
      PersistedJson.requireField(state.manifestFingerprint, "manifestFingerprint")
      PersistedJson.requireVectorElements(state.tools, "tools")

  /** Create an empty state file for a compatible profile and manifest fingerprint. */
  def empty(profileName: String, manifestFingerprint: String): ApplyState = ApplyState(
    schemaVersion,
    profileName,
    manifestFingerprint,
    Vector.empty
  )

/** Boundary for loading and atomically saving apply state. */
trait ApplyStateStore:
  /** Directory that owns relative state filenames. */
  def cwd: Path

  /** Load state if it exists. */
  def load(path: Path): Either[ApplyStateError, Option[ApplyState]]

  /** Persist state atomically where supported by the filesystem. */
  def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit]

/** Apply-state storage constructors. */
object ApplyStateStore:
  /** State store rooted in the process current working directory. */
  def cwd: ApplyStateStore = nio(Path.of("").toAbsolutePath.normalize())

  /** NIO-backed state store rooted in an explicit directory. */
  def nio(directory: Path): ApplyStateStore =
    val validDirectory = Objects.requireNonNull(directory, "state directory must not be null")
    NioApplyStateStore(validDirectory.toAbsolutePath.normalize())

private[core] object ApplyStateStoreOps:

  def load(
      stateStore: ApplyStateStore,
      path: Path
  ): Either[ApplyStateError, Option[ApplyState]] =
    val raw =
      try stateStore.load(path)
      catch
        case NonFatal(error) => Left(ApplyStateError.ReadFailed(path, Diagnostics.describe(error)))
    raw match
      case null       => Left(ApplyStateError.ReadFailed(path, "apply state store returned null"))
      case Left(null) =>
        Left(ApplyStateError.ReadFailed(path, "apply state store returned null error"))
      case Right(null) =>
        Left(ApplyStateError.ReadFailed(path, "apply state store returned null state option"))
      case Right(Some(null)) =>
        Left(ApplyStateError.ReadFailed(path, "apply state store returned null state"))
      case other => other

  def save(
      stateStore: ApplyStateStore,
      path: Path,
      state: ApplyState
  ): Either[ApplyStateError, Unit] =
    val raw: Either[ApplyStateError, Any] =
      try stateStore.save(path, state)
      catch
        case NonFatal(error) => Left(ApplyStateError.WriteFailed(path, Diagnostics.describe(error)))
    raw match
      case null       => Left(ApplyStateError.WriteFailed(path, "apply state store returned null"))
      case Left(null) =>
        Left(ApplyStateError.WriteFailed(path, "apply state store returned null error"))
      case Right(null) =>
        Left(ApplyStateError.WriteFailed(path, "apply state store returned null result"))
      case Right(_)      => Right(())
      case Left(failure) => Left(failure)

private[core] final case class ResolvedStateFile(rawPath: String, resolvedPath: Path)

private[core] object StatePathResolver:

  /** The state file a run uses: `--state` when given, else the profile's `stateFile`. */
  def selected(options: InstallerOptions, plan: ResolvedPlan): Option[String] =
    options.statePath.orElse(plan.policy.stateFile)

  def resolveSelected(
      options: InstallerOptions,
      plan: ResolvedPlan,
      stateStore: ApplyStateStore
  ): Either[ApplyStateError.InvalidPath, Option[ResolvedStateFile]] = selected(options, plan) match
    case None          => Right(None)
    case Some(rawPath) =>
      // State files are intentionally CWD-local filenames only; this prevents a profile or CLI
      // option from writing outside the working directory or targeting an install path.
      resolveInStore(rawPath, stateStore).map(resolvedPath =>
        Some(ResolvedStateFile(rawPath, resolvedPath))
      )

  def resolve(rawPath: String, cwd: Path): Either[ApplyStateError.InvalidPath, Path] =
    for
      path     <- validateAndParse(rawPath)
      resolved <- resolveInCwd(rawPath, path, cwd)
    yield resolved

  def resolveInStore(
      rawPath: String,
      stateStore: ApplyStateStore
  ): Either[ApplyStateError.InvalidPath, Path] =
    for
      path <- validateAndParse(rawPath)
      cwd  <-
        try Right(stateStore.cwd)
        catch case NonFatal(error) => invalid(rawPath, Diagnostics.describe(error))
      resolved <- resolveInCwd(rawPath, path, cwd)
    yield resolved

  private def validateAndParse(rawPath: String): Either[ApplyStateError.InvalidPath, Path] =
    for
      _ <- PathSyntaxRules.validate(rawPath).left
        .map(violation =>
          ApplyStateError.InvalidPath(
            rawPath,
            s"state filename ${violation.message}"
          ): ApplyStateError.InvalidPath
        )
      path <- parsePath(rawPath)
    yield path

  private def parsePath(rawPath: String): Either[ApplyStateError.InvalidPath, Path] =
    try Right(Path.of(rawPath))
    catch case error: InvalidPathException => invalid(rawPath, error.getReason)

  private def resolveInCwd(
      rawPath: String,
      path: Path,
      cwd: Path
  ): Either[ApplyStateError.InvalidPath, Path] =
    if path.isAbsolute then invalid(rawPath, "absolute state paths are not allowed")
    else if rawPath.contains('/') || path.getNameCount != 1 then
      invalid(rawPath, "state path must be a filename in the current working directory")
    else if cwd == null then invalid(rawPath, "state store working directory must not be null")
    else
      try
        val normalizedCwd = cwd.toAbsolutePath.normalize()
        val resolved      = normalizedCwd.resolve(path).normalize()
        if resolved.getParent == normalizedCwd then Right(resolved)
        else invalid(rawPath, "state path must stay in the current working directory")
      catch case NonFatal(error) => invalid(rawPath, Diagnostics.describe(error))

  private def invalid(
      path: String,
      message: String
  ): Either[ApplyStateError.InvalidPath, Path] = Left(ApplyStateError.InvalidPath(path, message))

private[core] final class NioApplyStateStore(val cwd: Path) extends ApplyStateStore:

  def load(path: Path): Either[ApplyStateError, Option[ApplyState]] =
    if path == null then Left(ApplyStateError.ReadFailed(null, "state path must not be null"))
    else
      PersistedJson.load[ApplyState](path, followLinks = false).left.map:
        case PersistedJsonReadError.DecodeFailed(message) =>
          ApplyStateError.DecodeFailed(path, message)
        case PersistedJsonReadError.ReadFailed(message) => ApplyStateError.ReadFailed(path, message)

  def save(path: Path, state: ApplyState): Either[ApplyStateError, Unit] =
    if path == null then Left(ApplyStateError.WriteFailed(null, "state path must not be null"))
    else if state == null then
      Left(ApplyStateError.WriteFailed(path, "apply state must not be null"))
    else
      PersistedJson.writeJsonAtomically(path, state)
        .left.map(message => ApplyStateError.WriteFailed(path, message))
