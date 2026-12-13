package binstaller.core

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Objects
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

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
  private val lastSweep = new AtomicReference[Instant](null)

  def create(): Path =
    sweepStaleIfDue()
    val artifact =
      Files.createTempFile(directory, DownloadArtifactFiles.prefix, DownloadArtifactFiles.suffix)
    var registered = false
    try
      deleteAtExit(artifact)
      registered = true
      artifact
    finally
      if !registered then
        val _ = Try(Files.deleteIfExists(artifact))

  // Best effort, throttled to at most once per `staleAfter` window on this instance so parallel
  // downloads do not repeatedly scan the entire temp directory or race deleting the same orphans.
  private def sweepStaleIfDue(): Unit =
    val current     = now()
    val previous    = lastSweep.get()
    val shouldSweep = previous == null ||
      !current.isBefore(previous.plus(DownloadArtifactFiles.staleAfter))
    if shouldSweep && lastSweep.compareAndSet(previous, current) then
      val staleBefore = current.minus(DownloadArtifactFiles.staleAfter)
      val _           = Try:
        Using.resource(Files.newDirectoryStream(directory, DownloadArtifactFiles.glob)):
          artifacts =>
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

  private[core] final class ExitDeletionRegistry(registerHook: Thread => Unit):
    private val registeredForExit       = ConcurrentHashMap.newKeySet[Path]()
    private val hookLock                = new Object
    @volatile private var hookInstalled = false

    private def ensureShutdownHook(): Unit = if !hookInstalled then
      hookLock.synchronized:
        if !hookInstalled then
          registerHook(
            new Thread(
              () =>
                registeredForExit.iterator().asScala.foreach: path =>
                  val _ = Try(Files.deleteIfExists(path))
              ,
              "binstaller-artifact-cleanup"
            )
          )
          hookInstalled = true

    def register(artifact: Path): Unit =
      val validArtifact = Objects.requireNonNull(artifact, "artifact must not be null")
      val _             = registeredForExit.add(validArtifact)
      var registered    = false
      try
        ensureShutdownHook()
        registered = true
      finally
        if !registered then
          val _ = registeredForExit.remove(validArtifact)

    def deregister(artifact: Path): Unit = if artifact != null then
      val _ = registeredForExit.remove(artifact)

    def registeredCount: Int = registeredForExit.size()

  private val defaultExitRegistry = ExitDeletionRegistry(Runtime.getRuntime.addShutdownHook)

  /**
   * Registers an artifact for deletion when the JVM exits, the reclaim path for Ctrl-C.
   *
   * Uses a deregisterable set instead of `File.deleteOnExit()` so long-running embedded callers do
   * not leak path strings in `java.io.DeleteOnExitHook`.
   */
  val exitDeletion: Path => Unit = defaultExitRegistry.register

  /** Deregister an artifact once it has been deleted or discarded normally. */
  def deregisterExitDeletion(artifact: Path): Unit = defaultExitRegistry.deregister(artifact)

  /** Idempotently delete `artifact` (best effort) and deregister exit-deletion cleanup. */
  def discard(artifact: Path): Unit = if artifact != null then
    try
      val _ = Try(Files.deleteIfExists(artifact))
    finally deregisterExitDeletion(artifact)

  /** Current number of artifacts registered for exit deletion (for tests). */
  private[core] def registeredExitDeletionCount: Int = defaultExitRegistry.registeredCount

  /** Artifact files in the system temp directory, deleted when the process exits. */
  def systemTemp: DownloadArtifactFiles = DownloadArtifactFiles(
    Path.of(System.getProperty("java.io.tmpdir")),
    exitDeletion,
    () => Instant.now()
  )
