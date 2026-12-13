package binstaller.core

import binstaller.config.ToolName

import java.util.Objects

/** Expected failure while resolving, building, or saving a lock file. */
enum LockCommandError:
  case ResolutionFailed(error: ResolvePlanError)
  case InspectionFailed(toolName: ToolName, message: String)
  case InvalidPath(path: String, message: String)
  case SaveFailed(error: LockFileError)

/** Rendering helpers used by the legacy lock command projection. */
object LockCommandError:

  /** Render a typed lock failure into script-friendly command lines. */
  def renderLines(
      error: LockCommandError,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Vector[String] = Objects.requireNonNull(error, "error must not be null") match
    case LockCommandError.ResolutionFailed(resolveError) =>
      ResolvePlanError.renderLines(resolveError, redactions)
    case LockCommandError.InspectionFailed(toolName, message) =>
      // The message can quote response headers from the download host, so it is scrubbed too.
      Vector(RenderSafety.display(
        s"lock inspection failed for tool '$toolName': $message",
        redactions
      ))
    case LockCommandError.InvalidPath(path, message) =>
      Vector(RenderSafety.display(s"lock path '$path' is invalid: $message", redactions))
    case LockCommandError.SaveFailed(lockFileError) =>
      Vector(LockFileError.render(lockFileError, redactions))

/** Expected failure before an apply run is allowed to perform side effects. */
enum ApplyPreflightError:
  case SudoSymlinkNotAllowed(toolName: ToolName)

/** Rendering helpers for expected apply preflight failures. */
object ApplyPreflightError:

  /** Render a preflight failure into a concise user-facing line. */
  def render(error: ApplyPreflightError): String = render(error, SensitiveValueRedactions.empty)

  /** Render a preflight failure into a concise scrubbed and redacted user-facing line. */
  def render(error: ApplyPreflightError, redactions: SensitiveValueRedactions): String =
    Objects.requireNonNull(error, "error must not be null") match
      case ApplyPreflightError.SudoSymlinkNotAllowed(toolName) =>
        ToolInstallError.renderSudoSymlinkNotAllowed(toolName, redactions)

/**
 * Expected failure while installing one tool.
 *
 * Every case names the tool it failed for, so that is declared once on the enum rather than
 * recovered afterwards by a match with one arm per case. The parameter is `name` rather than
 * `toolName` because an enum case parameter becomes a val and would clash with the inherited one.
 */
enum ToolInstallError(val toolName: ToolName):

  case DownloadFailed(
      name: ToolName,
      url: String,
      message: String,
      provenance: Option[UrlProvenance] = None
  ) extends ToolInstallError(name)

  case ChecksumMismatch(
      name: ToolName,
      expected: String,
      actual: String,
      source: String,
      suggestion: String
  ) extends ToolInstallError(name)

  case StagingFailed(name: ToolName, message: String) extends ToolInstallError(name)

  case ModeApplicationFailed(name: ToolName, path: String, mode: String, message: String)
      extends ToolInstallError(name)

  case ReplacementFailed(name: ToolName, message: String)       extends ToolInstallError(name)
  case ArchiveExtractionFailed(name: ToolName, message: String) extends ToolInstallError(name)
  case MissingExecutable(name: ToolName, path: String)          extends ToolInstallError(name)

  case SymlinkFailed(name: ToolName, path: String, target: String, message: String)
      extends ToolInstallError(name)

  case SudoSymlinkNotAllowed(name: ToolName) extends ToolInstallError(name)

  case SudoCredentialCanceled(name: ToolName, path: String, target: String)
      extends ToolInstallError(name)

  case SudoCredentialsUnavailable(name: ToolName, path: String, target: String, message: String)
      extends ToolInstallError(name)

/** Rendering and inspection helpers for install failures. */
object ToolInstallError:

  private val messageKey: String    = "message"
  private val pathKey: String       = "path"
  private val targetKey: String     = "target"
  private val credentialKey: String = "credential"

  private val appsDirPermissionsSuggestion: String =
    "check free space and write permissions on the appsDir parent directory"

  /** Render an install failure with terminal safety and redaction applied. */
  def render(
      error: ToolInstallError,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): String = Objects.requireNonNull(error, "error must not be null") match
    case ToolInstallError.DownloadFailed(toolName, url, message, provenance) =>
      val validProvenance = Objects.requireNonNull(provenance, "provenance must not be null")
      detailBlock(
        summary = s"download: $url: $message",
        toolName = toolName,
        details = Vector("url" -> url, messageKey -> message) ++
          UrlProvenance.redirectDetailPairs("download", validProvenance),
        suggestion = "check the URL resolves and the release asset exists; " +
          "run `binstaller plan` to see the resolved URL",
        redactions = redactions
      )
    case ToolInstallError.ChecksumMismatch(toolName, expected, actual, source, suggestion) =>
      detailBlock(
        summary = s"checksum: sha256 expected $expected, got $actual",
        toolName = toolName,
        details = Vector(
          "expected sha256" -> expected,
          "actual sha256"   -> actual,
          "checksum source" -> source
        ),
        suggestion = suggestion,
        redactions = redactions
      )
    case ToolInstallError.StagingFailed(toolName, message) => detailBlock(
        summary = s"staging: $message",
        toolName = toolName,
        details = Vector(messageKey -> message),
        suggestion = appsDirPermissionsSuggestion,
        redactions = redactions
      )
    case ToolInstallError.ModeApplicationFailed(toolName, path, mode, message) => detailBlock(
        summary = s"mode: $mode for $path: $message",
        toolName = toolName,
        details = Vector(pathKey -> path, "mode" -> mode, messageKey -> message),
        suggestion = "check the mode is a four-digit octal string and the staged file exists",
        redactions = redactions
      )
    case ToolInstallError.ReplacementFailed(toolName, message) => detailBlock(
        summary = s"replacement: $message",
        toolName = toolName,
        details = Vector(messageKey -> message),
        suggestion = appsDirPermissionsSuggestion,
        redactions = redactions
      )
    case ToolInstallError.ArchiveExtractionFailed(toolName, message) => detailBlock(
        summary = s"archive extraction: $message",
        toolName = toolName,
        details = Vector(messageKey -> message),
        suggestion = "check spec.plan[].spec.download.archive.type matches the artifact " +
          "and that its file and directory mappings exist inside it",
        redactions = redactions
      )
    case ToolInstallError.MissingExecutable(toolName, path) => detailBlock(
        summary = s"verify executable: missing $path",
        toolName = toolName,
        details = Vector("expected path" -> path),
        suggestion = "check spec.plan[].spec.executables[].path matches the layout inside " +
          "the downloaded artifact",
        redactions = redactions
      )
    case ToolInstallError.SymlinkFailed(toolName, path, target, message) => detailBlock(
        summary = s"symlink: $path -> $target: $message",
        toolName = toolName,
        details = Vector(pathKey -> path, targetKey -> target, messageKey -> message),
        suggestion = "check the symlink destination directory exists and is writable, " +
          "or set sudo: true with spec.policy.allowSudoSymlinks: true",
        redactions = redactions
      )
    case ToolInstallError.SudoSymlinkNotAllowed(_) =>
      RenderSafety.display(sudoSymlinkNotAllowedReason, redactions)
    case ToolInstallError.SudoCredentialCanceled(toolName, path, target) => detailBlock(
        summary = s"sudo credentials canceled for $path -> $target",
        toolName = toolName,
        details = Vector(pathKey -> path, targetKey -> target, credentialKey -> "canceled"),
        suggestion = "re-run in an interactive terminal and enter the sudo password",
        redactions = redactions
      )
    case ToolInstallError.SudoCredentialsUnavailable(toolName, path, target, message) =>
      detailBlock(
        summary = s"sudo credentials unavailable for $path -> $target",
        toolName = toolName,
        details = Vector(pathKey -> path, targetKey -> target, credentialKey -> message),
        suggestion = "re-run from an interactive terminal, or pre-authorize sudo before " +
          "running binstaller",
        redactions = redactions
      )

  private val sudoSymlinkNotAllowedReason: String =
    "sudo symlinks are not allowed by policy.allowSudoSymlinks"

  /** The one spelling of the sudo-symlink policy refusal, shared with [[ApplyPreflightError]]. */
  private[core] def renderSudoSymlinkNotAllowed(
      toolName: ToolName,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): String =
    val validToolName = Objects.requireNonNull(toolName, "toolName must not be null")
    RenderSafety.display(s"failed $validToolName: $sudoSymlinkNotAllowedReason", redactions)

  private def detailBlock(
      summary: String,
      toolName: ToolName,
      details: Vector[(String, String)],
      suggestion: String,
      redactions: SensitiveValueRedactions
  ): String =
    val validToolName = Objects.requireNonNull(toolName, "toolName must not be null")
    val entries       = ("tool" -> validToolName.value) +: details :+ ("suggestion" -> suggestion)
    val lines         = summary +: entries.map((name, value) => s"  $name: $value")
    RenderSafety.displayLines(lines, redactions).mkString("\n")
