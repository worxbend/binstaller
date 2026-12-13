package binstaller.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import scala.util.Try

/**
 * Bounded pipe reader that gates reads on `input.available()` so the reader never sits inside an
 * uninterruptible Linux `read(fd)` holding `ProcessPipeInputStream`'s monitor; that keeps
 * `processExited()` free to close the OS pipe fd on child exit and bounds post-exit draining even
 * when a reparented grandchild retains stdio.
 */
private[core] final class BoundedPipeReader(
    input: InputStream,
    drainDeadlineNanos: AtomicReference[Option[Long]]
):
  private val output  = ByteArrayOutputStream()
  private val buffer  = Array.ofDim[Byte](BoundedPipeReader.pipeReadBufferBytes)
  private var stored  = 0
  private var clipped = false
  private var idle: BoundedPipeReader.DrainIdle = BoundedPipeReader.DrainIdle.Active

  def readAll(): String =
    try
      var continue = true
      while continue do continue = step()
    finally
      val _ = Try(input.close())
    val suffix =
      if clipped then
        s"\n... output truncated after ${BoundedPipeReader.capturedOutputLimitBytes} bytes ..."
      else ""
    output.toString(StandardCharsets.UTF_8) + suffix

  private def step(): Boolean =
    val available = availableBytes()
    if available < 0 then false
    else if available > 0 then drainAvailableChunk(available)
    else awaitDataOrSettle()

  private def availableBytes(): Int =
    try input.available()
    catch case _: java.io.IOException => -1

  private def drainAvailableChunk(available: Int): Boolean =
    idle = BoundedPipeReader.DrainIdle.Active
    if isDrainExpired(System.nanoTime()) then false
    else
      val read = readChunk(available.min(buffer.length))
      if read <= 0 then false
      else
        appendBounded(read)
        true

  private def readChunk(length: Int): Int =
    try input.read(buffer, 0, length)
    catch
      // Forced process destruction on timeout/exit can close the pipe mid-read; keep
      // bytes already captured so a secondary stream error never masks the primary exit.
      case _: java.io.IOException => -1

  private def appendBounded(read: Int): Unit =
    val remaining = BoundedPipeReader.capturedOutputLimitBytes - stored
    if remaining > 0 then
      val writable = read.min(remaining)
      output.write(buffer, 0, writable)
      stored += writable
      clipped = clipped || writable < read
    else clipped = true

  private def awaitDataOrSettle(): Boolean = drainDeadlineNanos.get() match
    case None           => sleepPoll()
    case Some(deadline) =>
      val now = System.nanoTime()
      if isPastDeadline(now, deadline) then false
      else
        val idleStart = idle match
          case BoundedPipeReader.DrainIdle.Active =>
            idle = BoundedPipeReader.DrainIdle.IdleSince(now)
            now
          case BoundedPipeReader.DrainIdle.IdleSince(since) => since
        if now - idleStart >= BoundedPipeReader.postExitIdleSettleNanos then false
        else sleepPoll()

  private def isDrainExpired(now: Long): Boolean =
    drainDeadlineNanos.get().exists(isPastDeadline(now, _))

  private def isPastDeadline(now: Long, deadline: Long): Boolean = now - deadline >= 0L

  private def sleepPoll(): Boolean =
    try
      Thread.sleep(BoundedPipeReader.pipePollMillis)
      true
    catch case _: InterruptedException => false

private[core] object BoundedPipeReader:
  private val capturedOutputLimitBytes: Int = 64 * 1024
  private val pipeReadBufferBytes: Int      = 8 * 1024
  private val postExitIdleSettleNanos: Long = Duration.ofMillis(25).toNanos
  private val pipePollMillis: Long          = 2L

  private enum DrainIdle:
    case Active
    case IdleSince(nanos: Long)
