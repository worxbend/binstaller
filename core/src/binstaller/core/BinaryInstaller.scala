package binstaller.core

import java.net.http.HttpClient
import java.util.Objects
import scala.util.Using

/** Typed embedded API for plan resolution and lock creation. */
trait BinaryInstaller extends BinaryInstallerService:

  /** Resolve and select a plan without rendering it or performing writes. */
  def plan(request: PlanRequest): Either[ResolvePlanError, ResolvedPlan]

  /** Resolve, build, and save a lock file, returning the exact saved values. */
  def lock(request: LockRequest): Either[LockCommandError, LockReport]

/**
 * Immutable, binary-evolution-safe runtime configuration for [[BinaryInstaller.use]].
 *
 * Non-case class with a private constructor so future optional boundaries can be introduced via
 * additive `with*` methods without altering existing JVM method descriptors. Start from
 * [[BinaryInstallerConfig.default]] and chain only the boundaries you want to customize.
 */
final class BinaryInstallerConfig private (
    val sudoCredentials: SudoCredentialProvider,
    val stateStore: ApplyStateStore,
    val lockFileStore: LockFileStore,
    val resolutionOptions: ResolutionOptions,
    val profileSource: ProfileSource,
    val fileSystem: InstallFileSystem,
    val commandExecutor: CommandExecutor,
    val downloadLimits: BinaryDownloadLimits
):
  val _ = Objects.requireNonNull(sudoCredentials, "sudoCredentials must not be null")
  val _ = Objects.requireNonNull(stateStore, "stateStore must not be null")
  val _ = Objects.requireNonNull(lockFileStore, "lockFileStore must not be null")
  val _ = Objects.requireNonNull(resolutionOptions, "resolutionOptions must not be null")
  val _ = Objects.requireNonNull(profileSource, "profileSource must not be null")
  val _ = Objects.requireNonNull(fileSystem, "fileSystem must not be null")
  val _ = Objects.requireNonNull(commandExecutor, "commandExecutor must not be null")
  val _ = Objects.requireNonNull(downloadLimits, "downloadLimits must not be null")

  /** Return a copy configured with `sudoCredentials`. */
  def withSudoCredentials(sudoCredentials: SudoCredentialProvider): BinaryInstallerConfig =
    copy(sudoCredentials = sudoCredentials)

  /** Return a copy configured with `stateStore`. */
  def withStateStore(stateStore: ApplyStateStore): BinaryInstallerConfig =
    copy(stateStore = stateStore)

  /** Return a copy configured with `lockFileStore`. */
  def withLockFileStore(lockFileStore: LockFileStore): BinaryInstallerConfig =
    copy(lockFileStore = lockFileStore)

  /** Return a copy configured with `resolutionOptions`. */
  def withResolutionOptions(resolutionOptions: ResolutionOptions): BinaryInstallerConfig =
    copy(resolutionOptions = resolutionOptions)

  /** Return a copy configured with `profileSource`. */
  def withProfileSource(profileSource: ProfileSource): BinaryInstallerConfig =
    copy(profileSource = profileSource)

  /** Return a copy configured with `fileSystem`. */
  def withFileSystem(fileSystem: InstallFileSystem): BinaryInstallerConfig =
    copy(fileSystem = fileSystem)

  /** Return a copy configured with `commandExecutor`. */
  def withCommandExecutor(commandExecutor: CommandExecutor): BinaryInstallerConfig =
    copy(commandExecutor = commandExecutor)

  /** Return a copy configured with `downloadLimits`. */
  def withDownloadLimits(downloadLimits: BinaryDownloadLimits): BinaryInstallerConfig =
    copy(downloadLimits = downloadLimits)

  private def copy(
      sudoCredentials: SudoCredentialProvider = this.sudoCredentials,
      stateStore: ApplyStateStore = this.stateStore,
      lockFileStore: LockFileStore = this.lockFileStore,
      resolutionOptions: ResolutionOptions = this.resolutionOptions,
      profileSource: ProfileSource = this.profileSource,
      fileSystem: InstallFileSystem = this.fileSystem,
      commandExecutor: CommandExecutor = this.commandExecutor,
      downloadLimits: BinaryDownloadLimits = this.downloadLimits
  ): BinaryInstallerConfig = new BinaryInstallerConfig(
    sudoCredentials,
    stateStore,
    lockFileStore,
    resolutionOptions,
    profileSource,
    fileSystem,
    commandExecutor,
    downloadLimits
  )

  override def equals(other: Any): Boolean = other match
    case that: BinaryInstallerConfig => sudoCredentials == that.sudoCredentials &&
      stateStore == that.stateStore &&
      lockFileStore == that.lockFileStore &&
      resolutionOptions == that.resolutionOptions &&
      profileSource == that.profileSource &&
      fileSystem == that.fileSystem &&
      commandExecutor == that.commandExecutor &&
      downloadLimits == that.downloadLimits
    case _ => false

  override def hashCode(): Int = (
    sudoCredentials,
    stateStore,
    lockFileStore,
    resolutionOptions,
    profileSource,
    fileSystem,
    commandExecutor,
    downloadLimits
  ).hashCode()

  override def toString: String =
    s"BinaryInstallerConfig(sudoCredentials=$sudoCredentials, stateStore=$stateStore, " +
      s"lockFileStore=$lockFileStore, resolutionOptions=$resolutionOptions, " +
      s"profileSource=$profileSource, fileSystem=$fileSystem, " +
      s"commandExecutor=$commandExecutor, downloadLimits=$downloadLimits)"

