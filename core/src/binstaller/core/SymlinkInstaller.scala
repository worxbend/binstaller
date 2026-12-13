package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege

import java.nio.file.Files
import java.nio.file.Path

private[core] object SymlinkInstaller:

  def create(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      commandExecutor: CommandExecutor,
      sudoCredentials: SudoCredentialProvider,
      fileSystem: InstallFileSystem = NioInstallFileSystem,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Either[ToolInstallError, Unit] =
    // `.iterator` is load-bearing, not a style choice: creating a symlink can prompt for a sudo
    // password and shell out to `sudo ln`. A strict `.map` runs every remaining entry after the
    // first failure -- prompting the user again and performing privileged writes -- and then
    // discards all of those results in favour of the first error.
    tool.symlinks.iterator
      .map: symlink =>
        symlink.privilege match
          case SymlinkPrivilege.User => createLocalSymlink(tool, symlink, fileSystem)
          case SymlinkPrivilege.Sudo => createSudoSymlink(
              policy,
              tool,
              symlink,
              commandExecutor,
              sudoCredentials,
              fileSystem,
              redactions
            )
      .collectFirst:
        case Left(error) => error
      .toLeft(())

  private def createLocalSymlink(
      tool: ResolvedTool,
      symlink: ResolvedSymlink,
      fileSystem: InstallFileSystem
  ): Either[ToolInstallError, Unit] =
    val installRoot = Path.of(tool.installDir).toAbsolutePath.normalize()
    for
      path   <- linkPath(tool, symlink).left.map(ToolInstallError.StagingFailed(tool.name, _))
      target <- resolveSymlinkTarget(tool, symlink)
      _      <- distinctEnds(tool, symlink, path, target)
      _      <- rejectReservedMetadataOrExecutable(tool, installRoot, path, target)
      _      <- fileSystem.createLocalSymlink(installRoot, path, target).left.map(message =>
        ToolInstallError.SymlinkFailed(tool.name, path.toString, target.toString, message)
      )
    yield ()

  private def rejectReservedMetadataOrExecutable(
      tool: ResolvedTool,
      installRoot: Path,
      path: Path,
      target: Path
  ): Either[ToolInstallError, Unit] =
    val normalizedPath = path.toAbsolutePath.normalize()
    if ResolvedPathValidator.isReservedMetadataPath(installRoot, normalizedPath) then
      Left(ToolInstallError.SymlinkFailed(
        tool.name,
        path.toString,
        target.toString,
        "symlink path must not target reserved binstaller metadata"
      ))
    else
      tool.executables.collectFirst:
        case exec
            if SafePaths.resolveInsideNormalized(installRoot, exec.path)
              .exists(_.toAbsolutePath.normalize() == normalizedPath) =>
          ToolInstallError.SymlinkFailed(
            tool.name,
            path.toString,
            target.toString,
            s"symlink path must not overwrite declared executable '${exec.path}'"
          )
      .toLeft(())

  private def rejectExistingDirectory(
      tool: ResolvedTool,
      path: Path,
      target: Path,
      fileSystem: InstallFileSystem
  ): Either[ToolInstallError, Unit] =
    if fileSystem.isDirectory(path) then
      Left(ToolInstallError.SymlinkFailed(
        tool.name,
        path.toString,
        target.toString,
        "symlink path is an existing directory"
      ))
    else Right(())

  private def createSudoSymlink(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      symlink: ResolvedSymlink,
      commandExecutor: CommandExecutor,
      sudoCredentials: SudoCredentialProvider,
      fileSystem: InstallFileSystem,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, Unit] = policy.allowSudoSymlinks match
    case PolicyOverride.Disabled => Left(ToolInstallError.SudoSymlinkNotAllowed(tool.name))
    case PolicyOverride.Enabled  =>
      val installRoot = Path.of(tool.installDir).toAbsolutePath.normalize()
      for
        path <- linkPath(tool, symlink).left
          .map(message => symlinkFailed(tool, symlink, s"sudo symlink path $message"))
        target <- resolveSymlinkTarget(tool, symlink)
        _      <- distinctEnds(tool, symlink, path, target)
        _      <- rejectReservedMetadataOrExecutable(tool, installRoot, path, target)
        // GNU and BSD `ln -sfn <target> <path>` create `<path>/<basename(target)>` when `<path>`
        // is an existing directory instead of failing; refuse before invoking sudo.
        _ <- rejectExistingDirectory(tool, path, target, fileSystem)
        _ <- runSudoSymlink(tool, path, target, commandExecutor, sudoCredentials, redactions)
        _ <- verifySudoSymlinkIfVisible(tool, path, target, fileSystem)
      yield ()

  private def verifySudoSymlinkIfVisible(
      tool: ResolvedTool,
      path: Path,
      target: Path,
      fileSystem: InstallFileSystem
  ): Either[ToolInstallError, Unit] =
    if fileSystem.existsNonSymlink(path) then
      Left(ToolInstallError.SymlinkFailed(
        tool.name,
        path.toString,
        target.toString,
        "symlink path is not a symbolic link after sudo ln"
      ))
    else Right(())

  private def runSudoSymlink(
      tool: ResolvedTool,
      path: Path,
      target: Path,
      commandExecutor: CommandExecutor,
      sudoCredentials: SudoCredentialProvider,
      redactions: SensitiveValueRedactions
  ): Either[ToolInstallError, Unit] =
    val cwd = neutralSudoCwd(tool.installDir)
    commandExecutor.run(cachedCredentialCheck(cwd)) match
      case Right(()) =>
        runSudoCommand(tool, path, target, cachedSudoSpec(cwd, path, target), commandExecutor)
      case Left(error) if error.exitCode.isEmpty =>
        // Spawn error (e.g. missing sudo / EACCES / bad cwd) or timeout: do not prompt for a
        // password into memory only to fail or time out a second time.
        Left(ToolInstallError.SymlinkFailed(
          tool.name,
          path.toString,
          target.toString,
          CommandFailureDetails.render(error)
        ))
      case Left(_) =>
        val request = SudoCredentialRequest(
          tool.name,
          path.toString,
          target.toString,
          // Defense-in-depth: path/target are already control-char-free (ResolvedPathValidator
          // rejects them post-interpolation), but scrub and redact at the terminal boundary too so
          // this prompt can never leak sensitive variables or be spoofed via escape sequences.
          RenderSafety.terminalLine(s"create sudo symlink $path -> $target", redactions)
        )
        sudoCredentials.requestSudoPassword(request) match
          case Right(password) =>
            try runSudoCommand(
                tool,
                path,
                target,
                passwordSudoSpec(cwd, path, target, password),
                commandExecutor
              )
            finally password.destroy()
          case Left(SudoCredentialError.Canceled) =>
            Left(ToolInstallError.SudoCredentialCanceled(tool.name, path.toString, target.toString))
          case Left(SudoCredentialError.Unavailable(message)) =>
            Left(ToolInstallError.SudoCredentialsUnavailable(
              tool.name,
              path.toString,
              target.toString,
              message
            ))

  private def neutralSudoCwd(installDir: String): Path =
    val root = Path.of("/")
    if Files.isDirectory(root) then root
    else SafePaths.parentOrCwd(Path.of(installDir).toAbsolutePath.normalize())

  private def cachedCredentialCheck(cwd: Path): CommandSpec = CommandSpec(
    Vector("sudo", "-n", "true"),
    cwd,
    CommandEnvironment.sudoBaseline
  )

  private def cachedSudoSpec(cwd: Path, path: Path, target: Path): CommandSpec = CommandSpec(
    Vector("sudo", "-n", "ln", "-sfn", target.toString, path.toString),
    cwd,
    CommandEnvironment.sudoBaseline
  )

  private def passwordSudoSpec(
      cwd: Path,
      path: Path,
      target: Path,
      password: SudoPassword
  ): CommandSpec = CommandSpec(
    Vector("sudo", "-S", "-p", "", "ln", "-sfn", target.toString, path.toString),
    cwd,
    CommandEnvironment.sudoBaseline,
    password.commandInput
  )

  private def runSudoCommand(
      tool: ResolvedTool,
      path: Path,
      target: Path,
      spec: CommandSpec,
      commandExecutor: CommandExecutor
  ): Either[ToolInstallError, Unit] = commandExecutor.run(spec).left.map: error =>
    ToolInstallError.SymlinkFailed(
      tool.name,
      path.toString,
      target.toString,
      CommandFailureDetails.render(error)
    )

  private def linkPath(tool: ResolvedTool, symlink: ResolvedSymlink): Either[String, Path] =
    SymlinkPaths.linkPath(Path.of(tool.installDir), symlink.path, symlink.privilege)

  private def resolveSymlinkTarget(
      tool: ResolvedTool,
      symlink: ResolvedSymlink
  ): Either[ToolInstallError, Path] =
    SymlinkPaths.target(Path.of(tool.installDir), symlink.target).left.map: message =>
      symlinkFailed(tool, symlink, s"symlink target $message")

  // Plan rejects this already; a plan built another way must still not lose the executable.
  private def distinctEnds(
      tool: ResolvedTool,
      symlink: ResolvedSymlink,
      path: Path,
      target: Path
  ): Either[ToolInstallError, Unit] = SymlinkPaths.distinctEnds(path, target).left.map: message =>
    symlinkFailed(tool, symlink, s"symlink path $message")

  private def symlinkFailed(
      tool: ResolvedTool,
      symlink: ResolvedSymlink,
      message: String
  ): ToolInstallError =
    ToolInstallError.SymlinkFailed(tool.name, symlink.path, symlink.target, message)
