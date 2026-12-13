package binstaller.core

import binstaller.config.ArchiveSpec
import binstaller.config.ChecksumAlgorithm
import binstaller.config.ConfigLoadError
import binstaller.config.ExecutableMode
import binstaller.config.HostVocabulary
import binstaller.config.InstallPolicy
import binstaller.config.PolicyMode
import binstaller.config.PolicyOverride
import binstaller.config.Sha256Digest
import binstaller.config.ToolName
import binstaller.config.SymlinkPrivilege
import binstaller.config.ValidationError

import java.nio.file.Path
import java.util.Objects

/**
 * Variable-resolution inputs and display redaction policy for manifest resolution.
 *
 * `hostPlatform` has no default on purpose. It decides which `when:` selectors match, so a
 * defaulted value would let a caller silently bind the JVM's ambient OS and architecture while
 * appearing to specify its inputs — and a plan that quietly depends on the machine that resolved it
 * is a plan that behaves differently in CI than on a laptop.
 */
final case class ResolutionOptions(
    runtimeVariables: Map[String, String],
    redactions: SensitiveValueRedactions,
    hostPlatform: HostPlatform
):

  override def toString: String =
    val effectiveRedactions =
      if redactions == null then SensitiveValueRedactions.empty else redactions
    val safeVars = RenderSafety.formatSortedMap(runtimeVariables): (name, value) =>
      val safeName =
        if name == null then "<null>"
        else RenderSafety.terminalLine(name, effectiveRedactions)
      val rendered =
        if name == null || SensitiveValueRedactions.isSensitiveName(name) then
          RenderSafety.redactedPlaceholder
        else RenderSafety.terminalLine(value, effectiveRedactions)
      s"$safeName -> $rendered"
    val safeHostPlatform =
      if hostPlatform == null then "null"
      else RenderSafety.terminalLine(hostPlatform.toString, effectiveRedactions)
    s"ResolutionOptions(runtimeVariables=$safeVars, redactions=$redactions, hostPlatform=$safeHostPlatform)"

/** Resolution option constructors. */
object ResolutionOptions:

  /** Build options from explicit runtime variables and derive sensitive-value redactions. */
  def apply(
      runtimeVariables: Map[String, String],
      hostPlatform: HostPlatform
  ): ResolutionOptions = ResolutionOptions(
    runtimeVariables,
    SensitiveValueRedactions.fromRuntimeVariables(runtimeVariables),
    hostPlatform
  )

  /**
   * Build options from a deliberately small, non-secret environment allowlist. Arbitrary process
   * environment values are not exposed to manifest URL interpolation.
   *
   * This is the one function that reads ambient process state: the environment allowlist and the
   * host OS/architecture are both detected here and nowhere else.
   */
  def fromEnvironment(): ResolutionOptions = ResolutionOptions(
    sys.env.view.filterKeys(RuntimeTemplateEnvironment.allowed).toMap,
    HostPlatform.current
  )

private[core] object RuntimeTemplateEnvironment:

  val allowed: Set[String] = Set(
    "HOME",
    "USER",
    "LOGNAME",
    "SHELL",
    "XDG_CACHE_HOME",
    "XDG_CONFIG_HOME",
    "XDG_DATA_HOME"
  )

/**
 * Host OS family and CPU architecture used to evaluate manifest `when` selectors.
 *
 * Prefer [[HostPlatform.current]] or [[HostPlatform.normalized]] to store canonical names. Direct
 * construction with raw aliases (such as `x86_64`, `aarch64`, or `macos`) is also supported and
 * normalized during selector matching.
 */
final case class HostPlatform(osFamily: String, architecture: String)

/** Host-platform detection and normalization. */
object HostPlatform:

  /** Detect the current JVM host using stable manifest-facing names. */
  def current: HostPlatform = normalized(
    System.getProperty("os.name", "unknown"),
    System.getProperty("os.arch", "unknown")
  )

  /** Build a host platform with normalized OS family and CPU architecture names. */
  def normalized(osFamily: String, architecture: String): HostPlatform =
    HostPlatform(normalizeOs(osFamily), normalizeArchitecture(architecture))

  private val whitespaceRun = "\\s+".r

  /** Normalize common operating-system aliases. */
  def normalizeOs(value: String): String =
    if value == null then ""
    else
      HostVocabulary.hostOsFamily(value)
        .getOrElse(whitespaceRun.replaceAllIn(value.trim.toLowerCase(java.util.Locale.ROOT), "-"))

  /** Normalize common CPU architecture aliases. */
  def normalizeArchitecture(value: String): String =
    if value == null then ""
    else HostVocabulary.architecture(value).getOrElse(value.trim.toLowerCase(java.util.Locale.ROOT))

/** Resolved install plan after interpolation, version lookup, and validation. */
final case class ResolvedPlan(
    policy: ResolvedPolicy,
    tools: Vector[ResolvedTool],
    redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
):

  override def toString: String =
    val effectiveRedactions =
      if redactions == null then SensitiveValueRedactions.empty else redactions
    val safePolicy =
      if policy == null then "null"
      else RenderSafety.terminalLine(policy.toString, effectiveRedactions)
    val safeTools =
      if tools == null then "null"
      else RenderSafety.terminalLine(tools.toString, effectiveRedactions)
    val safeRedactions = if redactions == null then "null" else redactions.toString
    s"ResolvedPlan(policy=$safePolicy, tools=$safeTools, redactions=$safeRedactions)"

