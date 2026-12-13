package binstaller.core

import binstaller.config.ToolName

import java.nio.file.Path
import java.util.Objects
import upickle.default.*

import binstaller.core.ToolNameCodec.given

/** Expected failure while loading, decoding, or writing a lock file. */
enum LockFileError:
  case Missing(path: Path)
  case ReadFailed(path: Path, message: String)
  case DecodeFailed(path: Path, message: String)
  case WriteFailed(path: Path, message: String)

/** Rendering helpers for lock-file failures. */
object LockFileError:

  /** Render a lock-file failure into a concise scrubbed user-facing line. */
  def render(error: LockFileError): String = render(error, SensitiveValueRedactions.empty)

  /** Render a lock-file failure into a concise scrubbed and redacted user-facing line. */
  def render(error: LockFileError, redactions: SensitiveValueRedactions): String =
    val raw = Objects.requireNonNull(error, "error must not be null") match
      case LockFileError.Missing(path) =>
        s"lock file $path is missing; run `binstaller lock --config <file>` first or omit --locked"
      case LockFileError.ReadFailed(path, message)   => s"lock read failed for $path: $message"
      case LockFileError.DecodeFailed(path, message) => s"lock decode failed for $path: $message"
      case LockFileError.WriteFailed(path, message)  => s"lock write failed for $path: $message"
    RenderSafety.display(raw, redactions)

/** Serialized lock file tied to one profile and manifest fingerprint. */
final case class LockFile(
    schemaVersion: Int,
    profileName: String,
    manifestFingerprint: String,
    tools: Vector[LockFileTool]
)

/** Serialized lock metadata for one resolved tool. */
final case class LockFileTool(
    name: ToolName,
    resolvedVersion: Option[String],
    versionProvenance: Option[UrlProvenance],
    downloadProvenance: UrlProvenance,
    sizeBytes: Option[Long],
    checksum: Option[LockFileChecksum],
    dynamicSource: Boolean
)

/**
 * Where a locked checksum came from.
 *
 * The three fields describing a discovery source can only ever be populated together, so they
 * belong to that case rather than to the record. Previously the lock file carried `source` as a
 * free string alongside three nullable siblings, and `summary` counted the states by comparing
 * string literals — a typo there silently reports zero of a category rather than failing.
 */
enum LockedChecksumSource:

  /** Pinned by the manifest author. */
  @upickle.implicits.key("configured")
  case Configured

  /** Fetched from a discovery source published alongside the artifact. */
  @upickle.implicits.key("discovered")
  case Discovered(url: String, file: String, provenance: UrlProvenance)

  /** Observed by downloading the artifact while writing the lock file. */
  @upickle.implicits.key("inspected")
  case Inspected

/** JSON codec for [[LockedChecksumSource]]. */
object LockedChecksumSource:

  private val baseReadWriter: ReadWriter[LockedChecksumSource] =
    ReadWriter.derived[LockedChecksumSource]

  given ReadWriter[LockedChecksumSource] =
    PersistedJson.strictReadWriter(baseReadWriter, "checksum source")(requireValid)

  private[core] def requireValid(source: LockedChecksumSource): Unit = source match
    case LockedChecksumSource.Discovered(url, file, provenance) =>
      PersistedJson.requireField(url, "url")
      PersistedJson.requireField(file, "file")
      PersistedJson.requireField(provenance, "provenance")
    case LockedChecksumSource.Configured | LockedChecksumSource.Inspected => ()

/** Serialized checksum metadata copied from the manifest or a typed discovery source. */
final case class LockFileChecksum(
    algorithm: String,
    value: String,
    source: LockedChecksumSource
)

