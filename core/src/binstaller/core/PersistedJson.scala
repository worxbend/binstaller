package binstaller.core

import binstaller.config.Diagnostics

import java.nio.ByteBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import scala.collection.immutable.ArraySeq
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using
import scala.util.control.NonFatal
import upickle.default.ReadWriter
import upickle.default.Reader
import upickle.default.Writer
import upickle.default.read
import upickle.default.write

private[core] enum PersistedJsonReadError:
  case ReadFailed(message: String)
  case DecodeFailed(message: String)

private[core] object PersistedJson:

  // Bounds reads of persisted state and lock JSON files so pointing --state or --lock-file at a
  // huge file, device node, or FIFO fails with a typed ReadFailed instead of OutOfMemoryError.
  private val maxJsonFileBytes: Int                  = 16 * 1024 * 1024
  private val followLinkOptions: Array[LinkOption]   = Array.empty[LinkOption]
  private val noFollowLinkOptions: Array[LinkOption] = Array(LinkOption.NOFOLLOW_LINKS)

  val pathMustNameFileMessage: String = "path must name a file"

  def namesFilePath(raw: Path, normalized: Path): Boolean = raw != null && normalized != null &&
    hasFileName(raw) && hasFileName(raw.normalize()) && hasFileName(normalized)

  private def hasFileName(path: Path): Boolean = Option(path.getFileName).map(_.toString).exists:
    name =>
      name.nonEmpty && name != "." && name != ".."

  private def isFilePath(path: Path): Boolean = path != null &&
    namesFilePath(path, path.toAbsolutePath.normalize())

  private[core] def strictUtf8Decoder(): CharsetDecoder = StandardCharsets.UTF_8
    .newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)

  def load[A: Reader](
      path: Path,
      followLinks: Boolean = true
  ): Either[PersistedJsonReadError, Option[A]] =
    val linkOptions = if followLinks then followLinkOptions else noFollowLinkOptions
    Try(readBoundedUtf8(path, linkOptions).flatMap(decodeNonNull[A])) match
      case Success(result)                 => result
      case Failure(_: NoSuchFileException) => Right(None)
      case Failure(DecodeFailure(message)) => Left(PersistedJsonReadError.DecodeFailed(message))
      case Failure(error)                  =>
        Left(PersistedJsonReadError.ReadFailed(Diagnostics.describeReadFailure(error)))

  private def readBoundedUtf8(
      path: Path,
      linkOptions: Array[LinkOption]
  ): Either[PersistedJsonReadError, String] =
    val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], linkOptions*)
    if attrs.isSymbolicLink then
      Left(PersistedJsonReadError.ReadFailed("symbolic links are not allowed"))
    else if !attrs.isRegularFile then
      Left(PersistedJsonReadError.ReadFailed("path is not a regular file"))
    else
      val openOptions: Seq[OpenOption] = ArraySeq.unsafeWrapArray(linkOptions)
      val bytes = Using.resource(Files.newInputStream(path, openOptions*)): input =>
        input.readNBytes(maxJsonFileBytes + 1)
      if bytes.length > maxJsonFileBytes then
        Left(PersistedJsonReadError.ReadFailed(
          s"JSON file is larger than $maxJsonFileBytes bytes"
        ))
      else Right(strictUtf8Decoder().decode(ByteBuffer.wrap(bytes)).toString)

  private def decodeNonNull[A: Reader](
      text: String
  ): Either[PersistedJsonReadError, Option[A]] =
    val decoded = read[A](text)
    if decoded == null then
      Left(PersistedJsonReadError.DecodeFailed("expected JSON object, found null"))
    else Right(Some(decoded))

  def writeJsonAtomically[A: Writer](path: Path, value: A): Either[String, Unit] =
    if !isFilePath(path) then Left(pathMustNameFileMessage)
    else
      val encoded =
        try Right(write(value, indent = 2))
        catch case NonFatal(error) => Left(Diagnostics.describe(error))
      encoded.flatMap(writeAtomically(path, _))

  def writeAtomically(
      path: Path,
      contents: String,
      temporaryPath: (Path, Path) => Path = uniqueTemporaryPath
  ): Either[String, Unit] =
    if !isFilePath(path) then Left(pathMustNameFileMessage)
    else
      val parent    = SafePaths.parentOrCwd(path)
      val temp      = temporaryPath(parent, path)
      var ownedTemp = Option.empty[Path]
      try
        Files.createDirectories(parent)
        val output =
          Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        ownedTemp = Some(temp)
        Using.resource(output)(_.write(contents.getBytes(StandardCharsets.UTF_8)))
        val _ = SafePaths.moveReplacing(temp, path)
        ownedTemp = None
        Right(())
      catch case NonFatal(error) => Left(Diagnostics.describe(error))
      finally
        ownedTemp.foreach: p =>
          val _ = Try(Files.deleteIfExists(p))

  /**
   * Wrap a uPickle `ReadWriter` so `null` aborts both decoding and encoding instead of bypassing
   * `bimap` or producing `null` for required domain values, and run `validate` on every non-null
   * value to reject `null` in required fields, optional `Some(null)` values, or collection
   * elements.
   *
   * uPickle's `OptionReader` and `OptionWriter` intercept JSON `null` / `None` before delegating to
   * the inner codec, so optional fields keep their existing JSON `null` compatibility.
   */
  def strictReadWriter[A](base: ReadWriter[A], label: String)(
      validate: A => Unit
  ): ReadWriter[A] =
    val validatedReader: Reader[A] = base.map: value =>
      if value == null then throw upickle.core.Abort(s"expected $label, found null")
      validate(value)
      value
    new ReadWriter.Delegate[A](validatedReader):
      override def isJsonDictKey: Boolean   = base.isJsonDictKey
      override def visitNull(index: Int): A =
        throw upickle.core.Abort(s"expected $label, found null")
      override def write[V](out: upickle.core.Visitor[?, V], v: A): V = write0(out, v)
      def write0[V](out: upickle.core.Visitor[?, V], v: A): V         =
        if v == null then throw upickle.core.Abort(s"expected $label, found null")
        validate(v)
        base.write0(out, v)

  def requireField(value: AnyRef, fieldName: String): Unit =
    if value == null then throw upickle.core.Abort(s"field '$fieldName' must not be null")

  def requireOptionField(value: Option[?], fieldName: String): Unit =
    requireField(value, fieldName)
    value match
      case Some(null)     => throw upickle.core.Abort(s"field '$fieldName' must not contain null")
      case Some(_) | None => ()

  def requireVectorElements[A <: AnyRef](values: Vector[A], fieldName: String): Unit =
    requireField(values, fieldName)
    if values.exists(_ == null) then
      throw upickle.core.Abort(s"field '$fieldName' must not contain null elements")

  private def uniqueTemporaryPath(parent: Path, target: Path): Path =
    val fileName = Option(target.getFileName).fold("file")(_.toString)
    parent.resolve(s".$fileName.tmp-${UUID.randomUUID()}")

  private object DecodeFailure:

    def unapply(error: Throwable): Option[String] = error match
      case _: (upickle.core.Abort | upickle.core.AbortException |
            upickle.core.TraceVisitor.TraceException) =>
        val location = Option(error.getMessage).filter(_.nonEmpty)
        val reason   = Diagnostics.describe(rootCause(error))
        Some(location.filter(_ != reason).fold(reason)(at => s"$reason at $at"))
      case _ => None

    private def rootCause(error: Throwable): Throwable =
      Diagnostics.causeChain(error).foldLeft(error)((_, next) => next)
