# Developer API

`BinaryInstaller` is the typed, embedded entry point for resolving plans and writing lock files.
The existing `BinaryInstallerService` and `InstallerOptions` APIs remain available for CLI-shaped
integrations and rendered output.

Use `BinaryInstaller.useDefault` for production code. It creates one JDK HTTP client for the
synchronous callback and closes it after the callback returns or throws. Do not retain the
installer outside that callback. Advanced integrations can use `BinaryInstallerService.resolving`
to inject HTTP, metadata, persistence, and installation boundaries. Related API references are the
JDK client's [deterministic lifecycle](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpClient.html)
and Coursier's [embedded API](https://get-coursier.io/docs/api).

```scala
import binstaller.core.*

BinaryInstaller.useDefault: installer =>
  installer.plan(PlanRequest(ProfileInput.Yaml("""
    |apiVersion: binstaller.io/v1alpha1
    |kind: BinaryDistributionProfile
    |metadata:
    |  name: offline-example
    |spec:
    |  policy:
    |    appsDir: /opt/offline-tools
    |  vars: {}
    |  versions:
    |    hello: "1.0.0"
    |  plan:
    |    - name: hello
    |      kind: binary-tool
    |      spec:
    |        versionRef: hello
    |        installDir: /opt/offline-tools/hello
    |        download:
    |          url: https://example.invalid/hello-${version}
    |          filename: hello
    |          checksum:
    |            algorithm: sha256
    |            value: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
    |        executables:
    |          - path: bin/hello
    |  """.stripMargin))) match
    case Right(plan) =>
      plan.tools.foreach(tool => println(s"${tool.name}: ${tool.version}"))
    case Left(error) => Console.err.println(ResolvePlanError.renderLines(error).mkString("\n"))
```

This example does not contact a version resolver or checksum-discovery source: the version and
SHA-256 digest are literals. `plan` is therefore offline. A later `apply` or `lock` still needs
the artifact URL when it downloads or inspects that artifact.

To create a lock file, pass an explicit `Path`; success returns both the normalized path that was
saved and the exact `LockFile` value that was stored.

```scala
import binstaller.core.*
import java.nio.file.Path

BinaryInstaller.useDefault: installer =>
  installer.lock(
    LockRequest(ProfileInput.File(Path.of("profile.yaml")), Path.of("binstaller.lock.json"))
  ) match
    case Right(report) => println(report.path)
    case Left(error)   => Console.err.println(LockCommandError.renderLines(error).mkString("\n"))
```

`ProfileInput.File` reads YAML from a path and `ProfileInput.Yaml` accepts in-memory YAML. The
new request types are additive. See the [prerelease config API](architecture.md#prerelease-config-api)
for the validated configuration model and compatibility notes.

## Additive Metadata, Force-Install, And Transition Types

Recent core extensions are additive and preserve source compatibility for existing callers via
defaulted parameters and default trait methods, except where noted under the source-incompatible
changes below:

- `ForceInstalled` (`Enabled` | `Disabled`, with `ForceInstalled.fromFlag(Boolean)`): policy toggle
  for bypassing both state-based and on-disk metadata skip checks during `apply`.
  `InstallerOptions.forceInstalled` defaults to `ForceInstalled.Disabled`.
- `InstalledMetadata(version, artifactSha256, fileChecksums, installSpecSha256 = None)` and
  `InstalledFileChecksum(relativePath, sha256)`: typed representation and codec for
  `.binstaller-version` (`InstalledMetadata.versionFileName`) and the `sha256sum`-compatible
  `.binstaller-checksum` (`InstalledMetadata.checksumFileName`) written inside each staged install
  directory, with `renderVersionFile`, `parseVersionFile`, `renderChecksumFile`,
  `parseChecksumFile`, and `parseMetadataFiles`.
  - `installSpecSha256` is the SHA-256 of the tool's resolved install spec (download URL, archive
    type and mappings, executables and modes, `createDirectories`, local symlinks).
    `InstalledMetadata.installSpecSha256For(tool)` computes it for a `ResolvedTool`. `None` means
    the metadata predates the digest, and such metadata never justifies a skip.
  - `renderChecksumFile(artifactSha256, fileChecksums, installSpecSha256 = None)` writes an
    `# install-spec-sha256:` header after `# artifact-sha256:` when the digest is given.
  - `parseChecksumFile` validates that header (a duplicate or malformed one rejects the file) but
    still returns only `(artifactSha256, fileChecksums)`. `parseMetadataFiles(versionContent,
    checksumContent)` is the inverse of `renderVersionFile` plus `renderChecksumFile` and returns
    the digest too.
- `InstallFileSystem` default NIO-backed methods: `writeInstalledMetadata`,
  `readInstalledMetadata`, `readInstalledVersion`, `verifyInstalledChecksums`, and
  `hasInstalledMetadata`. Implementations and direct callers of `writeInstalledMetadata` must add
  or pass its `installSpecSha256` parameter; see below.
- `VersionTransition(toolName, previousVersion, targetVersion, outcome)` and
  `VersionTransitionOutcome` (`Installed` | `Updated` | `Reinstalled` | `Skipped` | `Failed`):
  manifest-ordered version transition records with `VersionTransition.forCompleted`,
  `VersionTransition.render`, and `VersionTransition.outcomeLabel`.
- New defaulted fields on existing event and result types:
  - `InstallerEvent.DownloadProgress.version: Option[String] = None`
  - `InstallerEvent.Summary.versionTransitions: Vector[VersionTransition] = Vector.empty`
  - `InstallerResult.versionTransitions: Vector[VersionTransition] = Vector.empty`

Source-incompatible changes to the prerelease core types:

- `ResolvedChecksum.isConfigured` and `ResolvedChecksum.isDiscovered` are removed. Match on
  `ResolvedChecksum.source` instead.
- `ResolvedChecksumSource` has a third case, `Locked(lockPath)`: a digest that `--locked` took
  from the lock file for a tool whose manifest declares no checksum. Exhaustive matches need the
  new case.
- `ToolInstallError.ChecksumMismatch` has a fifth field, `suggestion`.
- `LockReport` has a third field, `keptEntries`: how many entries a lock run kept from a
  compatible existing lock file.
- `UrlProvenance.fromResponse` is removed. Build `UrlProvenance(initialUrl, finalUrl, redirects)`
  directly.
- `InstalledMetadataPort.writeInstalledMetadata` (and so `InstallFileSystem` and
  `DelegatingInstallFileSystem`) has a fourth parameter, `installSpecSha256: Sha256Digest`, with
  no default. Overrides must add it, and direct callers, such as a hand-written decorator that
  forwards to its delegate, must pass it. A port must persist the digest and return it as `Some`
  from `readInstalledMetadata`; a port that returns `None` gets no metadata-based skips, so its
  tools are reinstalled on every run. `renderChecksumFile` and `parseMetadataFiles` cover a port
  that stores the files elsewhere.
- `InstalledMetadata` has a fourth field, `installSpecSha256: Option[Sha256Digest] = None`.
  Three-argument construction still compiles, but patterns that bind three fields break, and
  equality now compares the digest too.
