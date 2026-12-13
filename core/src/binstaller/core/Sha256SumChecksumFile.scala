package binstaller.core

import binstaller.config.Sha256Digest

import scala.collection.mutable

private[core] object Sha256SumChecksumFile:

  /** Outcome of looking up a filename in a sha256sum-style checksum file. */
  enum Lookup:
    case Found(hash: Sha256Digest)
    case NotFound
    case Conflicting(path: String)
    case Ambiguous(paths: Vector[String])

  /** Pre-indexed checksum file allowing O(1) lookups across multiple tools sharing one URL. */
  final class Index private[Sha256SumChecksumFile] (
      exact: Map[String, Vector[Sha256Digest]],
      byBaseName: Map[String, Vector[(Sha256Digest, String)]]
  ):

    def find(file: String): Lookup = exact.get(file) match
      case Some(hashes) => resolveExact(file, hashes)
      case None         => byBaseName.get(file).fold(Lookup.NotFound)(resolveByBaseName)

    private def resolveExact(file: String, hashes: Vector[Sha256Digest]): Lookup =
      // Duplicate exact lines carrying the same digest are harmless; conflicting digests for the
      // same requested path must never be silently disambiguated. Digests are normalized at
      // construction, so `distinct` no longer depends on the file's letter case.
      val unique = if hashes.size == 1 then hashes else hashes.distinct
      unique match
        case Vector(hash) => Lookup.Found(hash)
        case _            => Lookup.Conflicting(file)

    private def resolveByBaseName(entries: Vector[(Sha256Digest, String)]): Lookup =
      // Deduplicate identical (digest, path) lines just like exact lookup, while still
      // reporting conflicting digests on one path or multiple distinct paths.
      val unique = if entries.size == 1 then entries else entries.distinct
      unique match
        case Vector((hash, _)) => Lookup.Found(hash)
        case distinctEntries   => distinctEntries.map(_._2).distinct match
            case Vector(singlePath) => Lookup.Conflicting(singlePath)
            case paths              => Lookup.Ambiguous(paths)

  /** Build an index of all valid entries in `content` in one O(L) pass. */
  def index(content: String): Index =
    val exact      = mutable.HashMap.empty[String, mutable.ArrayBuffer[Sha256Digest]]
    val byBaseName = mutable.HashMap.empty[String, mutable.ArrayBuffer[(Sha256Digest, String)]]
    content.linesIterator.foreach: line =>
      parseLine(line).foreach: (digest, candidate) =>
        val _ = exact.getOrElseUpdate(candidate, mutable.ArrayBuffer.empty) += digest
        val _ = byBaseName
          .getOrElseUpdate(fileName(candidate), mutable.ArrayBuffer.empty) += (digest -> candidate)
    Index(
      exact.view.mapValues(_.toVector).toMap,
      byBaseName.view.mapValues(_.toVector).toMap
    )

  // Prefer an exact path match so a checksum file listing several platforms (e.g. `linux/tool` and
  // `darwin/tool`) never silently resolves the wrong entry for a requested basename. Only when no
  // exact path matches do we fall back to basename matching, and any real collision is surfaced as
  // Ambiguous instead of quietly picking the first line.
  def find(content: String, file: String): Lookup = index(content).find(file)

  private def parseLine(line: String): Option[(Sha256Digest, String)] =
    // Never trim the line: the filename is part of it and may legitimately end with spaces.
    if line.isBlank || line.startsWith("#") then None
    else
      // GNU coreutils prefixes a line with `\` when the filename contains a backslash or newline,
      // escaping those characters in the filename token that follows the digest.
      val escaped = line.startsWith("\\")
      val body    = line.stripPrefix("\\")
      // A line whose first token is not a valid 64-hex digest followed by whitespace is skipped --
      // checksum files routinely carry headers and comments.
      val hexLen = Sha256Digest.hexLength
      if body.length <= hexLen || !isRegexWhitespace(body.charAt(hexLen)) then None
      else
        for
          digest <- Sha256Digest.fromString(body.substring(0, hexLen)).toOption
          path   <- extractPathToken(body, escaped)
        yield digest -> path

  private def extractPathToken(body: String, escaped: Boolean): Option[String] =
    var pathStart = Sha256Digest.hexLength
    while pathStart < body.length && isRegexWhitespace(body.charAt(pathStart)) do
      pathStart += 1
    val name = body.substring(pathStart).stripPrefix("*")
    if name.isEmpty then None
    else Some(if escaped then unescape(name) else name)

  private def isRegexWhitespace(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\n' ||
    ch == '\u000b' || ch == '\f' || ch == '\r'

  private def unescape(value: String): String =
    val builder = new java.lang.StringBuilder(value.length)
    var index   = 0
    while index < value.length do
      if value.charAt(index) == '\\' && index + 1 < value.length then
        value.charAt(index + 1) match
          case '\\' =>
            val _ = builder.append('\\')
            index += 2
          case 'n' =>
            val _ = builder.append('\n')
            index += 2
          case 'r' =>
            val _ = builder.append('\r')
            index += 2
          case _ =>
            val _ = builder.append('\\')
            index += 1
      else
        val _ = builder.append(value.charAt(index))
        index += 1
    builder.toString

  private def fileName(path: String): String =
    var end = path.length
    while end > 0 && path.charAt(end - 1) == '/' do end -= 1
    if end == 0 then path
    else
      val slash = path.lastIndexOf('/', end - 1)
      if slash < 0 then
        if end == path.length then path else path.substring(0, end)
      else path.substring(slash + 1, end)
