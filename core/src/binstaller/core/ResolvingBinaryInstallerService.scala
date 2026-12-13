package binstaller.core

import java.nio.file.Path

private[core] final case class InstallerRunStatistics(installed: Int, failed: Int, skipped: Int)

private[core] object InstallerRunStatistics:

  def fromResult(result: InstallerResult): InstallerRunStatistics =
    var installed = 0
    var failed    = 0
    result.terminalResults.foreach:
      case _: TerminalToolResult.Completed => installed += 1
      case _: TerminalToolResult.Failed    => failed += 1
    InstallerRunStatistics(installed = installed, failed = failed, skipped = result.skippedTools)

private[core] enum LegacyLockValidationError:
  case InvalidPath(error: LockCommandError)
  case ValidationFailed(error: LockedApplyError)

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
      statePath: Option[String],
      safeStatePath: Option[String],
      lockedProvenance: Option[LockedApplyProvenance]
  )

  def plan(request: PlanRequest): Either[ResolvePlanError, ResolvedPlan] =
    resolveSelectedPreparedPlan(request.profile, request.selection).map(_.plan)

  def lock(request: LockRequest): Either[LockCommandError, LockReport] =
    for
      outputPath <- validateLockOutputPath(request.outputPath)
      prepared   <- resolveSelectedPreparedPlan(request.profile, request.selection)
        .left
        .map(LockCommandError.ResolutionFailed.apply)
      report <- writeLock(prepared, outputPath)
    yield report

  def planWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult = executeEventedRun(options, eventObserver): (run, _) =>
    PlanRenderer.render(run.prepared.plan, run.statePath, run.lockedProvenance)

  def applyWithEvents(
      options: InstallerOptions,
      eventObserver: InstallerEventObserver
  ): InstallerResult = executeEventedRun(options, eventObserver): (run, eventContext) =>
    StatefulApplyRunner.run(options, run.prepared, installer, stateStore, eventContext)

  def versions(options: InstallerOptions): InstallerResult =
    resolveSelectedPreparedPlan(options).fold(
      renderError,
      VersionsReportRenderer.render(_, httpTextClient)
    )

  def lock(options: InstallerOptions, lockOptions: LockOptions): InstallerResult =
    val result =
      for
        parsedPath <- LegacyPathParser
          .parse(lockOptions.outputPath)
          .left
          .map(invalid => LockCommandError.InvalidPath(invalid.path, invalid.message))
        outputPath <- validateLockOutputPath(parsedPath)
        prepared   <- resolveSelectedPreparedPlan(options)
          .left
          .map(LockCommandError.ResolutionFailed.apply)
        report <- writeLock(prepared, outputPath)
      yield report
    result.fold(
      renderLockCommandError,
      LockReportRenderer.render(_, resolutionOptions.redactions)
    )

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
      RenderSafety.display(options.configPath, resolutionOptions.redactions),
      _
    ))
    // Both plan and apply validate the state path before the lock gate, which downloads every
    // selected artifact; sharing one pipeline keeps the two commands from drifting apart.
    for
      prepared <- resolveSelectedPreparedPlan(options)
        .left.map(error => failed(renderError(error), eventContext))
      statePath <- validatedStatePath(options, prepared.plan)
        .left.map(error => failed(renderStateError(error), eventContext))
      validatedLock <- validateLockIfRequested(options, prepared)
        .left.map(error => failed(renderLegacyLockValidationError(error), eventContext))
    yield
      val lockedPrepared = validatedLock.fold(prepared)(_.applyTo(prepared))
      val safeStatePath  = statePath.map(RenderSafety.display(_, lockedPrepared.plan.redactions))
      eventContext.emit(InstallerEvent.PlanReady(
        lockedPrepared.plan.tools.map(_.name),
        safeStatePath,
        _
      ))
      PreparedEventedRun(
        lockedPrepared,
        statePath,
        safeStatePath,
        validatedLock.map(_.provenance)
      )

  private def resolveSelectedPreparedPlan(
      options: InstallerOptions
  ): Either[ResolvePlanError, PreparedPlan] =
    prepare(profileSource.load(options.configPath), options.selection)

  private def resolveSelectedPreparedPlan(
      profileInput: ProfileInput,
      selection: ToolSelection
  ): Either[ResolvePlanError, PreparedPlan] = prepare(profileSource.load(profileInput), selection)

  private def prepare(
      loadedProfile: Either[
        binstaller.config.ConfigLoadError,
        binstaller.config.BinaryDistributionProfile
      ],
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

  private def validateLockOutputPath(path: Path): Either[LockCommandError.InvalidPath, Path] =
    if path == null then Left(LockCommandError.InvalidPath("<null>", "path must not be null"))
    else
      val normalized = path.toAbsolutePath.normalize()
      if Option(normalized.getFileName).isEmpty then
        Left(LockCommandError.InvalidPath(path.toString, "path must name a file"))
      else Right(normalized)

  private def writeLock(
      prepared: PreparedPlan,
      normalizedPath: Path
  ): Either[LockCommandError, LockReport] = buildLock(prepared).flatMap: lockFile =>
    // Absent or unreadable, the old file has nothing to keep and is replaced, as it always was.
    val existing = lockFileStore.load(normalizedPath).toOption
    saveLock(normalizedPath, LockFileMerge.merge(lockFile, existing, prepared.profile.spec.plan))

  private def buildLock(prepared: PreparedPlan): Either[LockCommandError, LockFile] =
    LockFileBuilder
      .build(prepared, metadataClient)
      .left
      .map(error => LockCommandError.InspectionFailed(error.toolName, error.message))

  private def saveLock(
      normalizedPath: Path,
      merged: MergedLockFile
  ): Either[LockCommandError, LockReport] = lockFileStore
    .save(normalizedPath, merged.lockFile)
    .left
    .map(LockCommandError.SaveFailed.apply)
    .map(_ => LockReport(normalizedPath, merged.lockFile, merged.keptEntries))

  // Checked before the lock gate, which downloads every selected artifact.
  private def validatedStatePath(
      options: InstallerOptions,
      plan: ResolvedPlan
  ): Either[ApplyStateError.InvalidPath, Option[String]] =
    StatePathResolver.selected(options, plan).fold(Right(None)): rawPath =>
      StatePathResolver.resolve(rawPath, stateStore.cwd).map(_ => Some(rawPath))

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

  private def validateLockIfRequested(
      options: InstallerOptions,
      prepared: PreparedPlan
  ): Either[LegacyLockValidationError, Option[ValidatedLockApply]] = options.lockedApply match
    case LockedApplyMode.Disabled => Right(None)
    case LockedApplyMode.Enabled  => LegacyPathParser
        .parse(options.lockPath)
        .left
        .map: invalid =>
          LegacyLockValidationError.InvalidPath(
            LockCommandError.InvalidPath(invalid.path, invalid.message)
          )
        .flatMap: path =>
          LockedApplyValidator
            .validate(prepared, path, lockFileStore, metadataClient)
            .left
            .map(LegacyLockValidationError.ValidationFailed.apply)
            .map(Some(_))

  private def renderLegacyLockValidationError(
      error: LegacyLockValidationError
  ): InstallerResult = error match
    case LegacyLockValidationError.InvalidPath(lockError) => renderLockCommandError(lockError)
    case LegacyLockValidationError.ValidationFailed(lockedApplyError) =>
      renderLockedApplyError(lockedApplyError)

  private def renderLockedApplyError(error: LockedApplyError): InstallerResult = InstallerResult(
    LockedApplyError.renderLines(error, resolutionOptions.redactions),
    InstallerRunStatus.Failed
  )