/** Lock-file checksum constructors and summaries. */
object LockFileChecksum:

  /** Build a checksum entry pinned by the manifest author. */
  def apply(algorithm: String, value: String): LockFileChecksum =
    LockFileChecksum(algorithm, value, LockedChecksumSource.Configured)

  /** Build a checksum entry observed by downloading the artifact. */
  def inspected(algorithm: String, value: String): LockFileChecksum =
    LockFileChecksum(algorithm, value, LockedChecksumSource.Inspected)

  /** Convert resolved checksum provenance into lock-file metadata. */
  def fromResolved(checksum: ResolvedChecksum): LockFileChecksum =
    val validChecksum  = Objects.requireNonNull(checksum, "checksum must not be null")
    val validAlgorithm =
      Objects.requireNonNull(validChecksum.algorithm, "checksum.algorithm must not be null")
    val validValue  = Objects.requireNonNull(validChecksum.value, "checksum.value must not be null")
    val validSource =
      Objects.requireNonNull(validChecksum.source, "checksum.source must not be null")
    val lockedSource = validSource match
      case ResolvedChecksumSource.Configured => LockedChecksumSource.Configured
      case ResolvedChecksumSource.Discovered(url, file, provenance) =>
        val validProvenance =
          Objects.requireNonNull(provenance, "checksum.source.provenance must not be null")
        LockedChecksumSource.Discovered(url, file, validProvenance.withoutRedirectQueries)
      // A lock-pinned digest stands in for a manifest that declares none, which is the case
      // `lock` records as inspected.
      case ResolvedChecksumSource.Locked(_) => LockedChecksumSource.Inspected
    LockFileChecksum(validAlgorithm.value, validValue.value, lockedSource)

  /** Summarize checksum states across lock-file tools. */
  def summary(tools: Vector[LockFileTool]): String =
    val validTools = Objects.requireNonNull(tools, "tools must not be null")
    var configured = 0
    var discovered = 0
    var inspected  = 0
    var missing    = 0
    validTools.foreach: tool =>
      checksumSourceOf(tool) match
        case None                                     => missing += 1
        case Some(LockedChecksumSource.Configured)    => configured += 1
        case Some(_: LockedChecksumSource.Discovered) => discovered += 1
        case Some(LockedChecksumSource.Inspected)     => inspected += 1
    // `missing` is always 0 for a lock `binstaller lock` wrote, which records an inspected digest
    // when the manifest pins none. Still counted because the persisted field is optional, so a
    // lock file edited by hand can lack it.
    s"configured $configured, discovered $discovered, inspected $inspected, missing $missing"

  private def checksumSourceOf(tool: LockFileTool): Option[LockedChecksumSource] =
    val validTool     = Objects.requireNonNull(tool, "tools must not contain null entries")
    val validChecksum = Objects.requireNonNull(validTool.checksum, "tool.checksum must not be null")
    validChecksum.map: checksum =>
      val nonNull = Objects.requireNonNull(checksum, "tool.checksum must not contain null")
      Objects.requireNonNull(nonNull.source, "checksum.source must not be null")

/** Lock-file JSON codecs and constructors. */
object LockFile:
  /** Current lock-file schema version. */
  val schemaVersion: Int = 1

  /** JSON codec for checksum metadata. */
  given ReadWriter[LockFileChecksum] =
    PersistedJson.strictReadWriter(macroRW[LockFileChecksum], "lock checksum")(requireValidChecksum)

  /** JSON codec for tool lock entries. */
  given ReadWriter[LockFileTool] =
    PersistedJson.strictReadWriter(macroRW[LockFileTool], "lock tool")(requireValidTool)

  /** JSON codec for complete lock files. */
  given ReadWriter[LockFile] =
    PersistedJson.strictReadWriter(macroRW[LockFile], "lock file")(requireValidLockFile)

  private[core] def validateStructure(lockFile: LockFile): Either[String, LockFile] =
    try
      if lockFile == null then throw upickle.core.Abort("expected lock file, found null")
      requireValidLockFile(lockFile)
      lockFile.tools.foreach(requireValidToolTree)
      Right(lockFile)
    catch case error: upickle.core.Abort => Left(error.getMessage)

  private def requireValidChecksum(checksum: LockFileChecksum): Unit =
    PersistedJson.requireField(checksum.algorithm, "algorithm")
    PersistedJson.requireField(checksum.value, "value")
    PersistedJson.requireField(checksum.source, "source")

  private def requireValidTool(tool: LockFileTool): Unit =
    PersistedJson.requireField(tool.name, "name")
    PersistedJson.requireOptionField(tool.resolvedVersion, "resolvedVersion")
    PersistedJson.requireOptionField(tool.versionProvenance, "versionProvenance")
    PersistedJson.requireField(tool.downloadProvenance, "downloadProvenance")
    PersistedJson.requireOptionField(tool.sizeBytes, "sizeBytes")
    PersistedJson.requireOptionField(tool.checksum, "checksum")

  private def requireValidLockFile(lockFile: LockFile): Unit =
    PersistedJson.requireField(lockFile.profileName, "profileName")
    PersistedJson.requireField(lockFile.manifestFingerprint, "manifestFingerprint")
    PersistedJson.requireVectorElements(lockFile.tools, "tools")

  private def requireValidToolTree(tool: LockFileTool): Unit =
    requireValidTool(tool)
    tool.versionProvenance.foreach(PortBoundary.requireValidProvenance)
    PortBoundary.requireValidProvenance(tool.downloadProvenance)
    tool.checksum.foreach: checksum =>
      requireValidChecksum(checksum)
      LockedChecksumSource.requireValid(checksum.source)
      checksum.source match
        case LockedChecksumSource.Discovered(_, _, provenance) =>
          PortBoundary.requireValidProvenance(provenance)
        case LockedChecksumSource.Configured | LockedChecksumSource.Inspected => ()

