package binstaller.core

import java.nio.file.Path

private[core] object StatefulApplyRunner:

  def run(
      options: InstallerOptions,
      prepared: PreparedPlan,
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore,
      eventContext: InstallerEventContext
  ): InstallerResult = StatePathResolver.selected(options, prepared.plan) match
    case None => installer.installPlanWithContext(
        prepared.plan,
        ApplyRunContext(
          policy = prepared.plan.policy,
          redactions = prepared.plan.redactions,
          verboseOutput = options.verboseOutput,
          eventContext = eventContext,
          applyParallelism = options.applyParallelism,
          forceInstalled = options.forceInstalled,
          hooks = ApplyLifecycleHooks.stateless
        )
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
            Vector(ApplyStateError.render(error, prepared.plan.redactions)),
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

  private enum PersistenceState:
    case Clean, Dirty, Failed

  private def runWithState(
      session: StatefulRunSession,
      installer: DirectBinaryInstaller,
      eventContext: InstallerEventContext
  ): InstallerResult =
    val plan          = session.prepared.plan
    val safeStatePath = RenderSafety.display(session.path.toString, plan.redactions)
    val hooks         = StatefulLifecycleHooks(session, safeStatePath)
    val context       = ApplyRunContext(
      policy = plan.policy,
      redactions = plan.redactions,
      verboseOutput = session.options.verboseOutput,
      eventContext = eventContext,
      applyParallelism = session.options.applyParallelism,
      forceInstalled = session.options.forceInstalled,
      hooks = hooks
    )
    installer.installPlanWithContext(plan, context)

  private final class StatefulLifecycleHooks(
      session: StatefulRunSession,
      safeStatePath: String
  ) extends ApplyLifecycleHooks:
    private var currentState = session.initialState

    private var persistenceState: PersistenceState =
      if session.options.resetState == ResetState.Enabled then PersistenceState.Dirty
      else PersistenceState.Clean

    val stateFilePath: Option[String] = Some(safeStatePath)

    override def preSkipReason(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): Option[String] =
      if completedAndPresent(session.initialState, tool, fileSystem, session.options.lockedApply)
      then Some("already completed in state")
      else None

    override def onVerifiedSkip(tool: ResolvedTool): Unit =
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
        if persistenceState == PersistenceState.Clean then
          persistenceState = PersistenceState.Dirty

    override def onTerminal(
        terminal: TerminalToolResult,
        activeEventContext: InstallerEventContext
    ): Either[ApplyStateError, Unit] =
      activeEventContext.emit(InstallerEvent.ToolPhaseChanged(
        terminal.toolName,
        InstallerPhase.SavingState,
        _
      ))
      currentState = updateState(currentState, terminal)
      session.stateStore.save(session.path, currentState) match
        case Right(()) =>
          if persistenceState != PersistenceState.Failed then
            persistenceState = PersistenceState.Clean
          Right(())
        case Left(error) =>
          persistenceState = PersistenceState.Failed
          Left(error)

    // Persist state when --reset-state was requested or when on-disk skips verified tools as
    // already installed (including after an earlier tool failed under continueOnError) unless a
    // prior state-store save already failed.
    override def finish(): Option[ApplyStateError] = persistenceState match
      case PersistenceState.Dirty =>
        session.stateStore.save(session.path, currentState).left.toOption
      case PersistenceState.Clean | PersistenceState.Failed => None

  /**
   * Whether a tool recorded as completed is still actually installed.
   *
   * This is a business rule — "may apply skip this tool?" — so it asks the injected filesystem
   * ports rather than `java.nio.file.Files` directly.
   */
  private def completedAndPresent(
      state: ApplyState,
      tool: ResolvedTool,
      fileSystem: InstallPathProbe & InstalledMetadataPort,
      lockedApply: LockedApplyMode
  ): Boolean = state.tools
    .find(_.name == tool.name)
    .exists: saved =>
      val metadataVerification =
        if requiresVerifiedMetadata(tool, lockedApply) then
          InstalledToolProbe.MetadataVerification.Required
        else InstalledToolProbe.MetadataVerification.IfPresent
      saved.status == ApplyStateToolStatus.Completed &&
      saved.installDir.contains(tool.installDir) &&
      // The manifest fingerprint does not move when a version resolver starts returning a new
      // release, but the resolved URL does. A row without a recorded download keeps skipping.
      saved.download.forall(_.initialUrl == tool.download.url) &&
      InstalledToolProbe.isStatefulInstallPresent(tool, fileSystem, metadataVerification)

  private def requiresVerifiedMetadata(
      tool: ResolvedTool,
      lockedApply: LockedApplyMode
  ): Boolean = lockedApply == LockedApplyMode.Enabled ||
    tool.download.checksum.exists(_.source match
      case ResolvedChecksumSource.Locked(_) | _: ResolvedChecksumSource.Discovered => true
      case ResolvedChecksumSource.Configured                                       => false)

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
