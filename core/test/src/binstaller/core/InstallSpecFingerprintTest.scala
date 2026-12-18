package binstaller.core

import binstaller.config.ArchiveExtract
import binstaller.config.ArchiveSpec
import binstaller.config.ArchiveType
import binstaller.config.ChecksumAlgorithm
import binstaller.config.ExecutableMode
import binstaller.config.ExtractMapping
import binstaller.config.SymlinkPrivilege
import utest.*

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import scala.compiletime.constValueTuple
import scala.deriving.Mirror

/** The 'change what a reinstall would put on disk and the tool is reinstalled' guarantee. */
object InstallSpecFingerprintTest extends TestSuite with CoreTestPrimitives:

  private inline def fields[T](typeName: String)(using mirror: Mirror.ProductOf[T]): Set[String] =
    constValueTuple[mirror.MirroredElemLabels].toList.map(label => s"$typeName.$label").toSet

  /** Every field of the resolved types that describe one tool, read from the types themselves. */
  private val resolvedFields: Set[String] = fields[ResolvedTool]("ResolvedTool") ++
    fields[ResolvedDownload]("ResolvedDownload") ++
    fields[ResolvedArchive]("ResolvedArchive") ++
    fields[ArchiveSpec]("ArchiveSpec") ++
    fields[ResolvedExtractMapping]("ResolvedExtractMapping") ++
    fields[ResolvedExecutable]("ResolvedExecutable") ++
    fields[ResolvedSymlink]("ResolvedSymlink")

  private def mode(value: String): ExecutableMode = ExecutableMode.fromString(value) match
    case Right(valid) => valid
    case Left(error)  => abort(s"invalid test mode: $error")

  private val userLink = ResolvedSymlink("bin/link", "bin/alpha", SymlinkPrivilege.User)
  private val sudoLink = ResolvedSymlink("/usr/local/bin/alpha", "bin/alpha", SymlinkPrivilege.Sudo)

  private val baseArchive = ResolvedArchive(
    ArchiveSpec(
      ArchiveType.TarGz,
      ArchiveExtract(
        Vector(ExtractMapping("pkg/alpha", "bin/alpha")),
        Vector(ExtractMapping("pkg/share", "share/alpha"))
      )
    ),
    Vector(ResolvedExtractMapping("pkg/alpha", "bin/alpha")),
    Vector(ResolvedExtractMapping("pkg/share", "share/alpha"))
  )

  /** One tool that sets every resolved field, so each edit below changes a value that exists. */
  private val baseTool = ResolvedTool(
    name = toolName("alpha"),
    description = Some("first tool"),
    version = ResolvedVersion.Concrete("1.0.0"),
    installDir = "/opt/apps/alpha",
    createDirectories = Vector("share"),
    download = ResolvedDownload(
      url = "https://example.invalid/alpha-1.0.0.tar.gz",
      filename = "alpha-1.0.0.tar.gz",
      checksum = Some(ResolvedChecksum(
        ChecksumAlgorithm.Sha256,
        digest("a" * 64),
        ResolvedChecksumSource.Configured
      )),
      archive = Some(baseArchive)
    ),
    executables = Vector(ResolvedExecutable("bin/alpha", Some(mode("0755")))),
    symlinks = Vector(userLink, sudoLink)
  )

  /** One edit to `baseTool`, named after the resolved field it changes. */
  private final case class ToolEdit(field: String, edit: ResolvedTool => ResolvedTool)

  private def editArchive(edit: ResolvedArchive => ResolvedArchive): ResolvedTool => ResolvedTool =
    tool => tool.copy(download = tool.download.copy(archive = tool.download.archive.map(edit)))

  private def editExecutable(edit: ResolvedExecutable => ResolvedExecutable)
      : ResolvedTool => ResolvedTool = tool => tool.copy(executables = tool.executables.map(edit))

  private def editUserLink(edit: ResolvedSymlink => ResolvedSymlink): ResolvedTool => ResolvedTool =
    tool =>
      tool.copy(symlinks = tool.symlinks.map(link => if link == userLink then edit(link) else link))

  private def editSudoLinks(edit: Vector[ResolvedSymlink] => Vector[ResolvedSymlink])
      : ResolvedTool => ResolvedTool =
    tool => tool.copy(symlinks = tool.symlinks.filter(_ != sudoLink) ++ edit(Vector(sudoLink)))

  /** Fields that decide what a reinstall puts into `installDir`: each edit must move the digest. */
  private val includedEdits: Vector[ToolEdit] = Vector(
    ToolEdit(
      "ResolvedTool.createDirectories",
      tool => tool.copy(createDirectories = tool.createDirectories :+ "doc")
    ),
    ToolEdit(
      "ResolvedTool.executables",
      tool => tool.copy(executables = tool.executables :+ ResolvedExecutable("bin/extra", None))
    ),
    ToolEdit(
      "ResolvedTool.symlinks",
      tool => tool.copy(symlinks = tool.symlinks.filter(_ != userLink))
    ),
    ToolEdit(
      "ResolvedDownload.url",
      tool => tool.copy(download = tool.download.copy(url = "https://example.invalid/alpha-arm64"))
    ),
    ToolEdit(
      "ResolvedDownload.archive",
      tool => tool.copy(download = tool.download.copy(archive = None))
    ),
    ToolEdit("ResolvedArchive.files", editArchive(_.copy(files = Vector.empty))),
    ToolEdit("ResolvedArchive.directories", editArchive(_.copy(directories = Vector.empty))),
    ToolEdit(
      "ArchiveSpec.archiveType",
      editArchive(archive =>
        archive.copy(original = archive.original.copy(archiveType = ArchiveType.TarXz))
      )
    ),
    ToolEdit(
      "ResolvedExtractMapping.from",
      editArchive(archive =>
        archive.copy(files = archive.files.map(_.copy(from = "pkg/arm/alpha")))
      )
    ),
    ToolEdit(
      "ResolvedExtractMapping.from",
      editArchive(archive =>
        archive.copy(directories = archive.directories.map(_.copy(from = "pkg/arm/share")))
      )
    ),
    ToolEdit(
      "ResolvedExtractMapping.to",
      editArchive(archive => archive.copy(files = archive.files.map(_.copy(to = "bin/alpha-next"))))
    ),
    ToolEdit(
      "ResolvedExtractMapping.to",
      editArchive(archive =>
        archive.copy(directories = archive.directories.map(_.copy(to = "share/alpha-next")))
      )
    ),
    ToolEdit("ResolvedExecutable.path", editExecutable(_.copy(path = "bin/alpha-renamed"))),
    ToolEdit("ResolvedExecutable.mode", editExecutable(_.copy(mode = Some(mode("0700"))))),
    ToolEdit("ResolvedSymlink.path", editUserLink(_.copy(path = "bin/link-renamed"))),
    ToolEdit("ResolvedSymlink.target", editUserLink(_.copy(target = "bin/alpha-next"))),
    ToolEdit("ResolvedSymlink.privilege", editUserLink(_.copy(privilege = SymlinkPrivilege.Sudo)))
  )

  /** Fields compared elsewhere or that never reach `installDir`: each edit must keep the digest. */
  private val excludedEdits: Vector[ToolEdit] = Vector(
    ToolEdit("ResolvedTool.name", _.copy(name = toolName("omega"))),
    ToolEdit("ResolvedTool.description", _.copy(description = None)),
    ToolEdit("ResolvedTool.version", _.copy(version = ResolvedVersion.Concrete("2.0.0"))),
    ToolEdit("ResolvedTool.version", _.copy(version = ResolvedVersion.DynamicLatestUrl(None))),
    ToolEdit("ResolvedTool.installDir", _.copy(installDir = "/opt/tools/alpha")),
    ToolEdit(
      "ResolvedDownload.filename",
      tool => tool.copy(download = tool.download.copy(filename = "alpha-next.tar.gz"))
    ),
    ToolEdit(
      "ResolvedDownload.checksum",
      tool => tool.copy(download = tool.download.copy(checksum = None))
    ),
    ToolEdit(
      "ResolvedDownload.checksum",
      tool =>
        tool.copy(download =
          tool.download.copy(checksum =
            tool.download.checksum.map(
              _.copy(source = ResolvedChecksumSource.Locked(Path.of("/tmp/binstaller.lock.json")))
            )
          )
        )
    ),
    ToolEdit(
      "ArchiveSpec.extract",
      editArchive(archive =>
        archive.copy(original =
          archive.original.copy(extract = ArchiveExtract(Vector.empty, Vector.empty))
        )
      )
    )
  )

  /** Fields that only wrap another accounted type, whose own fields carry the edits. */
  private val nestedOnlyFields: Set[String] =
    Set("ResolvedTool.download", "ResolvedArchive.original")

  /** Sudo links live outside `installDir`, where a reinstall cannot change them. */
  private val sudoLinkEdits: Vector[ToolEdit] = Vector(
    ToolEdit("add a sudo link", editSudoLinks(_ :+ sudoLink.copy(path = "/usr/local/bin/alpha2"))),
    ToolEdit("remove the sudo link", editSudoLinks(_ => Vector.empty)),
    ToolEdit("retarget the sudo link", editSudoLinks(_.map(_.copy(target = "bin/alpha-next"))))
  )

  private val baseDigest = InstallSpecFingerprint.of(baseTool)

  private def movesDigest(edit: ToolEdit): Boolean =
    InstallSpecFingerprint.of(edit.edit(baseTool)) != baseDigest

  val tests: Tests = Tests:
    test("the install-spec digest of a known tool never changes"):
      // Every install records this value. A different digest for the same tool would reinstall
      // every tool once. The canonical text of `baseTool` is written out by hand, one
      // length-prefixed key and value per line, so an intended encoding change has to edit it and
      // shows up as a readable diff rather than only a new hex constant.
      val canonical = """12:download.url=42:https://example.invalid/alpha-1.0.0.tar.gz
                        |21:download.archive.type=6:tar.gz
                        |30:download.archive.files[0].from=9:pkg/alpha
                        |28:download.archive.files[0].to=9:bin/alpha
                        |36:download.archive.directories[0].from=9:pkg/share
                        |34:download.archive.directories[0].to=11:share/alpha
                        |20:createDirectories[0]=5:share
                        |19:executables[0].path=9:bin/alpha
                        |19:executables[0].mode=4:0755
                        |16:symlinks[0].path=8:bin/link
                        |18:symlinks[0].target=9:bin/alpha
                        |""".stripMargin
      val pinned = "f6b1121a9725a9944d8de00d249a662d9d678f18127c83ab9d19458f26ec0eaa"

      assert(Sha256.digest(canonical.getBytes(StandardCharsets.UTF_8)) == pinned)
      assert(baseDigest.value == pinned)

    test("every resolved field is hashed, excluded, or only holds other accounted fields"):
      val included = includedEdits.map(_.field).toSet
      val excluded = excludedEdits.map(_.field).toSet

      assert(resolvedFields == included ++ excluded ++ nestedOnlyFields)
      assert(included.intersect(excluded).isEmpty)

    test("editing any hashed field changes the digest"):
      assert(includedEdits.filterNot(movesDigest).map(_.field) == Vector.empty)

    test("editing an excluded field or a sudo link keeps the digest"):
      assert(excludedEdits.filter(movesDigest).map(_.field) == Vector.empty)
      assert(sudoLinkEdits.filter(movesDigest).map(_.field) == Vector.empty)

    test("an omitted executable mode hashes as the 0755 default"):
      val omitted = baseTool.copy(executables = Vector(ResolvedExecutable("bin/alpha", None)))

      assert(InstallSpecFingerprint.of(omitted) == baseDigest)

    test("a direct binary and an archive with no mappings have different digests"):
      val direct      = baseTool.copy(download = baseTool.download.copy(archive = None))
      val emptyMapped = baseTool.copy(download =
        baseTool.download.copy(archive =
          Some(baseArchive.copy(files = Vector.empty, directories = Vector.empty))
        )
      )

      assert(InstallSpecFingerprint.of(direct) != InstallSpecFingerprint.of(emptyMapped))
