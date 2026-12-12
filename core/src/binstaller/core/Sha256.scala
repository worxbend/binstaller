package binstaller.core

import binstaller.config.Sha256Digest

import java.io.InputStream
import java.security.MessageDigest

private[core] object Sha256:

  def digest(bytes: Array[Byte]): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    hex(digest)

  def digestStream(
      input: InputStream,
      maxBytes: Long,
      onLimitExceeded: (Long, Long) => String = BinaryDownloadLimits.maxSizeMessage
  ): Either[String, (Sha256Digest, Long)] =
    val messageDigest = MessageDigest.getInstance("SHA-256")
    val buffer        = Array.ofDim[Byte](64 * 1024)
    var total         = 0L
    var exceeded      = false
    var count         = input.read(buffer)
    while count != -1 && !exceeded do
      total += count
      if total > maxBytes then exceeded = true
      else
        messageDigest.update(buffer, 0, count)
        count = input.read(buffer)
    if exceeded then Left(onLimitExceeded(total, maxBytes))
    else Right(Sha256Digest.trusted(hex(messageDigest.digest())) -> total)

  def hex(bytes: Array[Byte]): String = bytes.map(byte => f"${byte & 0xff}%02x").mkString
