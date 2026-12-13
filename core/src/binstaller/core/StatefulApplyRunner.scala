package binstaller.core

import binstaller.config.ToolName

import java.nio.file.Path
import scala.collection.mutable

private[core] final class StatefulApplyRunner(
    installer: DirectBinaryInstaller,
    stateStore: ApplyStateStore
):

  import StatefulApplyRunner.MutableToolState
  import StatefulApplyRunner.PersistenceState
  import StatefulApplyRunner.requiresVerifiedMetadata
  import StatefulApplyRunner.validateState

  def run(
      options: InstallerOptions,
      prepared: PreparedPlan,
      eventContext: InstallerEventContext
  ): InstallerResult = StatePathResolver.resolveSelected(options, prepared.plan, stateStore) match
    case Left(error) => InstallerResult(
        Vector(ApplyStateError.render(error, prepared.plan.redactions)),
        InstallerRunStatus.Failed
      )
    case Right(resolvedStateFile) =>
      runWithResolvedState(options, prepared, resolvedStateFile, eventContext)

  def runWithResolvedState(
      options: InstallerOptions,
      prepared: PreparedPlan,
      resolvedStateFile: Option[ResolvedStateFile],
      eventContext: InstallerEventContext
  ): InstallerResult = resolvedStateFile match
    case None => runWithHooks(prepared.plan, options, eventContext, ApplyLifecycleHooks.stateless)
    case Some(ResolvedStateFile(rawPath, statePath)) =>
      val safePath = RenderSafety.display(rawPath, prepared.plan.redactions)
      eventContext.emit(InstallerEvent.LogLine(
        None,
        RenderSafety.display(s"state file: $rawPath", prepared.plan.redactions),
        _
      ))
      eventContext.emit(InstallerEvent.StateLoading(safePath, _))
      loadInitialState(statePath, options.resetState, prepared) match
        case Left(error) => InstallerResult(
            Vector(ApplyStateError.render(error, prepared.plan.redactions)),
            InstallerRunStatus.Failed
          )
        case Right(state) =>
          val session = StatefulRunSession(statePath, state, prepared, options)
          runWithState(session, eventContext)

  private final case class StatefulRunSession(
      path: Path,
      initialState: ApplyState,
      prepared: PreparedPlan,
      options: InstallerOptions
  )

  private def loadInitialState(
      statePath: Path,
      resetState: ResetState,
      prepared: PreparedPlan
  ): Either[ApplyStateError, ApplyState] = resetState match
    case ResetState.Enabled =>
      Right(ApplyState.empty(prepared.profileName, prepared.manifestFingerprint))
    case ResetState.Disabled =>
      // NioApplyStateStore.load enforces `followLinks = false` so symlinks are rejected on read.
      ApplyStateStoreOps.load(stateStore, statePath).flatMap:
        case None => Right(ApplyState.empty(prepared.profileName, prepared.manifestFingerprint))
        case Some(state) => validateState(statePath, state, prepared)

  private def runWithState(
      session: StatefulRunSession,
      eventContext: InstallerEventContext
  ): InstallerResult =
    val plan          = session.prepared.plan
    val safeStatePath = RenderSafety.display(session.path.toString, plan.redactions)
    val hooks         = StatefulLifecycleHooks(session, safeStatePath)
    runWithHooks(plan, session.options, eventContext, hooks)

  private def runWithHooks(
      plan: ResolvedPlan,
      options: InstallerOptions,
      eventContext: InstallerEventContext,
      hooks: ApplyLifecycleHooks
  ): InstallerResult =
    val context = ApplyRunContext(
      policy = plan.policy,
      redactions = plan.redactions,
      verboseOutput = options.verboseOutput,
      eventContext = eventContext,
      applyParallelism = options.applyParallelism,
      forceInstalled = options.forceInstalled,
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

    override def evaluatePreSkip(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): PreSkipDecision =
      if !hasMatchingCompletedEntry(tool) then PreSkipDecision.CheckOnDisk
      else if isCompletedInstallPresent(tool, fileSystem) then
        PreSkipDecision.Skip("already completed in state")
      else PreSkipDecision.Install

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
      ApplyStateStoreOps.save(stateStore, session.path, toolState.snapshot()) match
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
          stateStore,
          session.path,
          toolState.snapshot()
        ).left.toOption
      case PersistenceState.Clean | PersistenceState.Failed => None

    private def hasMatchingCompletedEntry(tool: ResolvedTool): Boolean = initialToolsByName
      .get(tool.name)
      .exists: saved =>
        saved.status == ApplyStateToolStatus.Completed &&
          saved.installDir.contains(tool.installDir) &&
          // The manifest fingerprint does not move when a version resolver starts returning a new
          // release, but the resolved URL does. A row without a recorded download keeps skipping.
          saved.download.forall(_.initialUrl == tool.download.url)

    /**
     * Whether a tool recorded as completed is still actually installed.
     *
     * This is a business rule — "may apply skip this tool?" — so it asks the injected filesystem
     * ports rather than `java.nio.file.Files` directly.
     */
    private def isCompletedInstallPresent(
        tool: ResolvedTool,
        fileSystem: InstallPathProbe & InstalledMetadataPort
    ): Boolean =
      val metadataVerification =
        if requiresVerifiedMetadata(tool, session.options.lockedApply) then
          InstalledToolProbe.MetadataVerification.Required
        else InstalledToolProbe.MetadataVerification.IfPresent
      InstalledToolProbe.isStatefulInstallPresent(
        tool,
        fileSystem,
        metadataVerification,
        appsDir = Some(appsDir)
      )

