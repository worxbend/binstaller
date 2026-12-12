package binstaller.core

import binstaller.config.Sha256Digest

private[core] object Sha256SumChecksumFile:

  /** Outcome of looking up a filename in a sha256sum-style checksum file. */
  enum Lookup:
    case Found(hash: Sha256Digest)
    case NotFound
    case Ambiguous(paths: Vector[String])

  // Prefer an exact path match so a checksum file listing several platforms (e.g. `linux/tool` and
  // `darwin/tool`) never silently resolves the wrong entry for a requested basename. Only when no
  // exact path matches do we fall back to basename matching, and any real collision is surfaced as
  // Ambiguous instead of quietly picking the first line.
  def find(content: String, file: String): Lookup =
    val entries = content.linesIterator.flatMap(parseLine).toVector
    entries.filter((_, candidate) => candidate == file) match
      case Vector((hash, _)) => Lookup.Found(hash)
      case Vector()          => entries.filter((_, candidate) => fileName(candidate) == file) match
          case Vector((hash, _)) => Lookup.Found(hash)
          case Vector()          => Lookup.NotFound
          case many              => Lookup.Ambiguous(many.map((_, candidate) => candidate))
      case many =>
        // Duplicate exact lines carrying the same digest are harmless; conflicting digests for the
        // same requested path must never be silently disambiguated. Digests are normalized at
        // construction, so `distinct` no longer depends on the file's letter case.
        many.map((hash, _) => hash).distinct match
          case Vector(hash) => Lookup.Found(hash)
          case _            => Lookup.Ambiguous(many.map((_, candidate) => candidate))

  private def parseLine(line: String): Option[(Sha256Digest, String)] =
    // Never trim the line: the filename is part of it and may legitimately end with spaces.
    if line.isBlank || line.startsWith("#") then None
    else
      // GNU coreutils prefixes a line with `\` when the filename contains a backslash or newline,
      // escaping those characters in the filename token that follows the digest.
      val escaped = line.startsWith("\\")
      val body    = if escaped then line.drop(1) else line
      // A line whose first token is not a valid digest is skipped, exactly as the old regex
      // rejection did -- checksum files routinely carry headers and comments.
      body.split("\\s+", 2).toVector match
        case Vector(hash, path) => Sha256Digest.fromString(hash).toOption.map: digest =>
            val name = path.stripPrefix("*")
            digest -> (if escaped then unescape(name) else name)
        case _ => None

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
    path.split('/').toVector.filter(_.nonEmpty).lastOption.getOrElse(path)
