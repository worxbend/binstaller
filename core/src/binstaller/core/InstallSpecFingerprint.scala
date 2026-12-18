package binstaller.core

import binstaller.config.Sha256Digest
import binstaller.config.SymlinkPrivilege

import java.nio.charset.StandardCharsets

/**
 * SHA-256 of the resolved install spec that produced an install directory.
 *
 * Apply records it in `.binstaller-checksum`, and every metadata-based skip requires the recorded
 * digest to equal the digest of the tool being applied. A changed download URL or install layout
 * therefore reinstalls the tool even when its version string and artifact bytes are unchanged.
 *
 * Rule: hash every resolved field that decides what a reinstall puts into `installDir`, except the
 * fields that are compared separately. Excluded, with the reason:
 *   - `version`: compared against `.binstaller-version`.
 *   - `download.checksum`: compared against the recorded artifact digest.
 *   - `name` and `description`: identity and display only.
 *   - `installDir`: the metadata lives inside it.
 *   - `download.filename`: only used to discover checksums; it never reaches staging.
 *   - `download.archive.original.extract`: unresolved templates; the resolved mappings are hashed.
 *   - Sudo symlinks: they live outside `installDir`, so a reinstall cannot change them, and
 *     `InstalledToolProbe.symlinksMatch` verifies them live on every probe.
 *
 * `InstallSpecFingerprintTest` pins the encoding and accounts for every resolved field. Changing
 * the encoding changes the digest of every tool, so every tool is reinstalled once.
 */
private[core] object InstallSpecFingerprint:

  def of(tool: ResolvedTool): Sha256Digest =
    Sha256Digest.trusted(Sha256.digest(canonical(tool).getBytes(StandardCharsets.UTF_8)))

  private def canonical(tool: ResolvedTool): String =
    val builder = StringBuilder()
    append(builder, "download.url", tool.download.url)
    tool.download.archive.foreach(appendArchive(builder, _))
    tool.createDirectories.zipWithIndex.foreach: (directory, index) =>
      append(builder, s"createDirectories[$index]", directory)
    tool.executables.zipWithIndex.foreach: (executable, index) =>
      append(builder, s"executables[$index].path", executable.path)
      append(
        builder,
        s"executables[$index].mode",
        ExecutableInstallMode.fromConfig(executable.mode).octal
      )
    tool.symlinks.filter(isLocal).zipWithIndex.foreach: (symlink, index) =>
      append(builder, s"symlinks[$index].path", symlink.path)
      append(builder, s"symlinks[$index].target", symlink.target)
    builder.result()

  private def appendArchive(builder: StringBuilder, archive: ResolvedArchive): Unit =
    append(builder, "download.archive.type", archive.original.archiveType.value)
    appendMappings(builder, "download.archive.files", archive.files)
    appendMappings(builder, "download.archive.directories", archive.directories)

  private def appendMappings(
      builder: StringBuilder,
      base: String,
      mappings: Vector[ResolvedExtractMapping]
  ): Unit = mappings.zipWithIndex.foreach: (mapping, index) =>
    append(builder, s"$base[$index].from", mapping.from)
    append(builder, s"$base[$index].to", mapping.to)

  // Exhaustive on purpose: a new privilege must decide whether a reinstall can change its link.
  private def isLocal(symlink: ResolvedSymlink): Boolean = symlink.privilege match
    case SymlinkPrivilege.User => true
    case SymlinkPrivilege.Sudo => false

  // Kept apart from ManifestFingerprint's identical helper so the two pinned encodings never change
  // together by accident.
  private def append(builder: StringBuilder, key: String, value: String): Unit =
    val _ = builder.append(key.length).append(':').append(key).append('=')
    val _ = builder.append(value.length).append(':').append(value).append('\n')
