package binstaller.core

import scala.util.Using

/** Typed embedded API for plan resolution and lock creation. */
trait BinaryInstaller extends BinaryInstallerService:

  /** Resolve and select a plan without rendering it or performing writes. */
  def plan(request: PlanRequest): Either[ResolvePlanError, ResolvedPlan]

  /** Resolve, build, and save a lock file, returning the exact saved values. */
  def lock(request: LockRequest): Either[LockCommandError, LockReport]

/** Resource-owning production entry point for the typed embedded API. */
object BinaryInstaller:

  /**
   * Use a production installer backed by one shared JDK HTTP client.
   *
   * The installer and its HTTP runtime remain valid for the complete synchronous callback. The
   * client is closed after the callback returns or throws, and the callback result or failure is
   * propagated unchanged.
   */
  def useDefault[A](use: BinaryInstaller => A): A =
    useDefault(SudoCredentialProvider.unavailable)(use)

  /**
   * Use a production installer backed by one shared JDK HTTP client and an explicit sudo credential
   * boundary.
   *
   * The shared HTTP client is closed deterministically after `use` returns or throws.
   */
  def useDefault[A](sudoCredentials: SudoCredentialProvider)(use: BinaryInstaller => A): A =
    useWith(sudoCredentials = sudoCredentials)(use)

  /**
   * Use a production installer backed by one shared JDK HTTP client with customizable runtime
   * boundaries.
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
  )(use: BinaryInstaller => A): A = Using.resource(RuntimeHttpClient.create()): httpClient =>
    val installer = DirectBinaryInstaller(
      JdkBinaryDownloadClient(httpClient, downloadLimits),
      fileSystem,
      commandExecutor,
      sudoCredentials
    )
    use(BinaryInstallerService.resolving(
      JdkHttpTextClient(httpClient),
      installer,
      stateStore = stateStore,
      metadataClient = JdkBinaryMetadataClient(httpClient, limits = downloadLimits),
      lockFileStore = lockFileStore,
      resolutionOptions = resolutionOptions,
      profileSource = profileSource
    ))
