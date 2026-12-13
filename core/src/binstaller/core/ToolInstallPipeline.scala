package binstaller.core

import binstaller.config.Diagnostics

import java.nio.file.Path
import scala.util.control.NonFatal

/**
 * Shared phase-emission and filesystem-isolation helpers used by [[ToolArtifactPreparer]] and
 * [[ToolInstallFinalizer]].
 */
private[core] object InstallStageSupport:

  def discardOwnedStage(fileSystem: InstallFileSystem, stagedInstall: StagedInstall): Unit =
    try fileSystem.discardStaged(stagedInstall)
    catch case NonFatal(_) => ()

  def withPhase[A](
      tool: ResolvedTool,
      phase: InstallerPhase,
      eventContext: InstallerEventContext
  )(result: => Either[ToolInstallError, A]): Either[ToolInstallError, A] =
    eventContext.emit(InstallerEvent.ToolPhaseChanged(tool.name, phase, _))
    result

  def verifyExecutablesUnder(
      tool: ResolvedTool,
      root: Path,
      fileSystem: InstallPathProbe
  ): Either[ToolInstallError, Unit] =
    isolateFileSystem(ToolInstallError.StagingFailed(tool.name, _)):
      InstalledToolProbe.verifyExecutablesUnder(tool, root, fileSystem)

  def rejectIntermediateSymlinkUnderAppsDir(
      appsDir: String,
      tool: ResolvedTool,
      fileSystem: InstallPathProbe
  )(onFailure: String => ToolInstallError): Either[ToolInstallError, Unit] =
    isolateFileSystem(onFailure):
      if SafePaths.hasIntermediateSymlinkUnder(
          Path.of(appsDir),
          Path.of(tool.installDir),
          fileSystem.isSymbolicLink
        )
      then Left(onFailure("install directory parent traverses a symbolic link inside appsDir"))
      else Right(())

  def isolateFileSystem[A](
      onFailure: String => ToolInstallError
  )(call: => Either[ToolInstallError, A]): Either[ToolInstallError, A] =
    try call
    catch case NonFatal(error) => Left(onFailure(Diagnostics.describe(error)))

/**
 * Composes [[ToolArtifactPreparer]] and [[ToolInstallFinalizer]] for synchronous single-tool
 * installs.
 */
private[core] final class ToolInstallPipeline(
    preparer: ToolArtifactPreparer,
    finalizer: ToolInstallFinalizer
):

  // The synchronous path is exactly the parallel prepare + finalize pipeline run inline: prepare
  // downloads/verifies/stages (and discards the artifact + staging on its own failure), then
  // completePreparedTool replaces/verifies/links. Composing them keeps the two paths in lockstep.
  def installSynchronously(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    val options = ToolPrepareOptions(
      appsDir = policy.appsDir,
      verboseOutput = VerboseOutput.Disabled,
      redactions = redactions,
      eventContext = eventContext,
      forceInstalled = ForceInstalled.Enabled,
      tracker = ToolPreparationTracker.noop
    )
    preparer.downloadAndStage(tool, options).flatMap:
      case (staged, provenance) =>
        finalizer.completePreparedTool(policy, tool, staged, provenance, eventContext, redactions)
