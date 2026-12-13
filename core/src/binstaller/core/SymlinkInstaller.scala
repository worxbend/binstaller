package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege

import java.nio.file.Files
import java.nio.file.Path
import scala.util.control.NonFatal

private[core] object SymlinkInstaller:

  def create(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      commandExecutor: CommandExecutor,
      sudoCredentials: SudoCredentialProvider,
      fileSystem: InstallPathProbe & LocalSymlinkPort = NioInstallFileSystem,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Either[ToolInstallError, Unit] =
    if tool.symlinks.isEmpty then Right(())
    else
      SymlinkSession(policy, tool, commandExecutor, sudoCredentials, fileSystem, redactions)
        .createAll()

  private final class SymlinkSession(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      commandExecutor: CommandExecutor,
      sudoCredentials: SudoCredentialProvider,
      fileSystem: InstallPathProbe & LocalSymlinkPort,
      redactions: SensitiveValueRedactions
  ):
    private val installRoot: Path = Path.of(tool.installDir).toAbsolutePath.normalize()
    private val seenLinkPaths     = DisjointPathTracker[Unit]()

    private lazy val collisionIndex =
      SymlinkPaths.collisionIndex(installRoot, InstallTargetPaths.fromTool(tool))

    def createAll(): Either[ToolInstallError, Unit] =
      // `.iterator` is load-bearing, not a style choice: creating a symlink can prompt for a sudo
      // password and shell out to `sudo ln`. A strict `.map` runs every remaining entry after the
      // first failure -- prompting the user again and performing privileged writes -- and then
      // discards all of those results in favour of the first error.
      tool.symlinks.iterator
        .map: symlink =>
          symlink.privilege match
            case SymlinkPrivilege.User => createLocalSymlink(symlink)
            case SymlinkPrivilege.Sudo => createSudoSymlink(symlink)
        .collectFirst:
          case Left(error) => error
        .toLeft(())

    private def createLocalSymlink(symlink: ResolvedSymlink): Either[ToolInstallError, Unit] =
      for
        (path, target) <- resolveAndClaimSymlinkEnds(
          symlink,
          ToolInstallError.StagingFailed(tool.name, _)
        )
        _ <- createLocalLink(path, target)
      yield ()

    private def createLocalLink(path: Path, target: Path): Either[ToolInstallError, Unit] =
      val result =
        try
          fileSystem.createLocalSymlink(installRoot, path, target) match
            case null       => Left("filesystem returned null")
            case Left(null) => Left("filesystem returned null error")
            case Right(_)   => Right(())
            case left       => left
        catch case NonFatal(error) => Left(Diagnostics.describe(error))
      result.left.map(symlinkFailed(path, target, _))

    private def createSudoSymlink(symlink: ResolvedSymlink): Either[ToolInstallError, Unit] =
      policy.allowSudoSymlinks match
        case PolicyOverride.Disabled => Left(ToolInstallError.SudoSymlinkNotAllowed(tool.name))
        case PolicyOverride.Enabled  =>
          for
            (path, target) <- resolveAndClaimSymlinkEnds(
              symlink,
              message => symlinkFailed(symlink, s"sudo symlink path $message")
            )
            // GNU and BSD `ln -sfn <target> <path>` create `<path>/<basename(target)>` when
            // `<path>` is an existing directory instead of failing; refuse before invoking sudo.
            _ <- rejectExistingDirectory(path, target)
            _ <- runSudoSymlink(path, target)
            _ <- verifySudoSymlinkIfVisible(path, target)
          yield ()

    private def resolveAndClaimSymlinkEnds(
        symlink: ResolvedSymlink,
        mapLinkError: String => ToolInstallError
    ): Either[ToolInstallError, (Path, Path)] =
      for
        path   <- linkPath(symlink).left.map(mapLinkError)
        target <- resolveSymlinkTarget(symlink)
        _      <- distinctEnds(symlink, path, target)
        normalizedPath = path.toAbsolutePath.normalize()
        _ <- checkDestinationConflicts(path, normalizedPath, target)
      yield
        seenLinkPaths.record(normalizedPath, ())
        (path, target)

    private def checkDestinationConflicts(
        path: Path,
        normalizedPath: Path,
        target: Path
    ): Either[ToolInstallError, Unit] = SymlinkPaths
      .reservedMetadataConflict(installRoot, normalizedPath)
      .orElse(Option.when(seenLinkPaths.exactOwner(normalizedPath).isDefined)(
        s"duplicate symlink path '$path'"
      ))
      .orElse(Option.when(seenLinkPaths.nestedConflictOwner(normalizedPath).isDefined)(
        s"symlink path '$path' collides with another declared symlink path"
      ))
      .orElse(collisionIndex.installCollision(normalizedPath))
      .map(symlinkFailed(path, target, _))
      .toLeft(())

    private def rejectExistingDirectory(path: Path, target: Path): Either[ToolInstallError, Unit] =
      try
        if fileSystem.isDirectory(path) then
          Left(symlinkFailed(path, target, "symlink path is an existing directory"))
        else Right(())
      catch case NonFatal(error) => Left(symlinkFailed(path, target, Diagnostics.describe(error)))

    private def verifySudoSymlinkIfVisible(
        path: Path,
        target: Path
    ): Either[ToolInstallError, Unit] =
      try
        if fileSystem.existsNonSymlink(path) then
          Left(symlinkFailed(path, target, "symlink path is not a symbolic link after sudo ln"))
        else Right(())
      catch case NonFatal(error) => Left(symlinkFailed(path, target, Diagnostics.describe(error)))

    private def runSudoSymlink(path: Path, target: Path): Either[ToolInstallError, Unit] =
      val cwd = neutralSudoCwd()
      executeCommand(cachedCredentialCheck(cwd)) match
        case Right(()) => runSudoCommand(path, target, cachedSudoSpec(cwd, path, target))
        case Left(error) if error.exitCode == null || error.exitCode.isEmpty =>
          // Spawn error (e.g. missing sudo / EACCES / bad cwd) or timeout: do not prompt for a
          // password into memory only to fail or time out a second time.
          Left(symlinkFailed(path, target, CommandFailureDetails.render(error)))
        case Left(_) => promptAndRunSudo(cwd, path, target)

    private def promptAndRunSudo(
        cwd: Path,
        path: Path,
        target: Path
    ): Either[ToolInstallError, Unit] =
      val request = SudoCredentialRequest(
        tool.name,
        // Defense-in-depth: path/target are already control-char-free (ResolvedPathValidator
        // rejects them post-interpolation), but scrub and redact at the terminal boundary too so
        // this prompt can never leak sensitive variables or be spoofed via escape sequences.
        RenderSafety.terminalLine(path.toString, redactions),
        RenderSafety.terminalLine(target.toString, redactions),
        RenderSafety.terminalLine(s"create sudo symlink $path -> $target", redactions)
      )
      requestSudoCredentials(request) match
        case Right(password) =>
          try runSudoCommand(path, target, passwordSudoSpec(cwd, path, target, password))
          finally if password != null then password.destroy()
        case Left(SudoCredentialError.Canceled) =>
          Left(ToolInstallError.SudoCredentialCanceled(tool.name, path.toString, target.toString))
        case Left(SudoCredentialError.Unavailable(message)) =>
          Left(ToolInstallError.SudoCredentialsUnavailable(
            tool.name,
            path.toString,
            target.toString,
            message
          ))

    private def requestSudoCredentials(
        request: SudoCredentialRequest
    ): Either[SudoCredentialError, SudoPassword] =
      val raw =
        try sudoCredentials.requestSudoPassword(request)
        catch
          case NonFatal(error) => Left(SudoCredentialError.Unavailable(Diagnostics.describe(error)))
      raw match
        case null => Left(SudoCredentialError.Unavailable("sudo credential provider returned null"))
        case Right(null) =>
          Left(SudoCredentialError.Unavailable("sudo credential provider returned null password"))
        case Left(null) =>
          Left(SudoCredentialError.Unavailable("sudo credential provider returned null error"))
        case other => other

    private def runSudoCommand(
        path: Path,
        target: Path,
        spec: CommandSpec
    ): Either[ToolInstallError, Unit] = executeCommand(spec).left.map: error =>
      val rendered = CommandInput.forSpec(spec).redact(CommandFailureDetails.render(error))
      symlinkFailed(path, target, rendered)

    private def executeCommand(spec: CommandSpec): Either[CommandExecutionError, Unit] =
      val raw =
        try commandExecutor.run(spec)
        catch
          case NonFatal(error) =>
            val safeInput = CommandInput.forSpec(spec)
            Left(CommandExecutionError(spec, safeInput.redact(Diagnostics.describe(error)), None))
      raw match
        case null       => Left(CommandExecutionError(spec, "command executor returned null", None))
        case Left(null) =>
          Left(CommandExecutionError(spec, "command executor returned null error", None))
        case Right(_) => Right(())
        case left     => left

    private def neutralSudoCwd(): Path =
      val root = Path.of("/")
      if Files.isDirectory(root) then root
      else SafePaths.parentOrCwd(installRoot)

    private def linkPath(symlink: ResolvedSymlink): Either[String, Path] =
      SymlinkPaths.linkPath(installRoot, symlink.path, symlink.privilege)

    private def resolveSymlinkTarget(symlink: ResolvedSymlink): Either[ToolInstallError, Path] =
      SymlinkPaths.target(installRoot, symlink.target).left.map: message =>
        symlinkFailed(symlink, s"symlink target $message")

    // Plan rejects this already; a plan built another way must still not lose the executable.
    private def distinctEnds(
        symlink: ResolvedSymlink,
        path: Path,
        target: Path
    ): Either[ToolInstallError, Unit] = SymlinkPaths.distinctEnds(path, target).left.map: message =>
      symlinkFailed(symlink, s"symlink path $message")

    private def symlinkFailed(symlink: ResolvedSymlink, message: String): ToolInstallError =
      ToolInstallError.SymlinkFailed(tool.name, symlink.path, symlink.target, message)

    private def symlinkFailed(path: Path, target: Path, message: String): ToolInstallError =
      ToolInstallError.SymlinkFailed(tool.name, path.toString, target.toString, message)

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
