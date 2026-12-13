package binstaller.core

import java.net.http.HttpClient
import java.time.Duration

/**
 * Thread-safe lazily-instantiated `HttpClient` resource scope.
 *
 * Allocates at most one `HttpClient` on first actual HTTP request, closes it deterministically in
 * [[close]] only if it was ever created, and fails closed if accessed after scope exit so a
 * retained installer cannot silently leak a post-scope client.
 */
private[core] final class LazyManagedHttpClient(
    create: () => HttpClient = () => RuntimeHttpClient.create(),
    closeGraceTimeout: Duration = LazyManagedHttpClient.defaultCloseGraceTimeout
) extends AutoCloseable:

  private enum State:
    case Uninitialized
    case Open(client: HttpClient)
    case Closed

  private val lock         = new Object
  private var state: State = State.Uninitialized

  def acquire(): HttpClient = lock.synchronized:
    state match
      case State.Closed => throw new IllegalStateException("HTTP client scope has been closed")
      case State.Open(client)  => client
      case State.Uninitialized =>
        val created = create()
        state = State.Open(created)
        created

  private[core] def isInitialized: Boolean = lock.synchronized:
    state match
      case State.Open(_)                      => true
      case State.Uninitialized | State.Closed => false

  override def close(): Unit =
    val toClose = lock.synchronized:
      val existing = state match
        case State.Open(client)                 => Some(client)
        case State.Uninitialized | State.Closed => None
      state = State.Closed
      existing
    toClose.foreach(closeBounded)

  // JDK 21 HttpClient.close() loops awaitTermination(Duration.ofDays(1)) indefinitely; bound
  // graceful teardown and force shutdownNow() if a remote peer stalls or the thread is interrupted.
  private def closeBounded(client: HttpClient): Unit =
    client.shutdown()
    val terminated =
      try client.awaitTermination(closeGraceTimeout)
      catch
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          false
    if !terminated then client.shutdownNow()

private[core] object LazyManagedHttpClient:
  val defaultCloseGraceTimeout: Duration = Duration.ofSeconds(5)
