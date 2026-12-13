package binstaller.core

import binstaller.config.SymlinkPrivilege
import utest.*

import java.nio.file.Files
import java.nio.file.Path

/** The shared symlink rule: where a link is created, what it points at, and how plan prints it. */
object SymlinkPathsTest extends TestSuite with CoreTestSupport:

  private val installDir = Path.of("/apps/alpha")

  val tests: Tests = Tests:
    test("a user link path resolves inside installDir"):
      assert(SymlinkPaths.linkPath(installDir, "bin/a", SymlinkPrivilege.User) ==
        Right(Path.of("/apps/alpha/bin/a")))
      assert(SymlinkPaths.linkPath(installDir, "/usr/local/bin/a", SymlinkPrivilege.User) ==
        Left("must be relative"))
      assert(SymlinkPaths.linkPath(installDir, "bin/alias/", SymlinkPrivilege.User) ==
        Left("must not end with '/'"))

    test("a sudo link path must be absolute and is used as written"):
      assert(SymlinkPaths.linkPath(installDir, "/usr/local/bin/a", SymlinkPrivilege.Sudo) ==
        Right(Path.of("/usr/local/bin/a")))
      assert(SymlinkPaths.linkPath(installDir, "bin/a", SymlinkPrivilege.Sudo) ==
        Left("must be absolute"))

    test("a target is taken from installDir unless absolute, and must stay inside it"):
      assert(SymlinkPaths.target(installDir, "bin/alpha") ==
        Right(Path.of("/apps/alpha/bin/alpha")))
      assert(SymlinkPaths.target(installDir, "/apps/alpha/bin/alpha") ==
        Right(Path.of("/apps/alpha/bin/alpha")))
      assert(SymlinkPaths.target(installDir, "/apps/beta/bin/beta") ==
        Left("must resolve inside installDir"))
      assert(SymlinkPaths.target(installDir, "../beta/bin/beta") ==
        Left("must resolve inside installDir"))

    test("a link must not be its own target"):
      val target = Path.of("/apps/alpha/bin/alpha")

      assert(SymlinkPaths.distinctEnds(Path.of("/apps/alpha/bin/alpha"), target) ==
        Left("must not equal its target"))
      assert(SymlinkPaths.distinctEnds(Path.of("/apps/alpha/bin/../bin/alpha"), target) ==
        Left("must not equal its target"))
      assert(SymlinkPaths.distinctEnds(Path.of("/apps/alpha/bin/a"), target) == Right(()))

    test("plan text names the same paths that apply resolves"):
      val ends = Vector(
        "bin/a"            -> SymlinkPaths.linkPath(installDir, "bin/a", SymlinkPrivilege.User),
        "/usr/local/bin/a" ->
          SymlinkPaths.linkPath(installDir, "/usr/local/bin/a", SymlinkPrivilege.Sudo),
        "bin/alpha"             -> SymlinkPaths.target(installDir, "bin/alpha"),
        "/apps/alpha/bin/alpha" -> SymlinkPaths.target(installDir, "/apps/alpha/bin/alpha")
      )

      ends.foreach: (written, resolved) =>
        assert(resolved.map(_.toString) == Right(SymlinkPaths.planText("/apps/alpha", written)))

    test("plan text keeps a relative installDir as the manifest wrote it"):
      assert(SymlinkPaths.planText("apps/alpha", "bin/a") == "apps/alpha/bin/a")
      assert(SymlinkPaths.planText("apps/alpha/", "bin/a") == "apps/alpha/bin/a")

    test("sudo link path rejects filesystem root, trailing slash, and unsafe syntax"):
      assert(SymlinkPaths.linkPath(installDir, "/", SymlinkPrivilege.Sudo).isLeft)
      assert(SymlinkPaths.linkPath(installDir, "/usr/local/bin/", SymlinkPrivilege.Sudo).isLeft)
      assert(
        SymlinkPaths.linkPath(installDir, "/usr/local/../bin/a", SymlinkPrivilege.Sudo).isLeft
      )
      assert(
        SymlinkPaths.linkPath(installDir, "/usr/local/bin/a\u001b", SymlinkPrivilege.Sudo).isLeft
      )

    test("symlink target enforces path syntax and handles invalid characters without throwing"):
      assert(SymlinkPaths.target(installDir, "").isLeft)
      assert(SymlinkPaths.target(installDir, "   ").isLeft)
      assert(SymlinkPaths.target(installDir, "bin/a\u0000b").isLeft)
      assert(SymlinkPaths.target(installDir, "bin/a\u001b").isLeft)
      assert(SymlinkPaths.target(installDir, "bin\\alpha").isLeft)
      assert(SymlinkPaths.target(installDir, "a/../bin/alpha") ==
        Left("must not contain traversal segments"))
      assert(SymlinkPaths.target(installDir, ".") == Right(installDir))
      assert(SymlinkPaths.planText("/apps/alpha", "bin/a\u0000b") == "/apps/alpha/bin/a\u0000b")
      assert(SymlinkPaths.planText("/apps/alpha", "/abs\u0000/b") == "/abs\u0000/b")

    test(
      "plan and apply reject symlinks colliding with installDir, archive files, directories, ancestors, or duplicate link paths"
    ):
      val tempRoot   = tempDirectory("symlink-collisions")
      val appsDir    = tempRoot.resolve("apps")
      val installDir = appsDir.resolve("alpha")

      def resolveErrors(
          symlinksBlock: String,
          extraArchive: String = "",
          extraDirs: String =
            "        createDirectories:\n          - bin\n          - share/data\n"
      ): Vector[binstaller.config.ValidationError] =
        val yaml = s"""apiVersion: binstaller.io/v1alpha1
                      |kind: BinaryDistributionProfile
                      |metadata:
                      |  name: symlink-collisions
                      |spec:
                      |  policy:
                      |    appsDir: "$appsDir"
                      |    allowSudoSymlinks: true
                      |    allowMissingChecksums: true
                      |  vars: {}
                      |  versions:
                      |    alpha: "1.0.0"
                      |  plan:
                      |    - name: alpha
                      |      kind: binary-tool
                      |      spec:
                      |        versionRef: alpha
                      |        installDir: "$installDir"
                      |$extraDirs        download:
                      |          url: https://example.invalid/alpha
                      |          filename: alpha
                      |$extraArchive        executables:
                      |          - path: bin/alpha
                      |        symlinks:
                      |$symlinksBlock
                      |""".stripMargin
        val profile = binstaller.config.ConfigModule.loadString(yaml) match
          case Right(value) => value
          case Left(error)  => abort(s"unexpected config error: $error")
        PlanResolver.resolve(
          profile,
          ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
          FakeHttpTextClient("")
        ) match
          case Left(ResolvePlanError.ValidationFailed(errors)) => errors
          case other => abort(s"expected validation errors, got $other")

      // 1) Sudo symlink equal to installDir itself.
      val eqInstall = resolveErrors(
        s"""          - path: "$installDir"
           |            target: bin/alpha
           |            sudo: true""".stripMargin
      )
      assert(eqInstall.exists(_.message.contains("must not equal installDir")))

      // 2) Symlink overwriting a declared non-executable archive.extract.files[].to target.
      val archiveBlock = """          archive:
                           |            type: zip
                           |            extract:
                           |              files:
                           |                - from: pkg/alpha
                           |                  to: bin/alpha
                           |                - from: pkg/config.toml
                           |                  to: etc/config.toml
                           |""".stripMargin
      val archiveFileCollision = resolveErrors(
        """          - path: etc/config.toml
          |            target: bin/alpha""".stripMargin,
        extraArchive = archiveBlock
      )
      assert(
        archiveFileCollision.exists(_.message.contains("declared archive file 'etc/config.toml'"))
      )

      // 3) Symlink targeting a declared createDirectories entry or ancestor of executable.
      val dirCollision = resolveErrors(
        """          - path: share/data
          |            target: bin/alpha""".stripMargin
      )
      assert(dirCollision.exists(_.message.contains("declared directory 'share/data'")))

      val ancestorCollision = resolveErrors(
        """          - path: bin
          |            target: bin/alpha""".stripMargin
      )
      assert(
        ancestorCollision.exists(_.message.contains("ancestor of declared executable 'bin/alpha'"))
      )

      // 4) Duplicate resolved symlink paths within a single tool.
      val dupCollision = resolveErrors(
        """          - path: aliases/a
          |            target: bin/alpha
          |          - path: ./aliases/a
          |            target: bin/alpha""".stripMargin
      )
      assert(dupCollision.exists(_.message.contains("duplicate symlink path")))

      // 5) Runtime defense-in-depth in SymlinkInstaller for programmatically constructed tools.
      val policy = ResolvedPolicy.restricted(appsDir.toString).copy(
        allowSudoSymlinks = binstaller.config.PolicyOverride.Enabled
      )
      val sudoAtRoot = directTool(
        installDir,
        symlinks = Vector(ResolvedSymlink(installDir.toString, "bin/alpha", SymlinkPrivilege.Sudo))
      )
      assert(
        SymlinkInstaller
          .create(
            policy,
            sudoAtRoot,
            RecordingCommandExecutor(),
            RecordingSudoCredentialProvider(Left(SudoCredentialError.Canceled))
          )
          .left.exists(_.toString.contains("must not equal installDir"))
      )

      val dupRuntime = directTool(
        installDir,
        symlinks = Vector(
          ResolvedSymlink("aliases/a", "bin/alpha", SymlinkPrivilege.User),
          ResolvedSymlink("./aliases/a", "bin/alpha", SymlinkPrivilege.User)
        )
      )
      Files.createDirectories(installDir.resolve("bin"))
      Files.writeString(installDir.resolve("bin/alpha"), "bin")
      assert(
        SymlinkInstaller
          .create(
            policy,
            dupRuntime,
            RecordingCommandExecutor(),
            SudoCredentialProvider.unavailable
          )
          .left.exists(_.toString.contains("duplicate symlink path"))
      )

    test(
      "SymlinkPaths.CollisionIndex preserves declaration-order diagnostics across nested and ancestor paths"
    ):
      val root =
        tempDirectory("symlink-collision-index").resolve("apps/tool").toAbsolutePath.normalize()
      val index = SymlinkPaths.collisionIndex(
        normalizedRoot = root,
        targets = InstallTargetPaths(
          executablePaths = Vector("bin/sub/alpha", "bin"),
          archiveFilePaths = Vector("etc/config.toml"),
          createDirectories = Vector("share/data"),
          archiveDirectoryPaths = Vector(".", "lib/plugins")
        )
      )

      // Ancestor of first declared executable wins over second exact entry at `bin`.
      assert(
        index.installCollision(root.resolve("bin"))
          .exists(_.contains("ancestor of declared executable 'bin/sub/alpha'"))
      )
      // Nested under declared executable file is rejected.
      assert(
        index.installCollision(root.resolve("bin/sub/alpha/nested"))
          .exists(_.contains("nested under declared executable 'bin/sub/alpha'"))
      )
      // Symlink nested inside a declared directory (not overwriting it) is allowed.
      assert(index.installCollision(root.resolve("share/data/link")).isEmpty)
      // Symlink at an unrelated absolute sudo path is allowed.
      assert(index.installCollision(Path.of("/usr/local/bin/tool-alias")).isEmpty)
      // Symlink targeting strict ancestor of installRoot collides with first executable.
      assert(
        index.installCollision(root.getParent)
          .exists(_.contains("ancestor of declared executable 'bin/sub/alpha'"))
      )

    test(
      "root-mapped archive tool with empty executables rejects sudo symlinks targeting appsDir or ancestors of installDir"
    ):
      val tempRoot   = tempDirectory("symlink-root-mapped-archive")
      val appsDir    = tempRoot.resolve("apps")
      val installDir = appsDir.resolve("bundle")

      // 1) Direct CollisionIndex check when only root-mapped (`.`) archive directory is declared.
      val rootMappedIndex = SymlinkPaths.collisionIndex(
        normalizedRoot = installDir.toAbsolutePath.normalize(),
        targets = InstallTargetPaths(archiveDirectoryPaths = Vector("."))
      )
      assert(
        rootMappedIndex.installCollision(appsDir.toAbsolutePath.normalize()) ==
          Some("symlink path must not collide with ancestor of installDir")
      )
      assert(
        rootMappedIndex.installCollision(tempRoot.toAbsolutePath.normalize()) ==
          Some("symlink path must not collide with ancestor of installDir")
      )
      assert(rootMappedIndex.installCollision(Path.of("/usr/local/bin/bundle")).isEmpty)

      // 2) Plan-time validation rejects a strict-mode archive tool declaring a sudo symlink at
      // appsDir (or higher ancestor of installDir).
      def resolveAncestorSymlink(linkPath: Path): Vector[binstaller.config.ValidationError] =
        val yaml = s"""apiVersion: binstaller.io/v1alpha1
                      |kind: BinaryDistributionProfile
                      |metadata:
                      |  name: root-mapped-archive
                      |spec:
                      |  policy:
                      |    mode: strict
                      |    appsDir: "$appsDir"
                      |    allowSudoSymlinks: true
                      |    allowMissingChecksums: true
                      |  vars: {}
                      |  versions:
                      |    bundle: "1.0.0"
                      |  plan:
                      |    - name: bundle
                      |      kind: binary-tool
                      |      spec:
                      |        versionRef: bundle
                      |        installDir: "$installDir"
                      |        download:
                      |          url: https://example.invalid/bundle.tar.gz
                      |          filename: bundle.tar.gz
                      |          archive:
                      |            type: tar.gz
                      |            extract:
                      |              directories:
                      |                - from: "."
                      |                  to: "."
                      |        executables: []
                      |        symlinks:
                      |          - path: "$linkPath"
                      |            target: "."
                      |            sudo: true
                      |""".stripMargin
        val profile = binstaller.config.ConfigModule.loadString(yaml) match
          case Right(value) => value
          case Left(error)  => abort(s"unexpected config error: $error")
        PlanResolver.resolve(
          profile,
          ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")),
          FakeHttpTextClient("")
        ) match
          case Left(ResolvePlanError.ValidationFailed(errors)) => errors
          case other => abort(s"expected validation errors, got $other")

      val appsDirErrors = resolveAncestorSymlink(appsDir)
      assert(appsDirErrors.exists(err =>
        err.path == "spec.plan[0].spec.symlinks[0].path" &&
          err.message == "symlink path must not collide with ancestor of installDir"
      ))
      val parentDirErrors = resolveAncestorSymlink(tempRoot)
      assert(parentDirErrors.exists(err =>
        err.path == "spec.plan[0].spec.symlinks[0].path" &&
          err.message == "symlink path must not collide with ancestor of installDir"
      ))

      // 3) Apply-time SymlinkInstaller rejects the same ancestor symlink even before appsDir
      // exists on disk, without invoking sudo or prompting for credentials.
      val policy = ResolvedPolicy.restricted(appsDir.toString).copy(
        allowSudoSymlinks = binstaller.config.PolicyOverride.Enabled
      )
      val archive = ResolvedArchive(
        original = binstaller.config.ArchiveSpec(
          binstaller.config.ArchiveType.TarGz,
          binstaller.config.ArchiveExtract(
            Vector.empty,
            Vector(binstaller.config.ExtractMapping(".", "."))
          )
        ),
        files = Vector.empty,
        directories = Vector(ResolvedExtractMapping(".", "."))
      )
      val rootMappedTool = ResolvedTool(
        name = toolName("bundle"),
        description = None,
        version = ResolvedVersion.Concrete("1.0.0"),
        installDir = installDir.toString,
        createDirectories = Vector.empty,
        download = ResolvedDownload(
          url = "https://example.invalid/bundle.tar.gz",
          filename = "bundle.tar.gz",
          checksum = None,
          archive = Some(archive)
        ),
        executables = Vector.empty,
        symlinks = Vector(ResolvedSymlink(appsDir.toString, ".", SymlinkPrivilege.Sudo))
      )
      val commands = RecordingCommandExecutor()
      val creds    = RecordingSudoCredentialProvider(Left(SudoCredentialError.Canceled))
      val applyRes = SymlinkInstaller.create(policy, rootMappedTool, commands, creds)
      assert(
        applyRes.left.exists(_.toString.contains("must not collide with ancestor of installDir"))
      )
      assert(commands.commands.isEmpty)
      assert(creds.requests.isEmpty)

    test(
      "DisjointPathTracker handles exact, enclosing, strict-descendant, and multi-owner predicate lookups"
    ):
      val tracker = DisjointPathTracker[String]()
      assert(tracker.exactOwner(Path.of("/apps/shared")).isEmpty)
      assert(tracker.enclosingOwner(Path.of("/apps/shared")).isEmpty)
      assert(tracker.nestedConflictOwner(Path.of("/apps/shared")).isEmpty)
      assert(tracker.conflictOwnerWhere(Path.of("/apps/shared"))(_ => true).isEmpty)

      // Record two distinct sibling owners under `/apps/shared`, with duplicate owner entries for
      // `alpha` to verify deduplication and preserved first-recorded order.
      tracker.record(Path.of("/apps/shared/a"), "alpha")
      tracker.record(Path.of("/apps/shared/a2"), "alpha")
      tracker.record(Path.of("/apps/shared/b"), "beta")
      tracker.record(Path.of("/apps/shared/c"), "gamma")

      // Exact lookups
      assert(tracker.exactOwner(Path.of("/apps/shared/a")) == Some("alpha"))
      assert(tracker.exactOwner(Path.of("/apps/shared")) == None)
      assert(tracker.exactOwnerWhere(Path.of("/apps/shared/a"))(_ != "alpha") == None)
      assert(tracker.exactOwnerWhere(Path.of("/apps/shared/a"))(_ != "beta") == Some("alpha"))

      // Enclosing lookups (strict ancestors only)
      assert(tracker.enclosingOwner(Path.of("/apps/shared/a/deep/leaf")) == Some("alpha"))
      assert(tracker.enclosingOwner(Path.of("/apps/shared/a")) == None)
      assert(tracker.enclosingOwner(Path.of("/apps/shared")) == None)

      // Unfiltered strict-descendant & nested lookups preserve first-recorded owner order.
      assert(tracker.nestedConflictOwner(Path.of("/apps/shared")) == Some("alpha"))
      assert(tracker.nestedConflictOwner(Path.of("/apps")) == Some("alpha"))
      assert(tracker.nestedConflictOwner(Path.of("/apps/shared/a/leaf")) == Some("alpha"))
      assert(tracker.nestedConflictOwner(Path.of("/apps/other")) == None)

      // Predicate-filtered lookup finds a matching sibling even when a non-matching sibling was
      // recorded first under the same ancestor, and preserves order among matching owners.
      assert(tracker.nestedConflictOwnerWhere(Path.of("/apps/shared"))(_ != "alpha") ==
        Some("beta"))
      assert(tracker.conflictOwnerWhere(Path.of("/apps/shared"))(_ != "alpha") == Some("beta"))
      assert(tracker.nestedConflictOwnerWhere(Path.of("/apps"))(_ != "alpha") == Some("beta"))
      assert(tracker.conflictOwnerWhere(Path.of("/apps"))(_ != "alpha") == Some("beta"))
      assert(
        tracker.nestedConflictOwnerWhere(Path.of("/apps/shared"))(_ == "gamma") == Some("gamma")
      )
      assert(tracker.nestedConflictOwnerWhere(Path.of("/apps/shared"))(_ == "delta") == None)
      assert(tracker.conflictOwnerWhere(Path.of("/apps/shared"))(_ == "delta") == None)

      // Enclosing owner fallback when exact or closer enclosing owner does not satisfy predicate.
      tracker.record(Path.of("/nested"), "outer")
      tracker.record(Path.of("/nested/sub"), "inner")
      assert(tracker.conflictOwnerWhere(Path.of("/nested/sub"))(_ == "inner") == Some("inner"))
      assert(tracker.conflictOwnerWhere(Path.of("/nested/sub"))(_ == "outer") == Some("outer"))
      assert(
        tracker.nestedConflictOwnerWhere(Path.of("/nested/sub/leaf"))(_ == "outer") == Some("outer")
      )

    test("PathOwnerIndex preserves deterministic ordering and supports covariance"):
      val empty: PathOwnerIndex[String] = PathOwnerIndex.fromOrdered(Vector.empty)
      assert(empty.isEmpty)
      assert(empty.ownersAtOrAbove(Path.of("/apps/alpha")).isEmpty)
      assert(empty.ownersStrictlyBelow(Path.of("/apps")).isEmpty)

      val index: PathOwnerIndex[String] = PathOwnerIndex.build(Vector(
        (Path.of("/apps/suite/alpha"), "alpha", 10),
        (Path.of("/apps/suite"), "suite", 2),
        (Path.of("/apps/suite/beta"), "beta", 5)
      ))
      assert(!index.isEmpty)
      assert(
        index.ownersAtOrAbove(Path.of("/apps/suite/alpha/bin")).toVector == Vector(
          OrderedPathOwner("alpha", 10),
          OrderedPathOwner("suite", 2)
        )
      )
      assert(
        index.ownersStrictlyBelow(Path.of("/apps/suite")).toVector == Vector(
          OrderedPathOwner("alpha", 10),
          OrderedPathOwner("beta", 5)
        )
      )

      val ordered: PathOwnerIndex[String] = PathOwnerIndex.fromOrdered(Vector(
        Path.of("/apps/a") -> "first",
        Path.of("/apps/b") -> "second"
      ))
      val widened: PathOwnerIndex[CharSequence] = ordered
      assert(
        widened.ownersAtOrAbove(Path.of("/apps/a/bin")).toVector ==
          Vector(OrderedPathOwner[CharSequence]("first", 0))
      )
      assert(
        widened.ownersStrictlyBelow(Path.of("/apps")).toVector == Vector(
          OrderedPathOwner[CharSequence]("first", 0),
          OrderedPathOwner[CharSequence]("second", 1)
        )
      )

    test("DisjointPathTracker preserves first-recorded order across interleaved re-recordings"):
      val tracker = DisjointPathTracker[String]()
      tracker.record(Path.of("/apps/shared/a1"), "alpha")
      tracker.record(Path.of("/apps/shared/b1"), "beta")
      tracker.record(Path.of("/apps/shared/a2"), "alpha")
      tracker.record(Path.of("/apps/shared/c1"), "gamma")
      tracker.record(Path.of("/apps/shared/b2"), "beta")

      assert(tracker.nestedConflictOwner(Path.of("/apps/shared")) == Some("alpha"))
      assert(tracker.nestedConflictOwnerWhere(Path.of("/apps/shared"))(_ != "alpha") ==
        Some("beta"))
      assert(
        tracker.nestedConflictOwnerWhere(Path.of("/apps/shared"))(owner =>
          owner != "alpha" && owner != "beta"
        ) == Some("gamma")
      )

    test("PathOwnerIndex orderedOwnersAtOrAbove and orderedOverlaps sort deterministically"):
      val empty: PathOwnerIndex[String] = PathOwnerIndex.fromOrdered(Vector.empty)
      assert(empty.orderedOwnersAtOrAbove(Path.of("/apps/suite")).isEmpty)
      assert(empty.orderedOverlaps(Path.of("/apps/suite")).isEmpty)

      val index: PathOwnerIndex[String] = PathOwnerIndex.build(Vector(
        (Path.of("/apps/suite/alpha"), "alpha", 10),
        (Path.of("/apps/suite"), "suite", 2),
        (Path.of("/apps/suite/beta"), "beta", 5),
        (Path.of("/apps"), "root", 8)
      ))

      assert(index.orderedOwnersAtOrAbove(Path.of("/apps/suite")) == Vector("suite", "root"))
      assert(index.orderedOwnersAtOrAbove(Path.of("/apps/suite"))(_ != "suite") == Vector("root"))
      assert(
        index.orderedOverlaps(Path.of("/apps/suite")) == Vector(
          PathOverlap(PathOverlapKind.AtOrAbove, "suite"),
          PathOverlap(PathOverlapKind.StrictlyBelow, "beta"),
          PathOverlap(PathOverlapKind.AtOrAbove, "root"),
          PathOverlap(PathOverlapKind.StrictlyBelow, "alpha")
        )
      )
      assert(
        index.orderedOverlaps(Path.of("/apps/suite"))(_ != "suite") == Vector(
          PathOverlap(PathOverlapKind.StrictlyBelow, "beta"),
          PathOverlap(PathOverlapKind.AtOrAbove, "root"),
          PathOverlap(PathOverlapKind.StrictlyBelow, "alpha")
        )
      )

      val tied: PathOwnerIndex[String] = PathOwnerIndex.build(Vector(
        (Path.of("/apps/suite/child"), "child", 1),
        (Path.of("/apps/suite"), "parent", 1)
      ))
      assert(
        tied.orderedOverlaps(Path.of("/apps/suite")) == Vector(
          PathOverlap(PathOverlapKind.AtOrAbove, "parent"),
          PathOverlap(PathOverlapKind.StrictlyBelow, "child")
        )
      )

      val widened: PathOwnerIndex[CharSequence] = index
      assert(widened.orderedOwnersAtOrAbove(Path.of("/apps/suite")) == Vector("suite", "root"))
      assert(
        widened.orderedOverlaps(Path.of("/apps/suite"))(_.toString != "root") == Vector(
          PathOverlap[CharSequence](PathOverlapKind.AtOrAbove, "suite"),
          PathOverlap[CharSequence](PathOverlapKind.StrictlyBelow, "beta"),
          PathOverlap[CharSequence](PathOverlapKind.StrictlyBelow, "alpha")
        )
      )
