# Testing Guide

Date: 2026-10-13

CI runs on JDK 21 and the latest stable JDK 27. Mill uses the selected system
JDK, and Scala emits Java 21 bytecode.

Use the checked-in Mill launcher. The project is a Scala 3/Mill build; do not
add sbt, Maven, Gradle, npm, or Make for normal validation.

## Project-Native Targets

Focused tests:

```bash
./mill config.test
./mill core.test
./mill cli.test
```

Broad checks:

```bash
./mill __.compile
./mill __.test
./mill mill.scalalib.scalafmt/checkFormatAll
git diff --check
```

App smokes:

```bash
./mill app.run --help
./mill app.run plan --config config.example.yaml
./mill app.run versions --config config.example.yaml
./mill app.run lock --config config.example.yaml --lock-file /tmp/binstaller.lock.json
```

Use `./mill mill.scalalib.scalafmt/reformatAll` to repair formatting.

Compilation treats warnings as errors, including unused declarations and discarded
values. Fix the cause of a warning in the affected code; keep the same gate for
production code, tests, and examples.

The `Checks` workflow runs formatting, a `git diff --check` whitespace check,
compilation, tests, and the CLI help smoke test on Linux and macOS for pull
requests and pushes to `main`.

When changing config models, test both YAML decoding and
`BinaryDistributionProfile.validated(...)`. Checksum declarations should cover
both exclusive `ChecksumSource` cases. CLI tests should assert that typed output
adapters preserve plain core output and that command-level option inheritance
reaches every supported command.

## Mill Output

For long Mill commands, stream and save output with `tee`:

```bash
LOGFILE="/tmp/binstaller-check-$(date +%s).log"
./mill __.test 2>&1 | tee "$LOGFILE"
```

Do not pipe Mill output through `grep`, `head`, `tail`, or `/dev/null`; that
can hide diagnostics needed for follow-up fixes.

## Fake Download Patterns

Core and CLI tests avoid live downloads by injecting `BinaryDownloadClient` and
`HttpTextClient` implementations:

- A fake text client returns a pinned resolver value for `http-text` versions.
- Routing text clients also cover GitHub latest-release metadata used by
  `versions` for release-download URLs.
- A fake binary client returns a temporary-file artifact or a typed
  `BinaryDownloadError`.
- Progress tests implement `downloadArtifactWithProvenance(url, observer)` and
  emit started, advanced, and finished events before returning the artifact.
- Routing clients map URLs to bytes so multi-tool apply tests can prove
  continue-on-error and state behavior.
- Redirect tests hand `RoutingHttpClient` one canned response per URL. Like the
  production transport it never follows a redirect itself, so the real follow
  loop runs: per-hop host guard, hop recording, and hop body close.
- Stale-artifact tests build `DownloadArtifactFiles` over a temp directory with
  a fixed clock and a recording exit registration. No test waits for a process
  exit.

Prefer these injected boundaries over local HTTP servers. Redirect and timeout
behavior are tested through them too.

## Fake Archive Patterns

Archive tests build small in-memory artifacts:

- ZIP tests use `ZipOutputStream`. Mode tests patch a central-directory
  record's host system and Unix mode (with an optional archive comment),
  rewrite the end record into the ZIP64 form, and append zero padding after
  the end record. Duplicate-member regressions hand-build local headers plus a
  central directory that lists a name once or twice.
- `tar.gz` tests write minimal ustar headers through `GZIPOutputStream` and vary
  entry type flags to cover files, directories, links, and unsupported metadata.
  Mode tests also set the ustar mode field.
- Modes are written with `octal("0755")`: Scala 3 has no octal literals.
- `tar.xz` tests compress tar fixtures with `XZOutputStream` and exercise the
  in-process extractor without depending on system `tar`.

Keep archive tests small, deterministic, and focused on path safety, metadata
rejection, mapping behavior, and previous-install preservation.

## Terminal Output Assertions

CLI output includes ANSI styling. Tests normally compare behavior after stripping
ANSI SGR color sequences:

```scala
private def stripAnsi(output: String): String =
  output.replaceAll("\u001b\\[[;\\d]*m", "")
```

Use plain-output assertions for text, command content, and progress summaries.
Keep at least one assertion proving colored output is present when color itself
is part of the behavior.

Strip ANSI and compare stable substrings for command output. Keep direct
assertions around in-place progress rendering where carriage returns are part
of the behavior.

## No-Write And State Assertions

Plan tests should use temporary `appsDir` and state paths, then assert those
paths were not created.

Stateful apply tests should use current-directory state filenames under a
temporary working directory. Assert completed tools are skipped, failed tools
are retried, incompatible fingerprints require `--reset-state`, and temporary
state files are cleaned up.

Installed-metadata and transition tests should verify `.binstaller-version` and
`.binstaller-checksum` persistence, symlink refusal, pre- and post-download
idempotent skipping, `--force-installed` / `ForceInstalled.Enabled` override,
and manifest-ordered `VersionTransition` reporting across skipped, installed,
updated, reinstalled, and failed outcomes. The checksum file also persists the
install-spec digest: a changed download URL or install layout must reinstall,
and metadata written without the digest must reinstall once and then skip. Seed
hand-written metadata with `seedInstalledMetadata(dir, tool, digest)` so it
carries the digest of the tool the test probes, and stand in for an install
made by an older release with `rewriteAsLegacyMetadata(installDir)`.

## Native Image Checks

Native image builds require GraalVM with `native-image` installed. Locally:

```bash
command -v native-image
java -version
GRAALVM_HOME=/path/to/graalvm ./mill app.nativeImage
```

If `native-image` is missing, record the blocker and the `java -version`
details. The release workflow uses GraalVM 25.5 (25.0.1 for Intel macOS) and
runs `./mill app.nativeImage` on Ubuntu 24.04 and macOS 15.
