package binstaller.core

import java.util.Objects

/**
 * The entry point to binstaller's core. Start here.
 *
 * Everything a caller needs is four commands, each taking an [[InstallerOptions]] describing which
 * manifest to read and how to behave, and each returning an [[InstallerResult]] with the rendered
 * output lines and a typed run status:
 *
 *   - [[plan]] resolves the manifest and renders what would happen. It writes nothing.
 *   - [[apply]] performs the install.
 *   - [[versions]] reports the resolved version of each tool, and a newer one where known.
 *   - [[lock]] resolves the manifest and writes reproducible lock metadata.
 *
 * `plan` and `apply` each have a `WithEvents` variant ([[planWithEvents]], [[applyWithEvents]])
 * taking an [[InstallerEventObserver]]. The plain forms are those variants with a no-op observer.
 * Use a `WithEvents` form to drive progress output: core emits renderer-agnostic lifecycle events
 * and never decides how they are displayed, which is what keeps terminal formatting out of the
 * install logic. [[applyWithProgress]] is a narrower convenience for callers that only care about
 * download progress.
 *
 * For production embedded use, start with [[BinaryInstaller.useDefault]], [[BinaryInstaller.use]],
 * or [[BinaryInstaller.useWith]], which share one lazily-allocated JDK HTTP client across
 * resolution, download, and lock inspection and close it deterministically when the callback
 * finishes. Use [[BinaryInstaller.use]] with [[BinaryInstallerConfig]] (or
 * [[BinaryInstaller.useWith]]) when substituting non-HTTP boundaries (state store, lock-file store,
 * resolution options, profile source, filesystem, command executor, sudo credentials, or download
 * limits) with managed HTTP lifecycle. Use `BinaryInstallerService.resolving(...)` when supplying
 * custom HTTP clients or an injected [[DirectBinaryInstaller]] (for example in tests).
 */
trait BinaryInstallerService:

  /** Render a script-friendly install plan without events. */
  def plan(options: InstallerOptions): InstallerResult =
    planWithEvents(options, InstallerEventObserver.none)

  /** Render a plan while emitting renderer-agnostic lifecycle events. */
  def planWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult

  /** Apply a plan without progress or lifecycle observers. */
  def apply(options: InstallerOptions): InstallerResult =
    applyWithEvents(options, InstallerEventObserver.none)

  /** Apply a plan while adapting download-only progress observers. */
  def applyWithProgress(
      options: InstallerOptions,
      progressObserver: BinaryDownloadProgressObserver
  ): InstallerResult = applyWithEvents(
    options,
    InstallerEventObserver.fromDownloadProgress(progressObserver)
  )

  /** Apply a plan while emitting renderer-agnostic lifecycle events. */
  def applyWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult

  /** Resolve and render the configured version sources. */
  def versions(options: InstallerOptions): InstallerResult

  /** Resolve and write a reproducible lock file without applying tools. */
  def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult

/** Constructors for production and test service implementations. */
object BinaryInstallerService:

  /**
   * Create the production resolving service with the default installer and cwd state store.
   *
   * Defers allocating an unmanaged `HttpClient` via [[DirectBinaryInstaller.default]] until the
   * first download; prefer [[BinaryInstaller.useDefault]] or [[BinaryInstaller.use]] with
   * [[BinaryInstallerConfig]] when deterministic HTTP client cleanup matters.
   */
  def resolving(httpTextClient: HttpTextClient): BinaryInstaller =
    val validHttpTextClient =
      Objects.requireNonNull(httpTextClient, "httpTextClient must not be null")
    resolving(validHttpTextClient, DirectBinaryInstaller.default)

  /**
   * Create a resolving service with explicit resolution inputs, primarily for deterministic
   * host-platform tests.
   *
   * Defers allocating an unmanaged `HttpClient` via [[DirectBinaryInstaller.default]] until the
   * first download; prefer [[BinaryInstaller.use]] with [[BinaryInstallerConfig]] when
   * deterministic HTTP client cleanup matters.
   */
  def resolving(
      httpTextClient: HttpTextClient,
      resolutionOptions: ResolutionOptions
  ): BinaryInstaller =
    val validHttpTextClient =
      Objects.requireNonNull(httpTextClient, "httpTextClient must not be null")
    val validResolutionOptions =
      Objects.requireNonNull(resolutionOptions, "resolutionOptions must not be null")
    resolving(
      validHttpTextClient,
      DirectBinaryInstaller.default,
      resolutionOptions = validResolutionOptions
    )

  /**
   * Create the production resolving service with explicit sudo credential handling.
   *
   * Defers allocating an unmanaged `HttpClient` via [[DirectBinaryInstaller.default]] until the
   * first download; prefer [[BinaryInstaller.useDefault]] or [[BinaryInstaller.use]] with
   * [[BinaryInstallerConfig]] when deterministic HTTP client cleanup matters.
   */
  def resolving(
      httpTextClient: HttpTextClient,
      sudoCredentials: SudoCredentialProvider
  ): BinaryInstaller =
    val validHttpTextClient =
      Objects.requireNonNull(httpTextClient, "httpTextClient must not be null")
    val validCredentials =
      Objects.requireNonNull(sudoCredentials, "sudoCredentials must not be null")
    resolving(validHttpTextClient, DirectBinaryInstaller.default(validCredentials))

  /**
   * Create a resolving service with an injected installer and optionally-overridden state, lock
   * metadata, lock-file storage, host-platform, and manifest-source boundaries.
   *
   * Every default reproduces the production wiring without eagerly allocating an unmanaged
   * `HttpClient` (the default `metadataClient` opens and closes its own `HttpClient` per call). For
   * production use with a single shared managed `HttpClient`, prefer [[BinaryInstaller.use]] with
   * [[BinaryInstallerConfig]]. `profileSource = ProfileSource.yamlText(...)` lets a test drive a
   * whole command from an in-memory manifest, without a temporary directory.
   */
  def resolving(
      httpTextClient: HttpTextClient,
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore = ApplyStateStore.cwd,
      metadataClient: BinaryMetadataClient = BinaryMetadataClient.lazyScopedJdk,
      lockFileStore: LockFileStore = LockFileStore.nio,
      resolutionOptions: ResolutionOptions = ResolutionOptions.fromEnvironment(),
      profileSource: ProfileSource = ProfileSource.yamlFile
  ): BinaryInstaller = ResolvingBinaryInstallerService(
    Objects.requireNonNull(httpTextClient, "httpTextClient must not be null"),
    Objects.requireNonNull(resolutionOptions, "resolutionOptions must not be null"),
    Objects.requireNonNull(installer, "installer must not be null"),
    Objects.requireNonNull(stateStore, "stateStore must not be null"),
    Objects.requireNonNull(metadataClient, "metadataClient must not be null"),
    Objects.requireNonNull(lockFileStore, "lockFileStore must not be null"),
    Objects.requireNonNull(profileSource, "profileSource must not be null")
  )
