package binstaller.core

import binstaller.config.BinaryDistributionProfile
import binstaller.config.ConfigLoadError
import binstaller.config.Diagnostics

import java.nio.file.Path
import java.util.Objects
import scala.util.Try
import scala.util.control.NonFatal

private[core] final case class InstallerRunStatistics(installed: Int, failed: Int, skipped: Int)

private[core] object InstallerRunStatistics:

  def fromResult(result: InstallerResult): InstallerRunStatistics =
    var installed = 0
    var failed    = 0
    result.terminalResults.foreach:
      case _: TerminalToolResult.Completed => installed += 1
      case _: TerminalToolResult.Failed    => failed += 1
    InstallerRunStatistics(installed = installed, failed = failed, skipped = result.skippedTools)

private[core] final class ResolvingBinaryInstallerService(
    httpTextClient: HttpTextClient,
    resolutionOptions: ResolutionOptions,
    installer: DirectBinaryInstaller,
    stateStore: ApplyStateStore,
    metadataClient: BinaryMetadataClient,
    lockFileStore: LockFileStore,
    profileSource: ProfileSource
) extends BinaryInstaller:

  private final case class PreparedEventedRun(
      prepared: PreparedPlan,
      stateFile: Option[ResolvedStateFile],
      safeStatePath: Option[String],
      lockedProvenance: Option[LockedApplyProvenance]
  )

  def plan(request: PlanRequest): Either[ResolvePlanError, ResolvedPlan] =
    val validRequest   = Objects.requireNonNull(request, "request must not be null")
    val validSelection = PlanResolver.requireValidSelection(
      validRequest.selection,
      "request.selection"
    )
    resolveSelectedPreparedPlan(validRequest.profile, validSelection).map(_.plan)

  def lock(request: LockRequest): Either[LockCommandError, LockReport] =
    val validRequest   = Objects.requireNonNull(request, "request must not be null")
    val validSelection = PlanResolver.requireValidSelection(
      validRequest.selection,
      "request.selection"
    )
    runLock(
      LockFileBuilder.validateOutputPath(validRequest.outputPath),
      resolveSelectedPreparedPlan(validRequest.profile, validSelection)
    )

  def planWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult =
    val validOptions  = validateEventedOptions(options)
    val validObserver = Objects.requireNonNull(eventObserver, "eventObserver must not be null")
    executeEventedRun(validOptions, validObserver): (run, _) =>
      PlanRenderer.render(run.prepared.plan, run.stateFile.map(_.rawPath), run.lockedProvenance)

  def applyWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult =
    val validOptions  = validateEventedOptions(options)
    val validObserver = Objects.requireNonNull(eventObserver, "eventObserver must not be null")
    executeEventedRun(validOptions, validObserver): (run, eventContext) =>
      StatefulApplyRunner.runWithResolvedState(
        validOptions,
        run.prepared,
        run.stateFile,
        installer,
        stateStore,
        eventContext
      )

  def versions(options: InstallerOptions): InstallerResult =
    val validOptions = validateSelectionOptions(options)
    resolveSelectedPreparedPlan(validOptions).fold(
      renderError,
      VersionsReportRenderer.render(_, httpTextClient)
    )

  def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult =
    val validOptions     = validateSelectionOptions(options)
    val validLockOptions = Objects.requireNonNull(lockOptions, "lockOptions must not be null")
    runLock(
      LockFileBuilder.parseOutputPath(validLockOptions.outputPath),
      resolveSelectedPreparedPlan(validOptions)
    ).fold(
      renderLockCommandError,
      LockReportRenderer.render(_, resolutionOptions.redactions)
    )

  private def validateSelectionOptions(options: InstallerOptions): InstallerOptions =
    val valid = Objects.requireNonNull(options, "options must not be null")
    val _     = PlanResolver.requireValidSelection(valid.selection, "options.selection")
    valid

  private def validateEventedOptions(options: InstallerOptions): InstallerOptions =
    val valid = validateSelectionOptions(options)
    val _     = Objects.requireNonNull(valid.statePath, "options.statePath must not be null")
    val _     = Objects.requireNonNull(valid.lockedApply, "options.lockedApply must not be null")
    val _     = Objects.requireNonNull(valid.resetState, "options.resetState must not be null")
    val _ = Objects.requireNonNull(valid.verboseOutput, "options.verboseOutput must not be null")
    val _ =
      Objects.requireNonNull(valid.applyParallelism, "options.applyParallelism must not be null")
    val _ = Objects.requireNonNull(valid.forceInstalled, "options.forceInstalled must not be null")
    valid

  private def executeEventedRun(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  )(execute: (PreparedEventedRun, InstallerEventContext) => InstallerResult): InstallerResult =
    val eventContext = InstallerEventContext.start(eventObserver)
    prepareEventedRun(options, eventContext) match
      case Left(failure) => failure
      case Right(run)    =>
        val result = execute(run, eventContext)
        emitSummary(result, run.safeStatePath, eventContext)
        result

  private def prepareEventedRun(
      options: InstallerOptions,
      eventContext: InstallerEventContext
  ): Either[InstallerResult, PreparedEventedRun] =
    eventContext.emit(InstallerEvent.ResolvingStarted(
      RenderSafety.display(
        Option(options.configPath).getOrElse("<null>"),
        resolutionOptions.redactions
      ),
      _
    ))
    // Parse --locked lockPath before manifest resolution (zero network I/O on invalid paths),
    // and validate state path before the lock gate (which downloads every selected artifact).
    for
      parsedLockPath <- parseLockPathIfRequested(options)
        .left.map(error => failed(renderLockCommandError(error), eventContext))
      prepared <- resolveSelectedPreparedPlan(options)
        .left.map(error => failed(renderError(error), eventContext))
      stateFile <- validatedStatePath(options, prepared.plan)
        .left.map(error => failed(renderStateError(error), eventContext))
      validatedLock <- validateLockIfRequested(parsedLockPath, prepared)
        .left.map(error => failed(renderLockedApplyError(error), eventContext))
    yield
      val lockedPrepared = validatedLock.fold(prepared)(_.applyTo(prepared))
      val safeStatePath  =
        stateFile.map(file => RenderSafety.display(file.rawPath, lockedPrepared.plan.redactions))
      eventContext.emit(InstallerEvent.PlanReady(
        lockedPrepared.plan.tools.map(_.name),
        safeStatePath,
        _
      ))
      PreparedEventedRun(
        lockedPrepared,
        stateFile,
        safeStatePath,
        validatedLock.map(_.provenance)
      )

  private def resolveSelectedPreparedPlan(
      options: InstallerOptions
  ): Either[ResolvePlanError, PreparedPlan] =
    prepare(loadProfile(options.configPath), options.selection)

  private def resolveSelectedPreparedPlan(
      profileInput: ProfileInput,
      selection: ToolSelection
  ): Either[ResolvePlanError, PreparedPlan] = prepare(loadProfile(profileInput), selection)

  private def loadProfile(
      configPath: String
  ): Either[ConfigLoadError, BinaryDistributionProfile] = loadProfileBoundary(
    profileSource.load(configPath),
    profileLoadError(configPath, _)
  )

  private def loadProfile(
      profileInput: ProfileInput
  ): Either[ConfigLoadError, BinaryDistributionProfile] = loadProfileBoundary(
    profileSource.load(profileInput),
    profileLoadError(profileInput, _)
  )

  private def loadProfileBoundary(
      load: => Either[ConfigLoadError, BinaryDistributionProfile],
      failure: String => ConfigLoadError
  ): Either[ConfigLoadError, BinaryDistributionProfile] =
    val raw =
      try load
      catch case NonFatal(error) => Left(failure(Diagnostics.describe(error)))
    raw match
      case null        => Left(failure("profile source returned null"))
      case Left(null)  => Left(failure("profile source returned null error"))
      case Right(null) => Left(failure("profile source returned null profile"))
      case other       => other

  private def profileLoadError(
      configPath: String,
      message: String
  ): ConfigLoadError = Option(configPath)
    .flatMap(raw => Try(Path.of(raw)).toOption)
    .fold(ConfigLoadError.ParseFailed(message))(path =>
      ConfigLoadError.ReadFailed(path, message)
    )

  private def profileLoadError(profileInput: ProfileInput, message: String): ConfigLoadError =
    profileInput match
      case ProfileInput.File(path) if path != null => ConfigLoadError.ReadFailed(path, message)
      case ProfileInput.File(_) | ProfileInput.Yaml(_) | null =>
        ConfigLoadError.ParseFailed(message)

  private def prepare(
      loadedProfile: Either[ConfigLoadError, BinaryDistributionProfile],
      selection: ToolSelection
  ): Either[ResolvePlanError, PreparedPlan] = loadedProfile match
    case Left(error)    => Left(ResolvePlanError.ConfigLoadFailed(error))
    case Right(profile) =>
      PlanResolver.resolve(profile, resolutionOptions, httpTextClient, selection).map: plan =>
        PreparedPlan(
          profile,
          profile.metadata.name,
          ManifestFingerprint.profile(profile),
          plan
        )

  private def runLock(
      validatedOutputPath: Either[LockCommandError.InvalidPath, Path],
      resolvePlan: => Either[ResolvePlanError, PreparedPlan]
  ): Either[LockCommandError, LockReport] =
    for
      outputPath <- validatedOutputPath
      prepared   <- resolvePlan.left.map(LockCommandError.ResolutionFailed.apply)
      report     <- LockFileBuilder.writeLock(prepared, outputPath, metadataClient, lockFileStore)
    yield report

  // Checked before the lock gate, which downloads every selected artifact.
  private def validatedStatePath(
      options: InstallerOptions,
      plan: ResolvedPlan
  ): Either[ApplyStateError.InvalidPath, Option[ResolvedStateFile]] =
    StatePathResolver.resolveSelected(options, plan, stateStore)

  private def renderStateError(error: ApplyStateError): InstallerResult = InstallerResult(
    Vector(ApplyStateError.render(error, resolutionOptions.redactions)),
    InstallerRunStatus.Failed
  )

  /** Emit the run summary for a failed run and return its rendered result unchanged. */
  private def failed(
      result: InstallerResult,
      eventContext: InstallerEventContext
  ): InstallerResult =
    emitSummary(result, stateFilePath = None, eventContext)
    result

  private def emitSummary(
      result: InstallerResult,
      stateFilePath: Option[String],
      eventContext: InstallerEventContext
  ): Unit =
    val statistics = InstallerRunStatistics.fromResult(result)
    eventContext.emit(elapsedTime =>
      InstallerEvent.Summary(
        result.status,
        installed = statistics.installed,
        failed = statistics.failed,
        skipped = statistics.skipped,
        stateFilePath = stateFilePath,
        elapsedTime = elapsedTime,
        versionTransitions = result.versionTransitions
      )
    )

  // The resolved plan's redactions are a copy of resolutionOptions.redactions, so the options
  // field redacts error surfaces even on paths where resolution failed and no plan exists.
  private def renderError(error: ResolvePlanError): InstallerResult = InstallerResult(
    ResolvePlanError.renderLines(error, resolutionOptions.redactions),
    InstallerRunStatus.Failed
  )

  private def renderLockCommandError(error: LockCommandError): InstallerResult = InstallerResult(
    LockCommandError.renderLines(error, resolutionOptions.redactions),
    InstallerRunStatus.Failed
  )

  private def parseLockPathIfRequested(
      options: InstallerOptions
  ): Either[LockCommandError, Option[Path]] = options.lockedApply match
    case LockedApplyMode.Disabled => Right(None)
    case LockedApplyMode.Enabled  => LockFileBuilder.parseOutputPath(options.lockPath).map(Some(_))

  private def validateLockIfRequested(
      parsedLockPath: Option[Path],
      prepared: PreparedPlan
  ): Either[LockedApplyError, Option[ValidatedLockApply]] = parsedLockPath match
    case None       => Right(None)
    case Some(path) => LockedApplyValidator
        .validate(prepared, path, lockFileStore, metadataClient)
        .map(Some(_))

  private def renderLockedApplyError(error: LockedApplyError): InstallerResult = InstallerResult(
    LockedApplyError.renderLines(error, resolutionOptions.redactions),
    InstallerRunStatus.Failed
  )
