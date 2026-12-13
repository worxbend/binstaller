package binstaller.core

import binstaller.config.Diagnostics

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.UUID
import scala.annotation.tailrec
import scala.util.Failure
import scala.util.Success
import scala.util.Try

private[core] final class StagedReplacement(onWarning: String => Unit):
  // Move `source` onto a fresh random sibling name without REPLACE_EXISTING: the move itself
  // claims the name atomically, so a name claimed between naming and moving is retried with a new
  // name instead of being blindly overwritten. This replaces the old create-temp-dir-then-delete
  // dance, whose delete left a window for a third party to claim the name.
  private val freshSiblingAttempts = 3

  def replace(
      stagedInstall: StagedInstall
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    val installDir   = stagedInstall.installDir
    val parent       = SafePaths.parentOrCwd(installDir)
    val backupPrefix = StaleTempSweeper.prefix(installDir, StaleTempSweeper.TempKind.Backup)
    replaceWithBackup(stagedInstall, installDir, parent, backupPrefix)

  private def replaceWithBackup(
      stagedInstall: StagedInstall,
      installDir: Path,
      parent: Path,
      backupPrefix: String
  ): Either[InstallFileSystemError.ReplacementFailed, Unit] =
    val hadExisting = Files.exists(installDir, LinkOption.NOFOLLOW_LINKS)
    // Assigned before the staged move is attempted, so a failure of that move still knows where
    // the old install was put.
    var backupDir = Option.empty[Path]
    val result    = Try:
      if hadExisting then backupDir = Some(moveToFreshSibling(installDir, parent, backupPrefix))
      val _ = Files.move(stagedInstall.stagingDir, installDir, StandardCopyOption.REPLACE_EXISTING)

    result match
      case Success(_) =>
        backupDir.foreach: dir =>
          warnOnResidue("backup directory", dir, SafePaths.deleteRecursively(dir))
        Right(())
      case Failure(error) =>
        // If the final move fails after moving the old install aside, attempt to restore it so a
        // failed upgrade does not silently leave the tool missing.
        val restoreError = restoreBackup(installDir, backupDir)
        val message      = restoreError match
          case Some(restore) => s"${Diagnostics.describe(error)}; rollback failed: $restore"
          case None          => Diagnostics.describe(error)
        Left(InstallFileSystemError.ReplacementFailed(message))

  @tailrec
  private def moveToFreshSibling(
      source: Path,
      parent: Path,
      prefix: String,
      attemptsLeft: Int = freshSiblingAttempts
  ): Path =
    val candidate = parent.resolve(s"$prefix${UUID.randomUUID()}")
    Try(Files.move(source, candidate)) match
      case Success(moved) =>
        resetAge(moved)
        moved
      case Failure(_: FileAlreadyExistsException) if attemptsLeft > 1 =>
        moveToFreshSibling(source, parent, prefix, attemptsLeft - 1)
      case Failure(error) => throw error

  // A rename keeps the directory's modification time, so the backup of an install made last month
  // would look a month stale to sweepStaleSiblings the moment it exists. Best effort on purpose:
  // the directory is already moved, and a failure here must not turn into a rollback. Never touch
  // symbolic links because Files.setLastModifiedTime follows them and would mutate an external
  // target.
  private def resetAge(moved: Path): Unit = if !Files.isSymbolicLink(moved) then
    val _ = Try(Files.setLastModifiedTime(moved, FileTime.from(Instant.now())))

  private[core] def restoreBackup(
      installDir: Path,
      backupDir: Option[Path]
  ): Option[String] = backupDir.filter(Files.exists(_, LinkOption.NOFOLLOW_LINKS)) match
    case None         => None
    case Some(backup) =>
      val restored = Try:
        if Files.exists(installDir, LinkOption.NOFOLLOW_LINKS) then
          // Move the failed partial install aside instead of deleting it, so the backup is never
          // the only surviving copy if the restore move below also fails. The aside is reclaimed
          // by sweepStaleSiblings on the next run even if we crash here.
          val parent       = SafePaths.parentOrCwd(installDir)
          val corruptAside = moveToFreshSibling(
            installDir,
            parent,
            StaleTempSweeper.prefix(installDir, StaleTempSweeper.TempKind.Corrupt)
          )
          val _ = Files.move(backup, installDir, StandardCopyOption.REPLACE_EXISTING)
          warnOnResidue("corrupt aside", corruptAside, SafePaths.deleteRecursively(corruptAside))
        else
          val _ = Files.move(backup, installDir, StandardCopyOption.REPLACE_EXISTING)
      restored match
        case Success(_)     => None
        case Failure(error) => Some(Diagnostics.describe(error))

  private def warnOnResidue(purpose: String, root: Path, residue: Vector[Path]): Unit =
    if residue.nonEmpty then
      val raw =
        s"warning: could not fully remove $purpose $root; undeletable: ${residue.mkString(", ")}"
      val _ = Try(onWarning(RenderSafety.display(raw)))
