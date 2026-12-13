package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.Sha256Digest
import binstaller.config.ToolName

import java.nio.file.Path
import java.util.Objects

/** Whether plan or apply should require a compatible lock file. */
enum LockedApplyMode:
  case Enabled, Disabled

/** Helpers for converting CLI flags into locked-apply mode. */
object LockedApplyMode:
  /** Convert a boolean CLI flag into [[LockedApplyMode]]. */
  def fromFlag(value: Boolean): LockedApplyMode = if value then Enabled else Disabled

/** Validated lock metadata visible to plan renderers. */
final case class LockedApplyProvenance(path: Path, tools: Map[ToolName, LockFileTool])

/** Validated lock provenance paired with the parsed SHA-256 digests produced during validation. */
private[core] final case class ValidatedLockApply(
    provenance: LockedApplyProvenance,
    digests: Map[ToolName, Sha256Digest]
):

  /**
   * Pin each tool that the manifest leaves without a checksum to its locked digest.
   *
   * A tool with its own checksum keeps it. Lock validation already proved the locked digest equal,
   * and the tool's own source says where the value came from.
   */
  def applyTo(prepared: PreparedPlan): PreparedPlan =
    prepared.copy(plan = prepared.plan.copy(tools = prepared.plan.tools.map: tool =>
      if tool.download.checksum.nonEmpty then tool
      else
        digests.get(tool.name).fold(tool): digest =>
          val checksum = ResolvedChecksum(
            ChecksumAlgorithm.Sha256,
            digest,
            ResolvedChecksumSource.Locked(provenance.path)
          )
          tool.copy(download = tool.download.copy(checksum = Some(checksum)))))

/** Expected locked-apply gate failure. */
enum LockedApplyError:
  case LockFile(error: LockFileError)
  case Incompatible(path: Path, message: String)

/** Rendering helpers for locked-apply failures. */
object LockedApplyError:

  /** Render a locked-apply failure into concise user-facing lines. */
  def renderLines(
      error: LockedApplyError,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Vector[String] = Objects.requireNonNull(error, "error must not be null") match
    case LockedApplyError.LockFile(lockError) => Vector(LockFileError.render(lockError, redactions))
    case LockedApplyError.Incompatible(path, message) =>
      Vector(RenderSafety.display(s"locked apply refused by $path: $message", redactions))