/** Constructors for [[BinaryInstallerConfig]]. */
object BinaryInstallerConfig:

  /** Production defaults capturing the current working directory and environment allowlist. */
  def default: BinaryInstallerConfig = create(
    sudoCredentials = SudoCredentialProvider.unavailable,
    stateStore = ApplyStateStore.cwd,
    lockFileStore = LockFileStore.nio,
    resolutionOptions = ResolutionOptions.fromEnvironment(),
    profileSource = ProfileSource.yamlFile,
    fileSystem = InstallFileSystem.nio,
    commandExecutor = CommandExecutor.process,
    downloadLimits = BinaryDownloadLimits.default
  )

  private[core] def create(
      sudoCredentials: SudoCredentialProvider,
      stateStore: ApplyStateStore,
      lockFileStore: LockFileStore,
      resolutionOptions: ResolutionOptions,
      profileSource: ProfileSource,
      fileSystem: InstallFileSystem,
      commandExecutor: CommandExecutor,
      downloadLimits: BinaryDownloadLimits
  ): BinaryInstallerConfig = new BinaryInstallerConfig(
    sudoCredentials = sudoCredentials,
    stateStore = stateStore,
    lockFileStore = lockFileStore,
    resolutionOptions = resolutionOptions,
    profileSource = profileSource,
    fileSystem = fileSystem,
    commandExecutor = commandExecutor,
    downloadLimits = downloadLimits
  )

/** Resource-owning production entry point for the typed embedded API. */
object BinaryInstaller:

  /**
   * Use a production installer backed by one lazily-allocated shared JDK HTTP client.
   *
   * The installer and its HTTP runtime remain valid for the complete synchronous callback. The
   * underlying `HttpClient` is instantiated on the first actual HTTP request (so offline plans and
   * fully-skipped runs allocate zero HTTP resources), closed deterministically after the callback
   * returns or throws, and fails closed if accessed after scope exit.
   */
  def useDefault[A](use: BinaryInstaller => A): A =
    useDefault(SudoCredentialProvider.unavailable)(use)

  /**
   * Use a production installer backed by one lazily-allocated shared JDK HTTP client and an
   * explicit sudo credential boundary.
   *
   * The shared HTTP client is closed deterministically after `use` returns or throws.
   */
  def useDefault[A](sudoCredentials: SudoCredentialProvider)(use: BinaryInstaller => A): A =
    BinaryInstaller.use(BinaryInstallerConfig.default.withSudoCredentials(sudoCredentials))(use)

  /**
   * Use a production installer configured by an immutable [[BinaryInstallerConfig]] and backed by
   * one lazily-allocated shared JDK HTTP client.
   *
   * Prefer this over [[useWith]] for reusable DI wiring and binary-compatible evolution across
   * releases.
   */
  def use[A](config: BinaryInstallerConfig)(use: BinaryInstaller => A): A =
    val validConfig = Objects.requireNonNull(config, "config must not be null")
    val validUse    = Objects.requireNonNull(use, "use must not be null")
    useWithHttpClientFactory(validConfig, () => RuntimeHttpClient.create())(validUse)

  /**
   * Use a production installer backed by one lazily-allocated shared JDK HTTP client with
   * customizable runtime boundaries.
   *
   * Every parameter defaults to the production wiring so callers can override only the boundaries
   * they need while sharing one deterministically closed `HttpClient` across resolution, download,
   * and lock inspection.
   */
  def useWith[A](
      sudoCredentials: SudoCredentialProvider = SudoCredentialProvider.unavailable,
      stateStore: ApplyStateStore = ApplyStateStore.cwd,
      lockFileStore: LockFileStore = LockFileStore.nio,
      resolutionOptions: ResolutionOptions = ResolutionOptions.fromEnvironment(),
      profileSource: ProfileSource = ProfileSource.yamlFile,
      fileSystem: InstallFileSystem = InstallFileSystem.nio,
      commandExecutor: CommandExecutor = CommandExecutor.process,
      downloadLimits: BinaryDownloadLimits = BinaryDownloadLimits.default
  )(use: BinaryInstaller => A): A =
    val config = BinaryInstallerConfig.create(
      sudoCredentials = sudoCredentials,
      stateStore = stateStore,
      lockFileStore = lockFileStore,
      resolutionOptions = resolutionOptions,
      profileSource = profileSource,
      fileSystem = fileSystem,
      commandExecutor = commandExecutor,
      downloadLimits = downloadLimits
    )
    BinaryInstaller.use(config)(use)

  private[core] def useWithHttpClientFactory[A](
      config: BinaryInstallerConfig,
      createHttpClient: () => HttpClient
  )(use: BinaryInstaller => A): A =
    val validConfig = Objects.requireNonNull(config, "config must not be null")
    val validUse    = Objects.requireNonNull(use, "use must not be null")
    Using.resource(LazyManagedHttpClient(createHttpClient)): managedClient =>
      val clientProvider = () => managedClient.acquire()
      val installer      = DirectBinaryInstaller(
        JdkBinaryDownloadClient.lazyClient(clientProvider, limits = validConfig.downloadLimits),
        validConfig.fileSystem,
        validConfig.commandExecutor,
        validConfig.sudoCredentials
      )
      validUse(BinaryInstallerService.resolving(
        JdkHttpTextClient.lazyClient(clientProvider),
        installer,
        stateStore = validConfig.stateStore,
        metadataClient =
          JdkBinaryMetadataClient.lazyClient(clientProvider, limits = validConfig.downloadLimits),
        lockFileStore = validConfig.lockFileStore,
        resolutionOptions = validConfig.resolutionOptions,
        profileSource = validConfig.profileSource
      ))
