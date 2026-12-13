package binstaller.core

import binstaller.config.ToolName

import java.nio.file.Path
import scala.collection.mutable

private[core] object StatefulApplyRunner:

  def run(
      options: InstallerOptions,
      prepared: PreparedPlan,
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore,
      eventContext: InstallerEventContext
  ): InstallerResult = StatePathResolver.selected(options, prepared.plan) match
    case None => runWithResolvedState(options, prepared, None, installer, stateStore, eventContext)
    case Some(rawPath) =>
      // State files are intentionally CWD-local filenames only; this prevents a profile or CLI
      // option from writing outside the working directory or targeting an install path.
      StatePathResolver.resolveInStore(rawPath, stateStore) match
        case Left(error) => InstallerResult(
            Vector(ApplyStateError.render(error, prepared.plan.redactions)),
            InstallerRunStatus.Failed
          )
        case Right(resolvedPath) => runWithResolvedState(
            options,
            prepared,
            Some(ResolvedStateFile(rawPath, resolvedPath)),
            installer,
            stateStore,
            eventContext
          )

  private[core] def runWithResolvedState(
      options: InstallerOptions,
      prepared: PreparedPlan,
      resolvedStateFile: Option[ResolvedStateFile],
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore,
      eventContext: InstallerEventContext
  ): InstallerResult = resolvedStateFile match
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
    case Some(ResolvedStateFile(rawPath, statePath)) =>
      val safePath = RenderSafety.display(rawPath, prepared.plan.redactions)
      eventContext.emit(InstallerEvent.LogLine(
        None,
        RenderSafety.display(s"state file: $rawPath", prepared.plan.redactions),
        _
      ))
      eventContext.emit(InstallerEvent.StateLoading(safePath, _))
      loadInitialState(statePath, options.resetState, prepared, stateStore) match
        case Left(error) => InstallerResult(
            Vector(ApplyStateError.render(error, prepared.plan.redactions)),
            InstallerRunStatus.Failed
          )
        case Right(state) =>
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
      statePath: Path,
      resetState: ResetState,
      prepared: PreparedPlan,
      stateStore: ApplyStateStore
  ): Either[ApplyStateError, ApplyState] = resetState match
    case ResetState.Enabled =>
      Right(ApplyState.empty(prepared.profileName, prepared.manifestFingerprint))
    case ResetState.Disabled =>
      // NioApplyStateStore.load enforces `followLinks = false` so symlinks are rejected on read.
      ApplyStateStoreOps.load(stateStore, statePath).flatMap:
        case None => Right(ApplyState.empty(prepared.profileName, prepared.manifestFingerprint))
        case Some(state) => validateState(statePath, state, prepared)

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
    private val (initialToolsByName, toolState) = MutableToolState.from(session.initialState)
    private val appsDir: Path                   = Path.of(session.prepared.plan.policy.appsDir)

    private var persistenceState: PersistenceState =
      if session.options.resetState == ResetState.Enabled then PersistenceState.Dirty
      else PersistenceState.Clean

    val stateFilePath: Option[String] = Some(safeStatePath)

    override def preSkipReason(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): Option[String] =
      if completedAndPresent(tool, fileSystem) then Some("already completed in state")
      else None

    override def onVerifiedSkip(tool: ResolvedTool): Unit =
      val existing         = toolState.find(tool.name)
      val alreadyCompleted = existing.exists: saved =>
        saved.status == ApplyStateToolStatus.Completed &&
          saved.installDir.contains(tool.installDir) &&
          saved.download.exists(_.initialUrl == tool.download.url)
      if !alreadyCompleted then
        val download = existing
          .flatMap(_.download)
          .filter(_.initialUrl == tool.download.url)
          .orElse(Some(UrlProvenance.direct(tool.download.url)))
        toolState.update(TerminalToolResult.Completed(tool.name, tool.installDir, download))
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
      toolState.update(terminal)
      ApplyStateStoreOps.save(session.stateStore, session.path, toolState.snapshot()) match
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
      case PersistenceState.Dirty => ApplyStateStoreOps.save(
          session.stateStore,
          session.path,
          toolState.snapshot()
        ).left.toOption
      case PersistenceState.Clean | PersistenceState.Failed => None

    /**
     * Whether a tool recorded as completed is still actually installed.
     *
     * This is a business rule — "may apply skip this tool?" — so it asks the injected filesystem
     * ports rather than `java.nio.file.Files` directly.
     */
    private def completedAndPresent(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): Boolean = initialToolsByName
      .get(tool.name)
      .exists: saved =>
        val metadataVerification =
          if requiresVerifiedMetadata(tool, session.options.lockedApply) then
            InstalledToolProbe.MetadataVerification.Required
          else InstalledToolProbe.MetadataVerification.IfPresent
        saved.status == ApplyStateToolStatus.Completed &&
        saved.installDir.contains(tool.installDir) &&
        // The manifest fingerprint does not move when a version resolver starts returning a new
        // release, but the resolved URL does. A row without a recorded download keeps skipping.
        saved.download.forall(_.initialUrl == tool.download.url) &&
        InstalledToolProbe.isStatefulInstallPresent(
          tool,
          fileSystem,
          metadataVerification,
          appsDir = Some(appsDir)
        )

  private def requiresVerifiedMetadata(
      tool: ResolvedTool,
      lockedApply: LockedApplyMode
  ): Boolean = lockedApply == LockedApplyMode.Enabled ||
    tool.download.checksum.exists(_.source match
      case ResolvedChecksumSource.Locked(_) | _: ResolvedChecksumSource.Discovered => true
      case ResolvedChecksumSource.Configured                                       => false)

  private final class MutableToolState private (
      baseState: ApplyState,
      distinctTools: Option[mutable.LinkedHashMap[ToolName, ApplyStateTool]],
      private var fallbackTools: Vector[ApplyStateTool]
  ):

    def find(name: ToolName): Option[ApplyStateTool] = distinctTools match
      case Some(map) => map.get(name)
      case None      => fallbackTools.find(_.name == name)

    def update(result: TerminalToolResult): Unit =
      val updated = toApplyStateTool(result)
      distinctTools match
        case Some(map) =>
          val _ = map.remove(updated.name)
          map.update(updated.name, updated)
        case None => fallbackTools = replaceTool(fallbackTools, updated)

    def snapshot(): ApplyState =
      val tools = distinctTools match
        case Some(map) => map.valuesIterator.toVector
        case None      => fallbackTools
      baseState.copy(tools = tools)

  private object MutableToolState:

    def from(initialState: ApplyState): (Map[ToolName, ApplyStateTool], MutableToolState) =
      val ordered       = mutable.LinkedHashMap.empty[ToolName, ApplyStateTool]
      var hasDuplicates = false
      initialState.tools.foreach: tool =>
        if ordered.contains(tool.name) then hasDuplicates = true
        else ordered.update(tool.name, tool)
      val initialByName = ordered.toMap
      val state         =
        if hasDuplicates then MutableToolState(initialState, None, initialState.tools)
        else MutableToolState(initialState, Some(ordered), Vector.empty)
      initialByName -> state

  private def toApplyStateTool(result: TerminalToolResult): ApplyStateTool = result match
    case TerminalToolResult.Completed(toolName, installDir, download) => ApplyStateTool(
        toolName,
        ApplyStateToolStatus.Completed,
        Some(installDir),
        None,
        download.map(_.withoutRedirectQueries)
      )
    case TerminalToolResult.Failed(toolName, message) =>
      ApplyStateTool(toolName, ApplyStateToolStatus.Failed, None, Some(message))

  private def replaceTool(
      tools: Vector[ApplyStateTool],
      updated: ApplyStateTool
  ): Vector[ApplyStateTool] =
    val withoutCurrent = tools.filterNot(_.name == updated.name)
    withoutCurrent :+ updated