/**
 * Resolved profile-wide policy used by apply execution.
 *
 * No field has a default. The allowances are *derived* from `mode` plus the manifest's explicit
 * overrides by `ManifestPolicy.allowance`, so a default would let a caller assemble a fully
 * permissive policy without `mode` ever being consulted — an object in a state the derivation
 * cannot produce. Build one with [[ResolvedPolicy.fromManifest]] or [[ResolvedPolicy.restricted]].
 */
final case class ResolvedPolicy(
    appsDir: String,
    stateFile: Option[String],
    allowSudoSymlinks: PolicyOverride,
    continueOnError: PolicyOverride,
    mode: PolicyMode,
    allowDynamicLatestUrls: PolicyAllowance,
    allowMissingChecksums: PolicyAllowance
)

/** Constructors for resolved policy. */
object ResolvedPolicy:

  /** Derive the effective policy from a decoded manifest policy block. */
  def fromManifest(
      appsDir: String,
      stateFile: Option[String],
      policy: InstallPolicy
  ): ResolvedPolicy =
    val validPolicy = Objects.requireNonNull(policy, "policy must not be null")
    val validMode   = Objects.requireNonNull(validPolicy.mode, "policy.mode must not be null")
    val validAllowSudoSymlinks = Objects.requireNonNull(
      validPolicy.allowSudoSymlinks,
      "policy.allowSudoSymlinks must not be null"
    )
    val validContinueOnError = Objects.requireNonNull(
      validPolicy.continueOnError,
      "policy.continueOnError must not be null"
    )
    val validDynamicLatestUrls = requirePolicyOverrideOption(
      validPolicy.allowDynamicLatestUrls,
      "policy.allowDynamicLatestUrls"
    )
    val validMissingChecksums = requirePolicyOverrideOption(
      validPolicy.allowMissingChecksums,
      "policy.allowMissingChecksums"
    )
    ResolvedPolicy(
      appsDir,
      stateFile,
      validAllowSudoSymlinks,
      validContinueOnError,
      validMode,
      ManifestPolicy.allowance(validMode, validDynamicLatestUrls),
      ManifestPolicy.allowance(validMode, validMissingChecksums)
    )

  private def requirePolicyOverrideOption(
      value: Option[PolicyOverride],
      fieldName: String
  ): Option[PolicyOverride] =
    val valid = Objects.requireNonNull(value, s"$fieldName must not be null")
    valid match
      case Some(overrideValue) =>
        val _ = Objects.requireNonNull(overrideValue, s"$fieldName must not contain null")
        valid
      case None => valid

  /**
   * The most restrictive policy: strict mode, nothing allowed, no sudo, no continue-on-error.
   *
   * For call sites that install a single already-resolved tool and must not inherit permissions
   * from a manifest they never read.
   *
   * Note: `appsDir` is set to `installDir` itself here, a shape `containmentErrors` rejects for
   * manifest-driven plans. That is deliberate and exempt: a restricted policy governs one tool that
   * was already resolved outside plan validation, so there is no sibling tool the apps root could
   * swallow, and the containment rule never runs against this policy.
   */
  def restricted(installDir: String): ResolvedPolicy = ResolvedPolicy(
    installDir,
    None,
    allowSudoSymlinks = PolicyOverride.Disabled,
    continueOnError = PolicyOverride.Disabled,
    mode = PolicyMode.Strict,
    allowDynamicLatestUrls = PolicyAllowance.Rejected,
    allowMissingChecksums = PolicyAllowance.Rejected
  )

/** Effective allow/reject decision after applying a manifest policy profile and overrides. */
enum PolicyAllowance:
  case Allowed, Rejected

/** One resolved binary tool ready for rendering or execution. */
final case class ResolvedTool(
    name: ToolName,
    description: Option[String],
    version: ResolvedVersion,
    installDir: String,
    createDirectories: Vector[String],
    download: ResolvedDownload,
    executables: Vector[ResolvedExecutable],
    symlinks: Vector[ResolvedSymlink]
)

/** Tool version after resolution. */
enum ResolvedVersion:
  case Concrete(value: String, provenance: Option[UrlProvenance] = None)
  case DynamicLatestUrl(note: Option[String])

  /** Whether this version comes from a dynamic latest-URL source. */
  def isDynamicLatestUrl: Boolean = this match
    case ResolvedVersion.DynamicLatestUrl(_) => true
    case ResolvedVersion.Concrete(_, _)      => false

/** Rendering helpers for resolved versions. */
object ResolvedVersion:

  /** Render a resolved version for CLI display. */
  def render(version: ResolvedVersion): String =
    Objects.requireNonNull(version, "version must not be null") match
      case ResolvedVersion.Concrete(value, _)  => value
      case ResolvedVersion.DynamicLatestUrl(_) => "dynamic latest-url"

