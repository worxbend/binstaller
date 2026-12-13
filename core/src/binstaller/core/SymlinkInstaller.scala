package binstaller.core

import binstaller.config.PolicyOverride
import binstaller.config.SymlinkPrivilege

import java.nio.file.Files
import java.nio.file.Path
import scala.collection.mutable

private[core] object SymlinkInstaller:

  def create(
      policy: ResolvedPolicy,
      tool: ResolvedTool,
      commandExecutor: CommandExecutor,
      sudoCredentials: SudoCredentialProvider,
      fileSystem: InstallPathProbe & LocalSymlinkPort = NioInstallFileSystem,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Either[ToolInstallError, Unit] =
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
    private val installRoot: Path   = Path.of(tool.installDir).toAbsolutePath.normalize()
    private val seenLinkPaths       = mutable.HashSet.empty[Path]
    private val seenStrictAncestors = mutable.HashSet.empty[Path]

    private val collisionIndex = SymlinkPaths.collisionIndex(
      installRoot,
      executablePaths = tool.executables.map(_.path),
      archiveFilePaths = tool.download.archive.toVector.flatMap(_.files.map(_.to)),
      createDirectories = tool.createDirectories,
      archiveDirectoryPaths = tool.download.archive.toVector.flatMap(_.directories.map(_.to))
    )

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
        path   <- linkPath(symlink).left.map(ToolInstallError.StagingFailed(tool.name, _))
        target <- resolveSymlinkTarget(symlink)
        _      <- distinctEnds(symlink, path, target)
        _      <- rejectReservedMetadataOrExecutable(path, target)
        _      <- fileSystem.createLocalSymlink(installRoot, path, target).left.map(message =>
          ToolInstallError.SymlinkFailed(tool.name, path.toString, target.toString, message)
        )
      yield ()

    private def createSudoSymlink(symlink: ResolvedSymlink): Either[ToolInstallError, Unit] =
      policy.allowSudoSymlinks match
        case PolicyOverride.Disabled => Left(ToolInstallError.SudoSymlinkNotAllowed(tool.name))
        case PolicyOverride.Enabled  =>
          for
            path <- linkPath(symlink).left
              .map(message => symlinkFailed(symlink, s"sudo symlink path $message"))
            target <- resolveSymlinkTarget(symlink)
            _      <- distinctEnds(symlink, path, target)
            _      <- rejectReservedMetadataOrExecutable(path, target)
            // GNU and BSD `ln -sfn <target> <path>` create `<path>/<basename(target)>` when
            // `<path>` is an existing directory instead of failing; refuse before invoking sudo.
            _ <- rejectExistingDirectory(path, target)
            _ <- runSudoSymlink(path, target)
            _ <- verifySudoSymlinkIfVisible(path, target)
          yield ()

    private def rejectReservedMetadataOrExecutable(
        path: Path,
        target: Path
    ): Either[ToolInstallError, Unit] =
      val normalizedPath = path.toAbsolutePath.normalize()
      SymlinkPaths.reservedMetadataConflict(installRoot, normalizedPath) match
        case Some(message) =>
          Left(ToolInstallError.SymlinkFailed(tool.name, path.toString, target.toString, message))
        case None if !seenLinkPaths.add(normalizedPath) =>
          Left(ToolInstallError.SymlinkFailed(
            tool.name,
            path.toString,
            target.toString,
            s"duplicate symlink path '$path'"
          ))
        case None if hasNestedSymlinkConflict(normalizedPath) =>
          Left(ToolInstallError.SymlinkFailed(
            tool.name,
            path.toString,
            target.toString,
            s"symlink path '$path' collides with another declared symlink path"
          ))
        case None =>
          recordStrictAncestors(normalizedPath)
          collisionIndex
            .installCollision(normalizedPath)
            .map(ToolInstallError.SymlinkFailed(tool.name, path.toString, target.toString, _))
            .toLeft(())

    private def hasNestedSymlinkConflict(normalizedPath: Path): Boolean =
      seenStrictAncestors.contains(normalizedPath) ||
        Iterator
          .iterate(normalizedPath.getParent)(_.getParent)
          .takeWhile(_ != null)
          .exists(seenLinkPaths.contains)

    private def recordStrictAncestors(normalizedPath: Path): Unit =
      var ancestor = normalizedPath.getParent
      while ancestor != null do
        val _ = seenStrictAncestors.add(ancestor)
        ancestor = ancestor.getParent

    private def rejectExistingDirectory(path: Path, target: Path): Either[ToolInstallError, Unit] =
      if fileSystem.isDirectory(path) then
        Left(ToolInstallError.SymlinkFailed(
          tool.name,
          path.toString,
          target.toString,
          "symlink path is an existing directory"
        ))
      else Right(())

    private def verifySudoSymlinkIfVisible(
        path: Path,
        target: Path
    ): Either[ToolInstallError, Unit] =
      if fileSystem.existsNonSymlink(path) then
        Left(ToolInstallError.SymlinkFailed(
          tool.name,
          path.toString,
          target.toString,
          "symlink path is not a symbolic link after sudo ln"
        ))
      else Right(())

    private def runSudoSymlink(path: Path, target: Path): Either[ToolInstallError, Unit] =
      val cwd = neutralSudoCwd()
      commandExecutor.run(cachedCredentialCheck(cwd)) match
        case Right(()) => runSudoCommand(path, target, cachedSudoSpec(cwd, path, target))
        case Left(error) if error.exitCode.isEmpty =>
          // Spawn error (e.g. missing sudo / EACCES / bad cwd) or timeout: do not prompt for a
          // password into memory only to fail or time out a second time.
          Left(ToolInstallError.SymlinkFailed(
            tool.name,
            path.toString,
            target.toString,
            CommandFailureDetails.render(error)
          ))
        case Left(_) => promptAndRunSudo(cwd, path, target)

    private def promptAndRunSudo(
        cwd: Path,
        path: Path,
        target: Path
    ): Either[ToolInstallError, Unit] =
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
          try runSudoCommand(path, target, passwordSudoSpec(cwd, path, target, password))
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

    private def runSudoCommand(
        path: Path,
        target: Path,
        spec: CommandSpec
    ): Either[ToolInstallError, Unit] = commandExecutor.run(spec).left.map: error =>
      ToolInstallError.SymlinkFailed(
        tool.name,
        path.toString,
        target.toString,
        CommandFailureDetails.render(error)
      )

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
