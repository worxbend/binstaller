package binstaller.core

import binstaller.config.Diagnostics

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import scala.annotation.tailrec
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using
import scala.util.control.NonFatal
import upickle.default.Reader
import upickle.default.read

private[core] enum PersistedJsonReadError:
  case ReadFailed(message: String)
  case DecodeFailed(message: String)

private[core] object PersistedJson:

  // Bounds reads of persisted state and lock JSON files so pointing --state or --lock-file at a
  // huge file, device node, or FIFO fails with a typed ReadFailed instead of OutOfMemoryError.
  private val maxJsonFileBytes: Int = 16 * 1024 * 1024

  def load[A: Reader](
      path: Path,
      followLinks: Boolean = true
  ): Either[PersistedJsonReadError, Option[A]] =
    val linkOptions: Array[LinkOption] =
      if followLinks then Array.empty[LinkOption] else Array(LinkOption.NOFOLLOW_LINKS)
    val openOptions: Array[OpenOption] =
      if followLinks then Array.empty[OpenOption] else Array(LinkOption.NOFOLLOW_LINKS)
    Try:
      val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], linkOptions*)
      if attrs.isSymbolicLink then
        Left(PersistedJsonReadError.ReadFailed("symbolic links are not allowed"))
      else if !attrs.isRegularFile then
        Left(PersistedJsonReadError.ReadFailed("path is not a regular file"))
      else
        val bytes = Using.resource(Files.newInputStream(path, openOptions*)): input =>
          input.readNBytes(maxJsonFileBytes + 1)
        if bytes.length > maxJsonFileBytes then
          Left(PersistedJsonReadError.ReadFailed(
            s"JSON file is larger than $maxJsonFileBytes bytes"
          ))
        else
          val decoder = StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
          val text = decoder.decode(ByteBuffer.wrap(bytes)).toString
          Right(Some(read[A](text)))
    match
      case Success(result)                 => result
      case Failure(_: NoSuchFileException) => Right(None)
      case Failure(DecodeFailure(message)) => Left(PersistedJsonReadError.DecodeFailed(message))
      case Failure(error)                  =>
        Left(PersistedJsonReadError.ReadFailed(Diagnostics.describeReadFailure(error)))

  def writeAtomically(
      path: Path,
      contents: String,
      temporaryPath: (Path, Path) => Path = uniqueTemporaryPath
  ): Either[String, Unit] =
    if path == null || Option(path.getFileName).isEmpty then Left("path must name a file")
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
      val seen = Collections.newSetFromMap(new IdentityHashMap[Throwable, java.lang.Boolean]())

      @tailrec
      def loop(current: Throwable): Throwable =
        val _     = seen.add(current)
        val cause = current.getCause
        if cause != null && !seen.contains(cause) then loop(cause)
        else current

      loop(error)
