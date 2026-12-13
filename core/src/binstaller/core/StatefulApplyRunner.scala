package binstaller.core

import binstaller.config.ToolName

import java.nio.file.Path

private[core] object StatefulApplyRunner:

  def run(
      options: InstallerOptions,
      prepared: PreparedPlan,
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore,
      eventContext: InstallerEventContext
  ): InstallerResult = StatePathResolver.selected(options, prepared.plan) match
    case None => installer.installPlanWithObserver(
        prepared.plan,
        options.verboseOutput,
        _ => Right(()),
        eventContext,
        options.applyParallelism,
        options.forceInstalled,
        stateFilePath = None
      )
    case Some(path) =>
      val safePath = RenderSafety.display(path, prepared.plan.redactions)
      eventContext.emit(InstallerEvent.LogLine(
        None,
        RenderSafety.display(s"state file: $path", prepared.plan.redactions),
        _
      ))
      eventContext.emit(InstallerEvent.StateLoading(safePath, _))
      loadInitialState(path, options.resetState, prepared, stateStore) match
        case Left(error) => InstallerResult(
            Vector(RenderSafety.display(
              ApplyStateError.render(error),
              prepared.plan.redactions
            )),
            InstallerRunStatus.Failed
          )
        case Right((statePath, state)) =>
          val session = StatefulRunSession(statePath, state, prepared, options, stateStore)
          runWithState(session, installer, eventContext)

  private final case class StatefulRunSession(
      path: Path,
      initialState: ApplyState,
      prepared: PreparedPlan,
      options: InstallerOptions,
      stateStore: ApplyStateStore
  )

  private def loadInitialState(
      rawPath: String,
      resetState: ResetState,
      prepared: PreparedPlan,
      stateStore: ApplyStateStore
  ): Either[ApplyStateError, (Path, ApplyState)] =
    for
      // State files are intentionally CWD-local filenames only; this prevents a profile or CLI
      // option from writing outside the working directory or targeting an install path, and
      // NioApplyStateStore.load enforces `followLinks = false` so symlinks are rejected on read.
      path  <- StatePathResolver.resolve(rawPath, stateStore.cwd)
      state <- resetState match
        case ResetState.Enabled => Right(
            ApplyState.empty(prepared.profileName, prepared.manifestFingerprint)
          )
        case ResetState.Disabled => stateStore.load(path).flatMap:
            case None => Right(ApplyState.empty(prepared.profileName, prepared.manifestFingerprint))
            case Some(state) => validateState(path, state, prepared)
    yield path -> state

  private def validateState(
      path: Path,
      state: ApplyState,
      prepared: PreparedPlan
  ): Either[ApplyStateError, ApplyState] =
    if state.schemaVersion != ApplyState.schemaVersion then
      Left(ApplyStateError.UnsupportedSchema(path, ApplyState.schemaVersion, state.schemaVersion))
    else if state.profileName == prepared.profileName &&
      state.manifestFingerprint == prepared.manifestFingerprint
    then Right(state)
    else
      Left(
        ApplyStateError.IncompatibleState(
          path,
          prepared.profileName,
          state.profileName,
          prepared.manifestFingerprint,
          state.manifestFingerprint
        )
      )

  private def runWithState(
      session: StatefulRunSession,
      installer: DirectBinaryInstaller,
      eventContext: InstallerEventContext
  ): InstallerResult = DirectBinaryInstaller.preflight(session.prepared.plan) match
    // Run preflight on the full plan before skipping already-completed tools so preflight failure
    // is atomic across stateful and stateless runs and never emits partial ToolSkipped events.
    case Some(error) =>
      InstallerResult(Vector(ApplyPreflightError.render(error)), InstallerRunStatus.Failed)
    case None =>
      val plan       = session.prepared.plan
      val fileSystem = installer.fileSystem
      val completed  = session.options.forceInstalled match
        case ForceInstalled.Enabled  => Set.empty[ToolName]
        case ForceInstalled.Disabled => plan.tools
            .filter(tool => completedAndPresent(session.initialState, tool, fileSystem))
            .map(_.name)
            .toSet
      val (skippedTools, pendingTools) = plan.tools.partition(tool => completed(tool.name))
      val safeStatePath = RenderSafety.display(session.path.toString, plan.redactions)
      val skipped       = skippedTools.map: tool =>
        ApplyEventAdapter.recordSkippedTool(
          tool,
          "already completed in state",
          fileSystem,
          plan.redactions,
          Some(safeStatePath),
          eventContext
        )
      val pendingPlan = plan.copy(tools = pendingTools)
      val tracker     = StatefulRunTracker(session, plan.redactions)
      val context     = ApplyRunContext(
        policy = pendingPlan.policy,
        redactions = pendingPlan.redactions,
        verboseOutput = session.options.verboseOutput,
        eventContext = eventContext,
        applyParallelism = session.options.applyParallelism,
        forceInstalled = session.options.forceInstalled,
        stateFilePath = Some(safeStatePath),
        terminalObserver = tracker.onTerminal,
        onVerifiedSkip = tracker.recordVerifiedSkip
      )
      val result = installer.installPlanWithContext(pendingPlan, context)

      // Persist state when --reset-state was requested or when on-disk skips verified tools as
      // already installed (including after an earlier tool failed under continueOnError) unless a
      // prior state-store save already failed.
      val flushError  = tracker.flushIfDirty()
      val finalStatus = if flushError.isDefined then InstallerRunStatus.Failed else result.status

      result.copy(
        lines = skipped.map(_.line) ++ result.lines ++ flushError.toVector,
        status = finalStatus,
        skippedTools = skipped.size + result.skippedTools,
        versionTransitions = VersionTransition.orderByManifest(
          plan.tools,
          skipped.map(_.transition) ++ result.versionTransitions
        )
      )

  private final class StatefulRunTracker(
      session: StatefulRunSession,
      redactions: SensitiveValueRedactions
  ):
    private var currentState      = session.initialState
    private var stateDirty        = session.options.resetState == ResetState.Enabled
    private var persistenceFailed = false

    def recordVerifiedSkip(tool: ResolvedTool): Unit =
      val existing         = currentState.tools.find(_.name == tool.name)
      val alreadyCompleted = existing.exists: saved =>
        saved.status == ApplyStateToolStatus.Completed &&
          saved.installDir.contains(tool.installDir) &&
          saved.download.exists(_.initialUrl == tool.download.url)
      if !alreadyCompleted then
        val download = existing
          .flatMap(_.download)
          .filter(_.initialUrl == tool.download.url)
          .orElse(Some(UrlProvenance.direct(tool.download.url)))
        currentState = updateState(
          currentState,
          TerminalToolResult.Completed(tool.name, tool.installDir, download)
        )
        stateDirty = true

    def onTerminal(
        terminal: TerminalToolResult,
        activeEventContext: InstallerEventContext
    ): Either[String, Unit] =
      activeEventContext.emit(InstallerEvent.ToolPhaseChanged(
        terminal.toolName,
        InstallerPhase.SavingState,
        _
      ))
      currentState = updateState(currentState, terminal)
      stateDirty = false
      session.stateStore.save(session.path, currentState) match
        case Right(())   => Right(())
        case Left(error) =>
          persistenceFailed = true
          Left(RenderSafety.display(ApplyStateError.render(error), redactions))

    def flushIfDirty(): Option[String] =
      if stateDirty && !persistenceFailed then
        session.stateStore.save(session.path, currentState).left.toOption.map: error =>
          s"state write failed: ${RenderSafety.display(ApplyStateError.render(error), redactions)}"
      else None

  /**
   * Whether a tool recorded as completed is still actually installed.
   *
   * This is a business rule — "may apply skip this tool?" — so it asks the injected
   * [[InstallFileSystem]] rather than `java.nio.file.Files` directly. Probing the real disk here
   * meant a test supplying an in-memory filesystem still had its skip decision made by whatever
   * happened to exist on the machine running the test.
   */
  private def completedAndPresent(
      state: ApplyState,
      tool: ResolvedTool,
      fileSystem: InstallFileSystem
  ): Boolean = state.tools
    .find(_.name == tool.name)
    .exists: saved =>
      saved.status == ApplyStateToolStatus.Completed &&
        saved.installDir.contains(tool.installDir) &&
        // The manifest fingerprint does not move when a version resolver starts returning a new
        // release, but the resolved URL does. A row without a recorded download keeps skipping.
        saved.download.forall(_.initialUrl == tool.download.url) &&
        InstalledToolProbe.executablesPresent(tool, fileSystem) &&
        InstalledToolProbe.createDirectoriesPresent(tool, fileSystem) &&
        InstalledToolProbe.symlinksMatch(tool, fileSystem) &&
        InstalledToolProbe.metadataConsistentIfPresent(tool, fileSystem)

  private def updateState(state: ApplyState, result: TerminalToolResult): ApplyState =
    val updatedTool = result match
      case TerminalToolResult.Completed(toolName, installDir, download) => ApplyStateTool(
          toolName,
          ApplyStateToolStatus.Completed,
          Some(installDir),
          None,
          download.map(_.withoutRedirectQueries)
        )
      case TerminalToolResult.Failed(toolName, message) =>
        ApplyStateTool(toolName, ApplyStateToolStatus.Failed, None, Some(message))
    state.copy(tools = replaceTool(state.tools, updatedTool))

  private def replaceTool(
      tools: Vector[ApplyStateTool],
      updated: ApplyStateTool
  ): Vector[ApplyStateTool] =
    val withoutCurrent = tools.filterNot(_.name == updated.name)
    withoutCurrent :+ updated
