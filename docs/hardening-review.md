# Hardening Review

Date: 2026-06-29 (updated 2026-07-18)

Scope: post-implementation review of config parsing, version resolution, downloads,
archive extraction, symlink creation, state writes, plan fidelity, CLI
reporting, tests, and release workflow.

## Findings And Recommendations

### Must Fix

- Implemented: Runtime version resolver and download URLs now must be HTTPS and
  include a host. Non-HTTPS manifests fail during resolution before downloads or
  writes.
- Implemented: Runtime HTTP clients now use a 30 second connect/request timeout.
  Redirects are followed manually (the JDK client is set to never auto-redirect)
  with a hop limit, and each hop is re-validated as HTTPS and against the
  network-target guard before it is followed.
- Implemented: External process execution now has a bounded timeout. The default
  process timeout is 15 minutes, and tests cover timeout behavior.
- Implemented: Resolved tool install directories must be children of
  `spec.policy.appsDir` and must not be nested under another tool's install
  directory. This reduces accidental clobbering of unrelated user files, state
  files, and sibling tools.
- Implemented: Manifest installer scripts are no longer supported. Installer
  blocks are rejected during config decoding, keeping the binary installer
  focused on direct downloads and archive extraction.
- Implemented: Process failure rendering now quotes argv elements so diagnostics
  preserve argument boundaries and do not imply shell evaluation.
- Implemented (2026-07-18): `tar.xz` extraction is now native and in-process. An
  XZ reader (`org.tukaani:xz`) feeds the same tar member handling as `tar.gz`,
  so member names, types, and mapped targets are validated before any bytes are
  written. The system `tar` fallback and its `allowTarXzFallback` policy gate
  were removed; all archive types now share one confinement path.
- Implemented (2026-07-18): Manifest URL interpolation is restricted to a fixed
  allowlist of non-secret environment variables, and every resolver/download URL
  (including each redirect hop) is checked against a network-target guard that
  rejects loopback, link-local, private, multicast, and cloud-metadata hosts.
- Implemented (2026-07-18): Archive extraction enforces an aggregate expanded-byte
  budget in addition to the compressed download cap, bounding decompression bombs.

### Should Fix

- Require checksums, lock-file entries, or signed provenance for dynamic sources
  before encouraging production use. Current output calls missing checksums out
  as `not configured`, but absence is still accepted.
- Implemented: Downloads stream to a temp file instead of memory and stop at a
  512 MiB cap. A `Content-Length` above the cap fails before the body is read.
- Add redirect provenance to plan/lock output, including the final effective URL
  where the JDK client exposes it.
- Add retry policy for transient HTTP failures, keeping retries off for scripts
  unless idempotence is modeled.
- Add broader malformed archive tests for symlink, hardlink, device, and
  duplicate cases across all supported archive types. Permission metadata is
  now covered: tar and zip tests pin which mode bits reach disk.
- Add richer structured reporting for apply, including per-tool phases and
  redacted command/env detail in verbose mode.
- Exercise the GitHub release workflow in CI with a real native-image run and
  record native smoke logs.

### Later

- Add policy profiles such as `strict`, `developer`, and `legacy-compatible`.
- Implemented (2026-07-18): Release artifacts are signed with keyless Sigstore
  (`cosign sign-blob`) in the release workflow, and `scripts/install.sh` verifies
  the bundle against the workflow's OIDC identity when `cosign` is available. The
  unmodified OpenSSF SLSA starter workflow that attested to dummy files was
  removed. SBOM export is still outstanding.
- Revisit sandboxed installer execution only if a future manifest contract makes
  scripts necessary again.
- Add a manifest schema document or generated reference once the v1alpha1 shape
  stabilizes.

## Required Review Questions

- Can manifest values become executable shell syntax? Interpolation treats shell
  syntax as text. External process boundaries are `ProcessBuilder` argv calls.
  Manifest installer scripts are rejected; the only remaining intentional
  external process boundary is sudo symlink creation.
