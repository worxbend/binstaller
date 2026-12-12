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
        case Right((statePath, state)) => runWithState(
            statePath,
            state,
            prepared,
            options,
            installer,
            stateStore,
            eventContext
          )

  private def loadInitialState(
      rawPath: String,
      resetState: ResetState,
      prepared: PreparedPlan,
      stateStore: ApplyStateStore
  ): Either[ApplyStateError, (Path, ApplyState)] =
    for
      // State files are intentionally CWD-local filenames only; this prevents a profile or CLI
      // option from writing outside the working directory or targeting an install path. The check
      // is lexical: a symlink at that filename is still followed when the file is read.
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
      path: Path,
      state: ApplyState,
      prepared: PreparedPlan,
      options: InstallerOptions,
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore,
      eventContext: InstallerEventContext
  ): InstallerResult =
    // The installer already owns the filesystem it installs through; taking a second one as a
    // parameter meant two names for the same collaborator with nothing keeping them in agreement.
    val fileSystem = installer.fileSystem
    val completed  = options.forceInstalled match
      case ForceInstalled.Enabled  => Set.empty[ToolName]
      case ForceInstalled.Disabled => prepared.plan.tools
          .filter(tool => completedAndPresent(state, tool, fileSystem))
          .map(_.name)
          .toSet
    val pendingTools  = prepared.plan.tools.filterNot(tool => completed(tool.name))
    val skippedTools  = prepared.plan.tools.filter(tool => completed(tool.name))
    val safeStatePath = RenderSafety.display(path.toString, prepared.plan.redactions)
    skippedTools.foreach: tool =>
      eventContext.emit(InstallerEvent.ToolSkipped(
        tool.name,
        "already completed in state",
        Some(safeStatePath),
        _
      ))
    val skippedLines = skippedTools.map: tool =>
      RenderSafety.display(
        s"skipped ${tool.name}: already completed in state",
        prepared.plan.redactions
      )
    val skippedTransitions = skippedTools.map(
      VersionTransition.skipped(_, fileSystem, prepared.plan.redactions)
    )
    val pendingPlan                              = prepared.plan.copy(tools = pendingTools)
    var currentState                             = state
    var stateDirty                               = options.resetState == ResetState.Enabled
    val recordVerifiedSkip: ResolvedTool => Unit = tool =>
      val alreadyCompleted = currentState.tools.find(_.name == tool.name).exists: saved =>
        saved.status == ApplyStateToolStatus.Completed &&
          saved.installDir.contains(tool.installDir)
      if !alreadyCompleted then
        val existingDownload = currentState.tools.find(_.name == tool.name).flatMap(_.download)
        currentState = updateState(
          currentState,
          TerminalToolResult.Completed(tool.name, tool.installDir, existingDownload)
        )
        stateDirty = true
    val terminalObserver: TerminalToolResult => Either[String, Unit] = terminal =>
      eventContext.emit(InstallerEvent.ToolPhaseChanged(
        toolName(terminal),
        InstallerPhase.SavingState,
        _
      ))
      currentState = updateState(currentState, terminal)
      stateDirty = false
      stateStore.save(path, currentState).left.map(error =>
        RenderSafety.display(ApplyStateError.render(error), prepared.plan.redactions)
      )
    val result = installer.installPlanWithObserver(
      pendingPlan,
      options.verboseOutput,
      terminalObserver,
      eventContext,
      options.applyParallelism,
      options.forceInstalled,
      stateFilePath = Some(safeStatePath),
      onVerifiedSkip = recordVerifiedSkip
    )

    // Persist state when --reset-state was requested or when on-disk skips verified tools as
    // already installed and no subsequent terminalObserver call saved the updated state.
    val flushError =
      if stateDirty && result.status == InstallerRunStatus.Succeeded then
        stateStore.save(path, currentState).left.toOption.map: error =>
          s"state write failed: ${RenderSafety.display(ApplyStateError.render(error), prepared.plan.redactions)}"
      else None

    val finalStatus = if flushError.isDefined then InstallerRunStatus.Failed else result.status

    result.copy(
      lines = skippedLines ++ result.lines ++ flushError.toVector,
      status = finalStatus,
      skippedTools = skippedLines.size + result.skippedTools,
      versionTransitions = VersionTransition.orderByManifest(
        prepared.plan.tools,
        skippedTransitions ++ result.versionTransitions
      )
    )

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
        InstalledToolProbe.symlinksMatch(tool, fileSystem) &&
        InstalledToolProbe.metadataConsistentIfPresent(tool, fileSystem)

  private def updateState(state: ApplyState, result: TerminalToolResult): ApplyState =
    val updatedTool = result match
      case TerminalToolResult.Completed(toolName, installDir, download) => ApplyStateTool(
          toolName,
          ApplyStateToolStatus.Completed,
          Some(installDir),
          None,
          download
        )
      case TerminalToolResult.Failed(toolName, message) =>
        ApplyStateTool(toolName, ApplyStateToolStatus.Failed, None, Some(message))
    state.copy(tools = replaceTool(state.tools, updatedTool))

  private def toolName(result: TerminalToolResult): ToolName = result match
    case TerminalToolResult.Completed(toolName, _, _) => toolName
    case TerminalToolResult.Failed(toolName, _)       => toolName

  private def replaceTool(
      tools: Vector[ApplyStateTool],
      updated: ApplyStateTool
  ): Vector[ApplyStateTool] =
    val withoutCurrent = tools.filterNot(_.name == updated.name)
    withoutCurrent :+ updated