private[core] object StatefulApplyRunner:

  def run(
      options: InstallerOptions,
      prepared: PreparedPlan,
      installer: DirectBinaryInstaller,
      stateStore: ApplyStateStore,
      eventContext: InstallerEventContext
  ): InstallerResult =
    StatefulApplyRunner(installer, stateStore).run(options, prepared, eventContext)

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

  private def requiresVerifiedMetadata(
      tool: ResolvedTool,
      lockedApply: LockedApplyMode
  ): Boolean = lockedApply == LockedApplyMode.Enabled ||
    tool.download.checksum.exists(_.source match
      case ResolvedChecksumSource.Locked(_) | _: ResolvedChecksumSource.Discovered => true
      case ResolvedChecksumSource.Configured                                       => false)

  private enum ToolStorage:
    case Distinct(ordered: mutable.LinkedHashMap[ToolName, ApplyStateTool])
    case DuplicatePreserving(tools: Vector[ApplyStateTool])

  private final class MutableToolState private (
      baseState: ApplyState,
      private var storage: ToolStorage
  ):

    def find(name: ToolName): Option[ApplyStateTool] = storage match
      case ToolStorage.Distinct(ordered)          => ordered.get(name)
      case ToolStorage.DuplicatePreserving(tools) => tools.find(_.name == name)

    def update(result: TerminalToolResult): Unit =
      val updated = toApplyStateTool(result)
      storage match
        case ToolStorage.Distinct(ordered) =>
          val _ = ordered.remove(updated.name)
          ordered.update(updated.name, updated)
        case ToolStorage.DuplicatePreserving(tools) =>
          storage = ToolStorage.DuplicatePreserving(replaceTool(tools, updated))

    def snapshot(): ApplyState =
      val tools = storage match
        case ToolStorage.Distinct(ordered)          => ordered.valuesIterator.toVector
        case ToolStorage.DuplicatePreserving(tools) => tools
      baseState.copy(tools = tools)

  private object MutableToolState:

    def from(initialState: ApplyState): (Map[ToolName, ApplyStateTool], MutableToolState) =
      val ordered       = mutable.LinkedHashMap.empty[ToolName, ApplyStateTool]
      var hasDuplicates = false
      initialState.tools.foreach: tool =>
        if ordered.contains(tool.name) then hasDuplicates = true
        else ordered.update(tool.name, tool)
      val initialByName = ordered.toMap
      val storage       =
        if hasDuplicates then ToolStorage.DuplicatePreserving(initialState.tools)
        else ToolStorage.Distinct(ordered)
      initialByName -> MutableToolState(initialState, storage)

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
