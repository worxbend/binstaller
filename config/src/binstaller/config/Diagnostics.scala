package binstaller.config

import java.nio.charset.CharacterCodingException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Renders a throwable as a user-facing message that is never the literal "null".
 *
 * `Throwable.getMessage` is nullable, and several exceptions this program actually hits have no
 * message at all: `NullPointerException`, `IOException()` thrown from a closed stream, and a number
 * of `java.nio.file` and `java.net` constructions. Interpolating one of those straight into a
 * diagnostic produces user-facing output like `staging: null` or `download: <url>: null`, which
 * names neither what failed nor why.
 *
 * This lives in `config`, the lowest module, so `core` and `cli` can both use it without adding an
 * edge to the module graph.
 */
private[binstaller] object Diagnostics:

  /**
   * Lazily walk `error` and its causal chain without looping on cyclic `getCause` graphs.
   *
   * Stops before repeating any throwable instance (compared by object identity, since custom
   * throwables may override `equals`/`hashCode`).
   */
  def causeChain(error: Throwable): Iterator[Throwable] = new Iterator[Throwable]:
    private val seen =
      Collections.newSetFromMap(new IdentityHashMap[Throwable, java.lang.Boolean]())
    private var current: Throwable = error

    override def hasNext: Boolean = current != null

    override def next(): Throwable =
      if current == null then throw new NoSuchElementException("empty cause chain")
      val head = current
      val _    = seen.add(head)
      val next = head.getCause
      current = if next != null && !seen.contains(next) then next else null
      head

  /**
   * Message text for `error`, falling back to the deepest non-cyclic cause's non-blank message and
   * finally to its class name.
   *
   * A present non-blank message is returned unchanged, with one exception: a `java.nio.file`
   * failure whose message is only a path gains its reason, as in
   * `/opt/apps/.tool.stage-1: permission denied`.
   */
  def describe(error: Throwable): String =
    if error == null then ""
    else
      var last = error
      causeChain(error)
        .flatMap: current =>
          last = current
          Option(current.getMessage)
            .filter(_.trim.nonEmpty)
            .map(message =>
              unstatedFileReason(current).fold(message)(reason => s"$message: $reason")
            )
        .nextOption()
        .getOrElse(last.getClass.getName)

  /**
   * Message for a failed file read whose caller already names the path: the reason alone, where
   * `describe` would repeat the path in front of it.
   */
  def describeReadFailure(error: Throwable): String = error match
    case _: CharacterCodingException => "file is not valid UTF-8 text"
    case other                       => unstatedFileReason(other).getOrElse(describe(other))

  /**
   * Why a `java.nio.file` operation failed, when the exception says so only through its type.
   *
   * Such an exception carries the path as its whole message. Printed as is, a read-only apps
   * directory and a missing file both render as a bare path.
   */
  private def unstatedFileReason(error: Throwable): Option[String] = error match
    case failure: FileSystemException if Option(failure.getReason).isEmpty =>
      failure match
        case _: NoSuchFileException        => Some("no such file")
        case _: AccessDeniedException      => Some("permission denied")
        case _: FileAlreadyExistsException => Some("already exists")
        case _: DirectoryNotEmptyException => Some("directory not empty")
        case _                             => None
    case _ => None
