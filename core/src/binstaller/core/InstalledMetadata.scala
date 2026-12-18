package binstaller.core

import binstaller.config.Sha256Digest

import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.io.Writer
import java.nio.file.Path
import java.util.Objects
import scala.collection.mutable
import scala.util.Using

/** One installed file's relative path paired with its SHA-256 digest. */
final case class InstalledFileChecksum(relativePath: String, sha256: Sha256Digest)

/**
 * Version and integrity metadata persisted inside an installed tool directory.
 *
 * `installSpecSha256` is the digest of the resolved install spec that produced the directory (see
 * [[InstalledMetadata.installSpecSha256For]]). `None` means the metadata was written before
 * binstaller recorded that digest, or a port did not persist it; it never justifies a skip.
 */
final case class InstalledMetadata(
    version: String,
    artifactSha256: Sha256Digest,
    fileChecksums: Vector[InstalledFileChecksum],
    installSpecSha256: Option[Sha256Digest] = None
)

/** Parsed `.binstaller-checksum` body, including the optional install-spec header. */
private[core] final case class ChecksumFileContents(
    artifactSha256: Sha256Digest,
    installSpecSha256: Option[Sha256Digest],
    fileChecksums: Vector[InstalledFileChecksum]
)

/** Wire-format codec and reserved filenames for installed version and checksum metadata. */
object InstalledMetadata:

  /** Reserved filename storing the installed version marker inside each tool directory. */
  val versionFileName: String = ".binstaller-version"

  /** Reserved filename storing artifact and installed file SHA-256 digests in a tool directory. */
  val checksumFileName: String = ".binstaller-checksum"

  /** All reserved metadata filenames managed by binstaller inside a tool install directory. */
  val metadataFileNames: Set[String] = Set(versionFileName, checksumFileName)

  private val checksumHeaderLine: String      = "# binstaller-checksum v1"
  private val artifactHeaderKey: String       = "# artifact-sha256:"
  private val artifactHeaderPrefix: String    = "# artifact-sha256: "
  private val installSpecHeaderKey: String    = "# install-spec-sha256:"
  private val installSpecHeaderPrefix: String = "# install-spec-sha256: "
  private val checksumSeparatorLength: Int    = 2
  private val checksumPathOffset: Int         = Sha256Digest.hexLength + checksumSeparatorLength

  /** Render `.binstaller-version` as a single trimmed line terminated by a newline. */
  def renderVersionFile(version: String): String =
    val validVersion = Objects.requireNonNull(version, "version must not be null")
    s"${trimSpaces(validVersion)}\n"

  /** Parse `.binstaller-version` as a trimmed non-empty single line without ISO control chars. */
  def parseVersionFile(content: String): Option[String] =
    if content == null then None
    else
      val withoutTrailingEol = content.stripSuffix("\n").stripSuffix("\r")
      val trimmed            = trimSpaces(withoutTrailingEol)
      if trimmed.isEmpty || trimmed.exists(Character.isISOControl) then None
      else Some(trimmed)

  /**
   * Digest of `tool`'s resolved install spec, as apply records it in `.binstaller-checksum`.
   *
   * For ports and test doubles that synthesise metadata instead of writing it through the default
   * [[InstalledMetadataPort.writeInstalledMetadata]]. Throws `NullPointerException` when `tool` or
   * one of its nested fields is null.
   */
  def installSpecSha256For(tool: ResolvedTool): Sha256Digest =
    InstallSpecFingerprint.of(Objects.requireNonNull(tool, "tool must not be null"))

  /**
   * Render `.binstaller-checksum` in sha256sum-compatible format with an artifact-digest header
   * and, when given, an install-spec digest header.
   */
  def renderChecksumFile(
      artifactSha256: Sha256Digest,
      fileChecksums: Vector[InstalledFileChecksum],
      installSpecSha256: Option[Sha256Digest] = None
  ): String =
    val validArtifact    = Objects.requireNonNull(artifactSha256, "artifactSha256 must not be null")
    val validInstallSpec = requireValidInstallSpec(installSpecSha256)
    val validChecksums   = requireValidFileChecksums(fileChecksums)
    val writer           = StringWriter()
    writeValidatedChecksumFile(writer, validArtifact, validInstallSpec, validChecksums)
    writer.toString

  /**
   * Parse `.binstaller-checksum`, requiring an `# artifact-sha256:` header and at least one valid,
   * unique, traversal-free file entry.
   *
   * An `# install-spec-sha256:` header is validated but not returned; [[parseMetadataFiles]]
   * returns it.
   */
  def parseChecksumFile(content: String): Option[(Sha256Digest, Vector[InstalledFileChecksum])] =
    parseChecksumContents(content).map(parsed => parsed.artifactSha256 -> parsed.fileChecksums)

  /**
   * Parse a `.binstaller-version` and `.binstaller-checksum` pair: the inverse of
   * [[renderVersionFile]] plus [[renderChecksumFile]].
   *
   * Returns `None` when either input is null or invalid. `installSpecSha256` is `None` for a
   * checksum file written without the install-spec header.
   */
  def parseMetadataFiles(
      versionContent: String,
      checksumContent: String
  ): Option[InstalledMetadata] =
    for
      version <- parseVersionFile(versionContent)
      parsed  <- parseChecksumContents(checksumContent)
    yield InstalledMetadata(
      version,
      parsed.artifactSha256,
      parsed.fileChecksums,
      parsed.installSpecSha256
    )

  /** Stream `.binstaller-checksum` directly into `writer` as the single wire-format encoder. */
  private[core] def writeChecksumFile(
      writer: Writer,
      artifactSha256: Sha256Digest,
      installSpecSha256: Option[Sha256Digest],
      fileChecksums: Vector[InstalledFileChecksum]
  ): Unit =
    val validWriter      = Objects.requireNonNull(writer, "writer must not be null")
    val validArtifact    = Objects.requireNonNull(artifactSha256, "artifactSha256 must not be null")
    val validInstallSpec = requireValidInstallSpec(installSpecSha256)
    val validChecksums   = requireValidFileChecksums(fileChecksums)
    writeValidatedChecksumFile(validWriter, validArtifact, validInstallSpec, validChecksums)

  private def parseChecksumContents(content: String): Option[ChecksumFileContents] =
    if content == null then None
    else Using.resource(BufferedReader(StringReader(content)))(parseChecksumLines)

  private def requireValidInstallSpec(
      installSpecSha256: Option[Sha256Digest]
  ): Option[Sha256Digest] =
    val validOption =
      Objects.requireNonNull(installSpecSha256, "installSpecSha256 must not be null")
    validOption.foreach(Objects.requireNonNull(_, "installSpecSha256 must not be null"))
    validOption

  private def requireValidFileChecksums(
      fileChecksums: Vector[InstalledFileChecksum]
  ): Vector[InstalledFileChecksum] =
    val validChecksums = Objects.requireNonNull(fileChecksums, "fileChecksums must not be null")
    validChecksums.foreach: entry =>
      val validEntry = Objects.requireNonNull(entry, "fileChecksums must not contain null entries")
      val _          = Objects.requireNonNull(
        validEntry.relativePath,
        "fileChecksum.relativePath must not be null"
      )
      val _ = Objects.requireNonNull(validEntry.sha256, "fileChecksum.sha256 must not be null")
    validChecksums

  private def writeValidatedChecksumFile(
      writer: Writer,
      artifactSha256: Sha256Digest,
      installSpecSha256: Option[Sha256Digest],
      fileChecksums: Vector[InstalledFileChecksum]
  ): Unit =
    writer.write(checksumHeaderLine)
    writer.write('\n')
    writer.write(artifactHeaderPrefix)
    writer.write(artifactSha256.value)
    writer.write('\n')
    installSpecSha256.foreach: digest =>
      writer.write(installSpecHeaderPrefix)
      writer.write(digest.value)
      writer.write('\n')
    val ordered =
      if isSortedByRelativePath(fileChecksums) then fileChecksums
      else fileChecksums.sortBy(_.relativePath)
    ordered.foreach: entry =>
      if needsEscaping(entry.relativePath) then
        writer.write('\\')
        writer.write(entry.sha256.value)
        writer.write("  ")
        writer.write(escapePath(entry.relativePath))
      else
        writer.write(entry.sha256.value)
        writer.write("  ")
        writer.write(entry.relativePath)
      writer.write('\n')

  private[core] def parseChecksumLines(reader: BufferedReader): Option[ChecksumFileContents] =
    val accumulator = ChecksumLineAccumulator()
    var valid       = true
    var line        = reader.readLine()
    while line != null && valid do
      valid = accumulator.accept(line)
      if valid then line = reader.readLine()
    if valid then accumulator.result() else None

  private final class ChecksumLineAccumulator:
    private var artifactSha256    = Option.empty[Sha256Digest]
    private var installSpecSha256 = Option.empty[Sha256Digest]
    private val entries           = Vector.newBuilder[InstalledFileChecksum]
    private val seenNormalized    = mutable.HashSet.empty[String]

    def accept(line: String): Boolean =
      if line.isEmpty then true
      else if line.startsWith(artifactHeaderKey) then
        parseDigestHeader(artifactSha256, artifactHeaderPrefix, line).exists: digest =>
          artifactSha256 = Some(digest)
          true
      else if line.startsWith(installSpecHeaderKey) then
        parseDigestHeader(installSpecSha256, installSpecHeaderPrefix, line).exists: digest =>
          installSpecSha256 = Some(digest)
          true
      else if line.startsWith("#") then true
      else
        parseEntryLine(line, seenNormalized).exists: entry =>
          val _ = entries += entry
          true

    def result(): Option[ChecksumFileContents] =
      val collected = entries.result()
      artifactSha256
        .filter(_ => collected.nonEmpty)
        .map(ChecksumFileContents(_, installSpecSha256, collected))

  /** Whether a normalized relative path targets one of binstaller's reserved metadata files. */
  private[core] def isReservedMetadataTarget(normalizedRelative: Path): Boolean =
    normalizedRelative.getNameCount >= 1 &&
      metadataFileNames.contains(normalizedRelative.getName(0).toString)

  /**
   * Whether already-normalized absolute `normalizedResolved` sits strictly inside
   * already-normalized absolute `normalizedRoot` at or beneath a reserved metadata filename.
   */
  private[core] def isReservedMetadataPathNormalized(
      normalizedRoot: Path,
      normalizedResolved: Path
  ): Boolean =
    val rootCount = normalizedRoot.getNameCount
    normalizedResolved.startsWith(normalizedRoot) &&
    normalizedResolved.getNameCount > rootCount &&
    metadataFileNames.contains(normalizedResolved.getName(rootCount).toString)

  /** Normalize a relative path string into `/`-separated form for checksum coverage matching. */
  private[core] def normalizeRelativePathString(rawPath: String): Option[String] =
    RelativeInstallPath.fromString(rawPath, allowCurrentDirectory = false).toOption
      .map(validated => normalizeRelativePath(validated.path))

  private[core] def normalizeRelativePath(path: Path): String =
    val raw = path.toString
    if File.separatorChar == '/' then raw else raw.replace(File.separatorChar, '/')

  // A repeated or malformed digest header rejects the whole file: the reader cannot tell which
  // value the writer meant, and a skip must never rest on a guess.
  private def parseDigestHeader(
      existing: Option[Sha256Digest],
      prefix: String,
      line: String
  ): Option[Sha256Digest] =
    if existing.isDefined || !line.startsWith(prefix) then None
    else Sha256Digest.fromString(line.stripPrefix(prefix)).toOption

  private def parseEntryLine(
      line: String,
      seenNormalizedPaths: mutable.HashSet[String]
  ): Option[InstalledFileChecksum] =
    val escaped = line.startsWith("\\")
    val body    = if escaped then line.substring(1) else line
    if body.length <= checksumPathOffset || !hasValidSeparator(body) then None
    else
      for
        digest     <- Sha256Digest.fromString(body.substring(0, Sha256Digest.hexLength)).toOption
        path       <- decodeEntryPath(body.substring(checksumPathOffset), escaped)
        normalized <- normalizeEntryPath(path)
        if seenNormalizedPaths.add(normalized)
      yield InstalledFileChecksum(path, digest)

  private def hasValidSeparator(body: String): Boolean =
    val firstSep  = body.charAt(Sha256Digest.hexLength)
    val secondSep = body.charAt(Sha256Digest.hexLength + 1)
    firstSep == ' ' && (secondSep == ' ' || secondSep == '*')

  private def decodeEntryPath(rawPath: String, escaped: Boolean): Option[String] =
    if escaped then unescapePath(rawPath) else Some(rawPath)

  private[core] def normalizeEntryPath(path: String): Option[String] =
    PathSyntaxRules.validate(path) match
      case Left(_)   => None
      case Right(()) =>
        if !path.startsWith("/") && PathSyntaxRules.isNormalizedRelativePosix(path) then Some(path)
        else normalizeRelativePathString(path)

  private def needsEscaping(path: String): Boolean =
    path.exists(ch => ch == '\\' || ch == '\n' || ch == '\r')

  private def escapePath(path: String): String =
    val builder = new java.lang.StringBuilder(path.length)
    var index   = 0
    while index < path.length do
      path.charAt(index) match
        case '\\' => val _ = builder.append("\\\\")
        case '\n' => val _ = builder.append("\\n")
        case '\r' => val _ = builder.append("\\r")
        case ch   => val _ = builder.append(ch)
      index += 1
    builder.toString

  private def unescapePath(value: String): Option[String] =
    val builder = new java.lang.StringBuilder(value.length)
    var index   = 0
    var valid   = true
    while index < value.length && valid do
      val ch = value.charAt(index)
      if ch == '\\' then
        if index + 1 >= value.length then valid = false
        else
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
            case _ => valid = false
      else
        val _ = builder.append(ch)
        index += 1
    if valid then Some(builder.toString) else None

  private def trimSpaces(value: String): String =
    var start = 0
    var end   = value.length
    while start < end && value.charAt(start) == ' ' do start += 1
    while end > start && value.charAt(end - 1) == ' ' do end -= 1
    value.substring(start, end)

  private def isSortedByRelativePath(entries: Vector[InstalledFileChecksum]): Boolean =
    var index  = 1
    var sorted = true
    while index < entries.length && sorted do
      if entries(index - 1).relativePath > entries(index).relativePath then sorted = false
      index += 1
    sorted
