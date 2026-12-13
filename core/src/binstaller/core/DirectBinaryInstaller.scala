package binstaller.core

import binstaller.config.SymlinkPrivilege

import java.net.http.HttpClient
import java.util.Objects
import scala.util.Using

/** Installer that applies resolved direct-binary and archive-backed tools. */
final class DirectBinaryInstaller(
    downloadClient: BinaryDownloadClient,
    fileSystem: InstallFileSystem,
    commandExecutor: CommandExecutor = CommandExecutor.process,
    sudoCredentials: SudoCredentialProvider = SudoCredentialProvider.unavailable
):
  val _ = Objects.requireNonNull(downloadClient, "downloadClient must not be null")
  val _ = Objects.requireNonNull(fileSystem, "fileSystem must not be null")
  val _ = Objects.requireNonNull(commandExecutor, "commandExecutor must not be null")
  val _ = Objects.requireNonNull(sudoCredentials, "sudoCredentials must not be null")

  private val preparer    = ToolArtifactPreparer(downloadClient, fileSystem)
  private val finalizer   = ToolInstallFinalizer(fileSystem, commandExecutor, sudoCredentials)
  private val coordinator = ToolApplyCoordinator(preparer, finalizer, fileSystem)

  /**
   * Install every tool in an already-resolved plan and render terminal result lines.
   *
   * Core-internal (tests/helpers): it consumes a [[ResolvedPlan]] directly and therefore skips the
   * PlanResolver appsDir-containment validation that the production ingest path enforces. Not part
   * of the public boundary — go through [[BinaryInstallerService]] instead.
   */
  private[core] def installPlan(
      plan: ResolvedPlan,
      verboseOutput: VerboseOutput = VerboseOutput.Disabled,
      progressObserver: BinaryDownloadProgressObserver = BinaryDownloadProgressObserver.none
  ): InstallerResult = installPlanWithContext(
    plan,
    ApplyRunContext(
      policy = plan.policy,
      redactions = plan.redactions,
      verboseOutput = verboseOutput,
      eventContext =
        InstallerEventContext.start(InstallerEventObserver.fromDownloadProgress(progressObserver))
    )
  )

  private[core] def installPlanWithContext(
      plan: ResolvedPlan,
      context: ApplyRunContext
  ): InstallerResult = coordinator.executePlan(plan, context)

  /**
   * Install a single tool without sudo symlink support. Core-internal (tests/helpers): it takes a
   * [[ResolvedTool]] directly and so bypasses the PlanResolver appsDir-containment validation the
   * production path enforces; not part of the public boundary.
   */
  private[core] def installTool(
      tool: ResolvedTool
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    val policy = ResolvedPolicy.restricted(tool.installDir)
    if tool.symlinks.exists(_.privilege == SymlinkPrivilege.Sudo) then
      Left(ToolInstallError.SudoSymlinkNotAllowed(tool.name))
    else
      val eventContext = InstallerEventContext.start(InstallerEventObserver.none)
      val options      = ToolPrepareOptions(
        appsDir = policy.appsDir,
        verboseOutput = VerboseOutput.Disabled,
        redactions = SensitiveValueRedactions.empty,
        eventContext = eventContext,
        forceInstalled = ForceInstalled.Enabled,
        tracker = ToolPreparationTracker.noop
      )
      preparer.downloadAndStage(tool, options).flatMap:
        case (staged, provenance) => finalizer.completePreparedTool(
            policy,
            tool,
            staged,
            provenance,
            eventContext,
            SensitiveValueRedactions.empty
          )

/** Constructors and managed-resource scopes for [[DirectBinaryInstaller]]. */
object DirectBinaryInstaller:

  /**
   * Production installer wired to JDK downloads, NIO staging, and bounded process execution.
   *
   * Prefer [[useDefault]] or [[BinaryInstaller.useDefault]] when deterministic `HttpClient` cleanup
   * matters.
   */
  def default: DirectBinaryInstaller =
    DirectBinaryInstaller(BinaryDownloadClient.jdk, NioInstallFileSystem, CommandExecutor.process)

  /**
   * Production installer wired with an explicit sudo credential boundary.
   *
   * Prefer [[useDefault]] or [[BinaryInstaller.useDefault]] when deterministic `HttpClient` cleanup
   * matters.
   */
  def default(sudoCredentials: SudoCredentialProvider): DirectBinaryInstaller =
    val validCredentials =
      Objects.requireNonNull(sudoCredentials, "sudoCredentials must not be null")
    DirectBinaryInstaller(
      BinaryDownloadClient.jdk,
      NioInstallFileSystem,
      CommandExecutor.process,
      validCredentials
    )

  /**
   * Use a default production installer backed by a lazily-allocated `HttpClient` closed
   * deterministically after `use`.
   */
  def useDefault[A](use: DirectBinaryInstaller => A): A =
    useDefault(SudoCredentialProvider.unavailable)(use)

  /**
   * Use a production installer with explicit sudo credentials backed by a lazily-allocated
   * `HttpClient` closed deterministically after `use`.
   */
  def useDefault[A](sudoCredentials: SudoCredentialProvider)(use: DirectBinaryInstaller => A): A =
    val validCredentials =
      Objects.requireNonNull(sudoCredentials, "sudoCredentials must not be null")
    val validUse = Objects.requireNonNull(use, "use must not be null")
    useWithHttpClientFactory(validCredentials, () => RuntimeHttpClient.create())(validUse)

  private[core] def useWithHttpClientFactory[A](
      sudoCredentials: SudoCredentialProvider,
      createHttpClient: () => HttpClient
  )(use: DirectBinaryInstaller => A): A =
    val validCredentials =
      Objects.requireNonNull(sudoCredentials, "sudoCredentials must not be null")
    val validUse = Objects.requireNonNull(use, "use must not be null")
    Using.resource(LazyManagedHttpClient(createHttpClient)): managedClient =>
      validUse(
        DirectBinaryInstaller(
          JdkBinaryDownloadClient.lazyClient(() => managedClient.acquire()),
          NioInstallFileSystem,
          CommandExecutor.process,
          validCredentials
        )
      )