- Are command args preserved as argv? Yes for sudo symlinks; plan now quotes
  args for display and failure output quotes argv elements.
- Can archives write outside staging? All three archive types (zip, tar.gz,
  tar.xz) validate member names and mapped targets before writing. `tar.xz` is
  decoded in-process and shares the native tar member handling, so it has the
  same pre-write confinement as the other formats.
- Can archives create unsafe symlinks, hardlinks, special files, duplicate
  paths, permissions, or ownership escapes? The native tar path (used by both
  tar.gz and tar.xz) rejects link and unsupported tar entry types. Extraction
  ignores archive ownership and keeps only the execute bit of a member's mode;
  setuid, setgid, sticky and write bits are never applied. Duplicate mapped
  targets are rejected. Native zip treats non-directory entries as files: a
  symlink-typed entry is never made executable, but it is still extracted as a
  file holding the link text, and should gain explicit rejection.
- Can manifest paths escape appsDir or clobber user files? Resolved install dirs
  now must be under `appsDir` and cannot nest inside another tool. Executable,
  create-directory, local symlink, and archive target writes are constrained
  under the install/staging directory at apply time. State paths remain limited
  to current-working-directory filenames.
- Are downloads atomic and verified before replacement? Direct binary and native
  archive installs download, verify checksum when configured, stage, apply modes,
  then replace.
- Are checksums supported consistently, and where should they become required?
  SHA-256 is enforced when configured for all download strategies. Missing
  checksums are visible in plan output but accepted; checksums should become
  required for pinned production profiles or represented in a lock file.
- Are examples free of placeholder checksums and unsafe dynamic sources? Example
  checksums are concrete where present. Several dynamic latest-url entries have
  no checksum and remain acceptable only as developer convenience until lock-file
  or provenance work lands.
- Are redirects, content length, content type, max size, and timeout predictable?
  Redirects are followed manually with a hop limit, and each hop must stay HTTPS
  and pass the network-target guard. Requests time out, and downloads are bounded
  by a compressed-size cap with an additional aggregate expanded-byte budget
  during extraction. Content-type is not enforced.
- Can installer scripts unexpectedly use sudo or inherit unsafe env? No through
  the manifest model: installer script blocks are rejected during config
  decoding.
- Can installer scripts read sensitive parent env vars? No through binstaller,
  because installer script execution is not supported.
- Do installer scripts have timeout/cancellation and cleanup behavior? Installer
  scripts are not executed. External process execution still has a timeout for
  the remaining structured process boundaries.
- Are sudo symlinks impossible unless configured? Yes. Config validation gates
  sudo symlinks with `policy.allowSudoSymlinks`; apply preflight also requires
  policy allowance before writes.
- Are sudo operations rendered exactly and highlighted? Dry-run renders exact
  `sudo ln -sfn` commands with quoted args and `sudo risk` markers. Apply uses
  structured argv.
- Is state written atomically and stale state safe? State is written through a
  temp file in the same directory and `ATOMIC_MOVE`; incompatible profile names
  or fingerprints fail unless `--reset-state` is used.
- Are error messages actionable without exposing secrets? Validation and apply
  failures include paths/actions. Some filesystem and process errors still
  include paths by design; a filesystem error names its reason after the path.
- Are plan and apply close enough? Plan and apply share resolution and
  selection. Apply has extra preflight and executor phases.
- Do tests cover real failure modes? Tests cover invalid manifests, URL scheme,
  archive traversal, shell metacharacters as text, unsafe symlink policy, checksum
  mismatch, timeout, stale state, continue-on-error, and plan
  no-write behavior. More archive metadata and native-release tests are still
  recommended.
- Is the manifest understandable after all tools? The manifest remains one
  `BinaryDistributionProfile` with policy, vars, versions, and ordered plan
  entries. A schema reference should be added before broad external use.
- Which old broad-bootstrap modules should be deleted, retained, or split out?
  No old broad-bootstrap source modules remain in this implementation. README and
  release workflow were already pivoted to `binstaller`.
