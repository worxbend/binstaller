package binstaller.core

import binstaller.config.Sha256Digest

import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat

private[core] object Sha256:

  private[core] val bufferBytes: Int = 64 * 1024

  private val hexFormat: HexFormat = HexFormat.of()

  def newMessageDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

  def newBuffer(): Array[Byte] = Array.ofDim[Byte](bufferBytes)

  def digest(bytes: Array[Byte]): String =
    val digest = newMessageDigest().digest(bytes)
    hex(digest)

  def digestStream(
      input: InputStream,
      maxBytes: Long,
      onLimitExceeded: (Long, Long) => String = BinaryDownloadLimits.maxSizeMessage
  ): Either[String, (Sha256Digest, Long)] =
    digestStream(input, maxBytes, newMessageDigest(), newBuffer(), onLimitExceeded)

  def digestStream(
      input: InputStream,
      maxBytes: Long,
      messageDigest: MessageDigest,
      buffer: Array[Byte],
      onLimitExceeded: (Long, Long) => String
  ): Either[String, (Sha256Digest, Long)] =
    messageDigest.reset()
    var total    = 0L
    var exceeded = false
    checkInterrupted()
    var count = input.read(buffer)
    while count != -1 && !exceeded do
      checkInterrupted()
      total += count
      if total > maxBytes then exceeded = true
      else
        messageDigest.update(buffer, 0, count)
        count = input.read(buffer)
    if exceeded then Left(onLimitExceeded(total, maxBytes))
    else Right(Sha256Digest.trusted(hex(messageDigest.digest())) -> total)

  def hex(bytes: Array[Byte]): String = hexFormat.formatHex(bytes)

  private def checkInterrupted(): Unit = if Thread.currentThread().isInterrupted then
    throw new InterruptedException("SHA-256 hashing interrupted")
