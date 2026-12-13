package binstaller.core

import java.nio.file.Path

/**
 * Sequential live-install finalization phase: atomically replaces the destination directory,
 * verifies installed executables, creates symlinks, and always discards the owned stage.
 */
private[core] final class ToolInstallFinalizer(
    fileSystem: InstallFileSystem,
    commandExecutor: CommandExecutor,
    sudoCredentials: SudoCredentialProvider
):

  def completePreparedTool(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      stagedInstall: StagedInstall,
      download: UrlProvenance,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Either[ToolInstallError, TerminalToolResult.Completed] =
    try
      for
        _ <- InstallStageSupport.withPhase(tool, InstallerPhase.ReplacingInstall, eventContext)(
          replace(policy.appsDir, tool, stagedInstall)
        )
        _ <- InstallStageSupport.withPhase(tool, InstallerPhase.VerifyingExecutables, eventContext)(
          InstallStageSupport.verifyExecutablesUnder(tool, Path.of(tool.installDir), fileSystem)
        )
        _ <- InstallStageSupport.withPhase(tool, InstallerPhase.CreatingSymlinks, eventContext)(
          SymlinkInstaller.create(
            policy,
            tool,
            commandExecutor,
            sudoCredentials,
            fileSystem,
            redactions
          )
        )
      yield TerminalToolResult.Completed(tool.name, tool.installDir, Some(download))
    finally InstallStageSupport.discardOwnedStage(fileSystem, stagedInstall)

  private def replace(
      appsDir: String,
      tool: ResolvedTool,
      stagedInstall: StagedInstall
  ): Either[ToolInstallError, Unit] =
    val onFailure = ToolInstallError.ReplacementFailed(tool.name, _)
    InstallStageSupport
      .rejectIntermediateSymlinkUnderAppsDir(appsDir, tool, fileSystem)(onFailure)
      .flatMap: _ =>
        InstallStageSupport.isolateFileSystemUnit(
          onFailure = onFailure,
          mapError = (error: InstallFileSystemError.ReplacementFailed) =>
            onFailure(InstallStageSupport.nonNullFileSystemMessage(error.message))
        )(fileSystem.replaceInstall(stagedInstall))