/**
 * Boundary for loading and atomically saving lock files.
 *
 * Core normalizes lock-file paths via `toAbsolutePath.normalize()` before calling [[load]] and
 * [[save]], so implementations keyed by `Path` (such as in-memory test stores) observe consistent
 * keys across `lock` and `--locked` `plan`/`apply`.
 */
trait LockFileStore:
  /** Load a lock file from a normalized absolute path. */
  def load(path: Path): Either[LockFileError, LockFile]

  /** Persist a lock file atomically to a normalized absolute path where supported. */
  def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit]

/** Lock-file storage constructors. */
object LockFileStore:
  /** NIO-backed lock-file storage. */
  def nio: LockFileStore = NioLockFileStore

private[core] object LockFileStoreOps:

  def load(lockFileStore: LockFileStore, normalized: Path): Either[LockFileError, LockFile] =
    PortBoundary
      .invoke("lock file store", "lock file", LockFileError.ReadFailed(normalized, _))(
        lockFileStore.load(normalized)
      )
      .flatMap: lockFile =>
        LockFile.validateStructure(lockFile).left.map(LockFileError.DecodeFailed(normalized, _))

  def save(
      lockFileStore: LockFileStore,
      normalized: Path,
      lockFile: LockFile
  ): Either[LockFileError, Unit] = PortBoundary.invokeUnit(
    "lock file store",
    LockFileError.WriteFailed(normalized, _)
  )(lockFileStore.save(normalized, lockFile))

private[core] object NioLockFileStore extends LockFileStore:

  def load(path: Path): Either[LockFileError, LockFile] =
    if path == null then Left(LockFileError.ReadFailed(null, "lock path must not be null"))
    else
      val normalized = path.toAbsolutePath.normalize()
      PersistedJson.load[LockFile](normalized) match
        case Left(PersistedJsonReadError.DecodeFailed(message)) =>
          Left(LockFileError.DecodeFailed(normalized, message))
        case Left(PersistedJsonReadError.ReadFailed(message)) =>
          Left(LockFileError.ReadFailed(normalized, message))
        case Right(Some(lockFile)) => Right(lockFile)
        case Right(None)           => Left(LockFileError.Missing(normalized))

  def save(path: Path, lockFile: LockFile): Either[LockFileError, Unit] =
    if path == null then Left(LockFileError.WriteFailed(null, "lock path must not be null"))
    else
      val normalized = path.toAbsolutePath.normalize()
      if !PersistedJson.namesFilePath(path, normalized) then
        Left(LockFileError.WriteFailed(normalized, PersistedJson.pathMustNameFileMessage))
      else if lockFile == null then
        Left(LockFileError.WriteFailed(normalized, "lock file must not be null"))
      else
        PersistedJson.writeJsonAtomically(normalized, lockFile)
          .left.map(message => LockFileError.WriteFailed(normalized, message))