/** Resolved download fields after interpolation and URL validation. */
final case class ResolvedDownload(
    url: String,
    filename: String,
    checksum: Option[ResolvedChecksum],
    archive: Option[ResolvedArchive]
)

/** Resolved checksum value paired with its provenance for rendering, locking, and diagnostics. */
final case class ResolvedChecksum(
    algorithm: ChecksumAlgorithm,
    value: Sha256Digest,
    source: ResolvedChecksumSource
)

/** How a checksum entered the resolved plan. */
enum ResolvedChecksumSource:
  case Configured

  /**
   * Checksum fetched from a discovery source published alongside the artifact in the same release.
   * This is trust-on-first-use: it catches corruption or truncation in transit but is not an
   * independent integrity guarantee, since anyone who can publish the artifact can publish a
   * matching digest. Prefer a [[Configured]] checksum pinned by the manifest author.
   */
  case Discovered(url: String, file: String, provenance: UrlProvenance)

  /**
   * Digest taken from the lock file at `lockPath` for a tool whose manifest declares no checksum.
   * `--locked` pins it, so the artifact is verified against the value `lock` recorded.
   */
  case Locked(lockPath: Path)

/** Rendering helpers for resolved checksum provenance. */
object ResolvedChecksum:

  /** Render the checksum source for user-facing diagnostics. */
  def sourceDescription(checksum: ResolvedChecksum): String =
    sourceDescription(checksum, SensitiveValueRedactions.empty)

  /** Render the checksum source for user-facing diagnostics with redactions and terminal safety. */
  def sourceDescription(
      checksum: ResolvedChecksum,
      redactions: SensitiveValueRedactions
  ): String =
    val description = requireChecksumSource(checksum) match
      case ResolvedChecksumSource.Configured                        => "configured in manifest"
      case ResolvedChecksumSource.Discovered(url, file, provenance) =>
        s"discovered from $url for $file" +
          UrlProvenance.redirectSuffix(Option(provenance), redactions) +
          "; trust-on-first-use: fetched from the same release, not independent integrity"
      case ResolvedChecksumSource.Locked(lockPath) => s"pinned by lock file $lockPath"
    RenderSafety.terminalLine(description, redactions)

  /** What to do about a mismatch: the advice names the file that holds the expected digest. */
  def mismatchSuggestion(checksum: ResolvedChecksum): String = requireChecksumSource(checksum) match
    case ResolvedChecksumSource.Configured | ResolvedChecksumSource.Discovered(_, _, _) =>
      "verify the downloaded artifact before updating the manifest checksum"
    case ResolvedChecksumSource.Locked(_) =>
      "verify the downloaded artifact before updating the lock file with `binstaller lock`"

  private def requireChecksumSource(checksum: ResolvedChecksum): ResolvedChecksumSource =
    val validChecksum = Objects.requireNonNull(checksum, "checksum must not be null")
    Objects.requireNonNull(validChecksum.source, "checksum.source must not be null")

/** Resolved archive mappings paired with the original archive declaration. */
final case class ResolvedArchive(
    original: ArchiveSpec,
    files: Vector[ResolvedExtractMapping],
    directories: Vector[ResolvedExtractMapping]
)

/** Resolved archive source to install-target mapping. */
final case class ResolvedExtractMapping(from: String, to: String)

/** Resolved executable path and optional manifest mode. */
final case class ResolvedExecutable(path: String, mode: Option[ExecutableMode])

/** Resolved symlink path, target, and privilege boundary. */
final case class ResolvedSymlink(path: String, target: String, privilege: SymlinkPrivilege)

/** Expected failure while loading, resolving, or selecting a plan. */
enum ResolvePlanError:
  case ConfigLoadFailed(error: ConfigLoadError)
  case ValidationFailed(errors: Vector[ValidationError])
  case SelectionFailed(messages: Vector[String])

/** Rendering helpers for plan-resolution failures. */
object ResolvePlanError:

  /** Render resolution failures into scrubbed user-facing lines. */
  def renderLines(
      error: ResolvePlanError,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Vector[String] = Objects.requireNonNull(error, "error must not be null") match
    case ResolvePlanError.ConfigLoadFailed(loadError) =>
      renderConfigLoadError(loadError, redactions)
    case ResolvePlanError.ValidationFailed(errors) =>
      val validErrors = Objects.requireNonNull(errors, "errors must not be null")
      validErrors.map: validationError =>
        val validError =
          Objects.requireNonNull(validationError, "errors must not contain null entries")
        RenderSafety.display(s"${validError.path}: ${validError.message}", redactions)
    case ResolvePlanError.SelectionFailed(messages) =>
      val validMessages = Objects.requireNonNull(messages, "messages must not be null")
      validMessages.map: message =>
        val validMessage = Objects.requireNonNull(message, "messages must not contain null entries")
        RenderSafety.display(s"selection: $validMessage", redactions)

  private def renderConfigLoadError(
      error: ConfigLoadError,
      redactions: SensitiveValueRedactions
  ): Vector[String] = RenderSafety.displayLines(ConfigLoadError.renderLines(error), redactions)
