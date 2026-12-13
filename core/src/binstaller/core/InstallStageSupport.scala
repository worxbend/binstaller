package binstaller.core

import binstaller.config.Diagnostics

import java.nio.file.Path
import scala.util.control.NonFatal

/**
 * Shared phase-emission and filesystem-isolation helpers used by [[ToolArtifactPreparer]] and
 * [[ToolInstallFinalizer]].
 */
private[core] object InstallStageSupport:

  private val fileSystemPortName: String = "filesystem"

  def nonNullFileSystemMessage(message: String): String =
    Option(message).getOrElse(s"$fileSystemPortName returned null error message")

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

  def isolateFileSystemStage(
      onFailure: String => ToolInstallError
  )(call: => Either[InstallFileSystemError.StagingFailed, StagedInstall])
      : Either[ToolInstallError, StagedInstall] = isolateFileSystemValue(
    valueLabel = "staged install",
    onFailure = onFailure,
    mapError = (error: InstallFileSystemError.StagingFailed) =>
      onFailure(nonNullFileSystemMessage(error.message))
  )(call).flatMap: staged =>
    if staged.stagingDir == null then
      Left(onFailure(s"$fileSystemPortName returned staged install with null stagingDir"))
    else if staged.installDir == null then
      Left(onFailure(s"$fileSystemPortName returned staged install with null installDir"))
    else Right(staged)

  def isolateFileSystemValue[E, A](
      valueLabel: String,
      onFailure: String => ToolInstallError,
      mapError: E => ToolInstallError
  )(call: => Either[E, A]): Either[ToolInstallError, A] =
    PortBoundary.invoke(fileSystemPortName, valueLabel, onFailure):
      liftFileSystemEither(call, mapError)

  def isolateFileSystemUnit[E](
      onFailure: String => ToolInstallError,
      mapError: E => ToolInstallError
  )(call: => Either[E, Unit]): Either[ToolInstallError, Unit] =
    PortBoundary.invokeUnit(fileSystemPortName, onFailure):
      liftFileSystemEither(call, mapError)

  private def liftFileSystemEither[E, A](
      raw: Either[E, A],
      mapError: E => ToolInstallError
  ): Either[ToolInstallError, A] = raw match
    case null                         => null
    case Left(error) if error == null => Left(null.asInstanceOf[ToolInstallError])
    case Left(error)                  => Left(mapError(error))
    case right @ Right(_)             => right.asInstanceOf[Either[ToolInstallError, A]]
