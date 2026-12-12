package binstaller.core

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using
import scala.util.control.NonFatal

/**
 * Allocates the temporary files that hold downloaded artifacts.
 *
 * A signal exit skips every `finally`, so the artifact of an in-flight download would outlive the
 * run, up to the download size cap each. Two reclaim paths cover that. Each new file is registered
 * for deletion at exit (and deregistered on normal discard so long-lived JVMs do not accumulate
 * entries), which reaches Ctrl-C and SIGTERM. Leftovers of a killed or crashed run are swept before
 * the next file is created.
 */
private[core] final class DownloadArtifactFiles(
    val directory: Path,
    val deleteAtExit: Path => Unit,
    now: () => Instant
):

  def create(): Path =
    sweepStale()
    val artifact =
      Files.createTempFile(directory, DownloadArtifactFiles.prefix, DownloadArtifactFiles.suffix)
    try
      deleteAtExit(artifact)
      artifact
    catch
      case NonFatal(error) =>
        val _ = Try(Files.deleteIfExists(artifact))
        throw error

  // Best effort: a sweep that cannot list or delete must not fail the download it precedes.
  private def sweepStale(): Unit =
    val staleBefore = now().minus(DownloadArtifactFiles.staleAfter)
    val _           = Try:
      Using.resource(Files.newDirectoryStream(directory, DownloadArtifactFiles.glob)): artifacts =>
        artifacts.iterator().asScala.filter(isOlderThan(_, staleBefore)).foreach: stale =>
          val _ = Try(Files.deleteIfExists(stale))

  private def isOlderThan(artifact: Path, staleBefore: Instant): Boolean =
    Try(Files.getLastModifiedTime(artifact, LinkOption.NOFOLLOW_LINKS).toInstant).toOption
      .exists(_.isBefore(staleBefore))

private[core] object DownloadArtifactFiles:
  private val prefix = "binstaller-download-"
  private val suffix = ".artifact"
  private val glob   = s"$prefix*$suffix"

  // A live artifact is written for at most the body timeout and staged within minutes, so a file
  // untouched for this long belongs to no running download. Younger files are never swept, because
  // several binstaller processes can download at once.
  private val staleAfter: Duration = Duration.ofHours(1)

  private val registeredForExit = ConcurrentHashMap.newKeySet[Path]()
  private val hookInstalled     = AtomicBoolean(false)

  private def ensureShutdownHook(): Unit = if hookInstalled.compareAndSet(false, true) then
    try
      Runtime.getRuntime.addShutdownHook(
        new Thread(
          () =>
            registeredForExit.iterator().asScala.foreach: path =>
              val _ = Try(Files.deleteIfExists(path))
          ,
          "binstaller-artifact-cleanup"
        )
      )
    catch
      case error: IllegalStateException =>
        hookInstalled.set(false)
        throw error

  /**
   * Registers an artifact for deletion when the JVM exits, the reclaim path for Ctrl-C.
   *
   * Uses a deregisterable set instead of `File.deleteOnExit()` so long-running embedded callers do
   * not leak path strings in `java.io.DeleteOnExitHook`.
   */
  val exitDeletion: Path => Unit = artifact =>
    val _ = registeredForExit.add(artifact)
    try ensureShutdownHook()
    catch
      case error: IllegalStateException =>
        val _ = registeredForExit.remove(artifact)
        throw error

  /** Deregister an artifact once it has been deleted or discarded normally. */
  def deregisterExitDeletion(artifact: Path): Unit =
    val _ = registeredForExit.remove(artifact)

  /** Current number of artifacts registered for exit deletion (for tests). */
  private[core] def registeredExitDeletionCount: Int = registeredForExit.size()

  /** Artifact files in the system temp directory, deleted when the process exits. */
  def systemTemp: DownloadArtifactFiles = DownloadArtifactFiles(
    Path.of(System.getProperty("java.io.tmpdir")),
    exitDeletion,
    () => Instant.now()
  )
