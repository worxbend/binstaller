package binstaller.core

import java.time.Duration
import scala.util.Try

/** Neutral `Duration` clamping and formatting helpers shared across HTTP and subprocess code. */
private[core] object TimeoutDuration:

  /** Whether `timeout` is zero or negative (caller must check `timeout != null` separately). */
  def isNonPositive(timeout: Duration): Boolean = timeout.isZero || timeout.isNegative

  /**
   * Total conversion of a positive `Duration` to nanoseconds, clamping overflow to `Long.MaxValue`.
   */
  def clampPositiveNanos(timeout: Duration): Long =
    if timeout == null || isNonPositive(timeout) then 0L
    else Try(timeout.toNanos).getOrElse(Long.MaxValue)

  /**
   * Format a timeout duration for diagnostics, rendering whole seconds as `Ns` and positive
   * sub-second durations as `Nms` (or `Nns` when below 1 ms) rather than truncating to `0s`.
   */
  def format(timeout: Duration): String =
    if timeout == null then "0s"
    else if isNonPositive(timeout) then s"${timeout.toSeconds}s"
    else if timeout.toSeconds > 0L && timeout.toNanosPart == 0 then s"${timeout.toSeconds}s"
    else
      Try(timeout.toMillis).toOption match
        case Some(millis) if millis > 0L => s"${millis}ms"
        case Some(_)                     => s"${timeout.toNanos}ns"
        case None                        => s"${timeout.toSeconds}s"
