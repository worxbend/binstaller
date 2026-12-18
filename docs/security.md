# Security Model

Date: 2026-07-18

`binstaller` installs binary tool distributions from a user-provided manifest.
The manifest is trusted configuration, but downloads, archive metadata, terminal
text, and process output are treated as untrusted input at display and install
boundaries.

## Trust Boundaries

- YAML parsing and validation are the first trust boundary. Unsupported fields
  that would execute scripts are rejected before planning.
- Version resolver and download URLs must be HTTPS and have a host. Hosts that
  name or resolve to loopback, link-local, private, site-local, multicast, or
  known cloud-metadata endpoints are rejected, and each redirect hop is
  re-validated against the same guard before the request is followed.
- Only a fixed allowlist of non-secret environment variables (`HOME`, `USER`,
  `LOGNAME`, `SHELL`, `XDG_*`) is exposed to manifest interpolation, so a
  manifest cannot interpolate an arbitrary process secret into an outbound URL.
- Downloaded bytes are untrusted until bounded, checksum-verified when a
  checksum is configured, extracted or staged, and executable paths are verified.
- Archive member names and mapped targets are untrusted and must remain inside
  staging or install roots.
- CLI rendering scrubs terminal control characters and redacts sensitive
  environment-derived values at display boundaries.
- State files are local resume metadata, not a security authority.

## Unsupported Installer Scripts

Manifest installer scripts are deliberately unsupported. A profile containing an
`installer` block fails during config loading with:

```text
installer scripts are not supported; use direct binary or archive download
```

This keeps shell syntax, inherited environment, cleanup, timeout, and sudo
behavior out of the manifest contract.

## Command Boundaries

The remaining external process boundaries are intentionally narrow:

- `sudo -n true`, `sudo -n ln -sfn <target> <path>`, and when an injected
  credential provider supplies a password,
  `sudo -S -p "" ln -sfn <target> <path>` for privileged symlinks.

Archive extraction no longer shells out to the system `tar`; all archive types
are decoded in-process. Core command execution uses argv, not manifest-provided
shell strings. Process execution has a default 15 minute timeout. On timeout,
process descendants and the root process are forcibly stopped before captured
output is collected. Failure messages quote arguments so diagnostics preserve
argument boundaries.

Password-backed sudo uses modeled secret stdin. The password is not included in
argv, environment variables, command previews, command diagnostics, installer
events, apply state, or logs. Command failures redact the secret
from command messages and captured stdout/stderr before they reach renderers or
state.

## Archive Safety

Native `zip`, `tar.gz`, and `tar.xz` extraction rejects unsafe paths before
writing mapped files. `tar.xz` is decoded with an in-process XZ reader and flows
through the same tar member handling as `tar.gz`, so it no longer depends on the
system `tar`. The native tar path rejects symlink, hardlink, and unsupported tar
entry types. Duplicate archive member sources and duplicate output targets are
rejected. All archive types are equivalent with respect to path confinement.

Extraction enforces an aggregate expanded-byte budget across all copied members,
independent of the compressed download cap, to bound decompression bombs that
would otherwise exhaust disk.

Exactly one bit of an archive's permission metadata reaches disk: whether a
member is executable, read from the tar header mode or from the Unix mode in a
zip central-directory record made on Unix or macOS. Every extracted file is
created with a constant mode chosen by that bit, so the umask decides who may
read or run it. Read, write, setuid, setgid, sticky and ownership bits from the
archive are never applied, and zip symlink-typed entries are never made
executable. A `mode` configured for a declared executable is applied after
extraction and always wins.

The zip central directory is validated before any member is written: its end
record must lie within the last 64 KiB of the file, a ZIP64 end record must sit
where its locator says, the directory must line up with the record that follows
it, names must be valid UTF-8, safe and unique, and multi-disk archives are
refused. An end record that closes the file exactly is preferred. Bytes
appended after the end record, such as padding, are tolerated, as the JDK's own
zip reader tolerates them, but never read: members are streamed from the start
of the file, and the directory must still line up with the record.
A tar file member whose mode field is not octal is refused.

### Extraction Budgets

Extraction refuses an archive as soon as it would exceed any of these budgets:

- Bytes written to disk across all members: 1 GiB.
- Bytes inflated from the compressed stream, including members that are only
  skipped over: 4 GiB. This is the decompression-bomb guard.
- Entry count: 65536, bounding archives of millions of tiny members.
- Zip central directory: 64 MiB and no more records than the entry-count
  limit, read once before extraction.
- Wall-clock time: 5 minutes, catching degenerate stalls that stay under the
  byte budgets.

A very large but legitimate archive can trip these limits. Extraction then
fails before the install is replaced, the staged tree is discarded, and the
previous install stays in place. The failure message names the exceeded
budget (extracted byte limit, inflated byte limit, entry count, or time
budget), which is the signal to re-check whether the artifact is what it
claims to be.

Known deferred archive gaps are documented in [Hardening Review](hardening-review.md).

## Checksum Policy

Configured checksums use SHA-256 and must be 64 hex characters. Apply verifies
the checksum before staging replacement.

Missing checksums are currently allowed to support dynamic upstream assets and
developer convenience. They are surfaced as `not configured`, `missing`, or
`no-checksum` risk markers in CLI plan views. Production profiles should add
checksums and use `policy.mode: strict`. Strict mode rejects missing checksums
unless `policy.allowMissingChecksums: true` is explicitly set.

## Strict Policy Mode

`policy.mode` defaults to `developer` for compatibility with local tool
profiles. Developer mode allows dynamic latest URLs and missing checksums by
default. Sudo symlinks still require `policy.allowSudoSymlinks: true`.

`policy.mode: strict` rejects production-sensitive risks unless the manifest
explicitly opts in:

- Dynamic latest sources: `dynamic.latest-url` versions and download URLs that
  contain `/latest`.
- Missing SHA-256 checksums.
- Sudo symlinks, unless `policy.allowSudoSymlinks: true`.

Strict-policy failures render as validation-style messages with stable
`strict-policy[...]` codes and matching `suggestion[...]` hints.

Apply-time failures render as a summary line followed by indented detail pairs,
the last of which is always a `suggestion:` line naming what to check or change.

## Sudo Policy

Sudo is available only for symlink creation. It requires all of the following:

- The manifest declares `policy.allowSudoSymlinks: true`.
- The symlink entry sets `sudo: true`.
- The sudo symlink destination path is absolute.

Ordinary downloads, archive extraction, executable checks, local symlinks, and
state writes do not cross the sudo boundary.

The privileged-command flow is:

1. Core probes cached credentials with fixed `sudo -n true` argv.
2. If cached credentials are valid, core creates the symlink with fixed
   `sudo -n ln -sfn <target> <path>` argv and does not request a password.
3. If the cache probe fails, core asks an injected `SudoCredentialProvider` for
   one password for that privileged operation.
4. CLI production runs request a password from the interactive terminal when a
   cached sudo credential is unavailable. Non-interactive runs fail closed with
   an unavailable-credentials diagnostic.
5. The password-backed command uses fixed `sudo -S -p "" ln -sfn <target>
   <path>` argv plus secret stdin.

Credential cancellation is typed as `SudoCredentialError.Canceled` and becomes a
tool failure for the current privileged symlink. It does not cancel the whole
process by itself; existing `continueOnError` behavior determines whether later
tools continue.

## Selection And Apply

CLI selection uses `--only` and `--skip`. The selected names are converted to
core `ToolSelection` before plan rendering, lock generation, or apply. Plan
must not replace installs, create symlinks, or write state. A plain `plan`
downloads no artifact.

`lock` and the `--locked` gate inspect every selected artifact: they download
it once, hash it, and keep nothing on disk. The gate runs before any install
and covers every selected tool, including one the state file would skip.
`apply --locked` then downloads each artifact again for the install and
verifies those bytes against the locked digest.

CLI apply is confirmed by default. Running `apply` performs downloads, install
replacement, symlinks, and state writes subject to manifest policy and selected
tools.

## State-File Policy

Apply state records schema version, profile name, manifest fingerprint, and
per-tool status. It is used for resume only.

Current rules:

- The state path comes from `--state` or `spec.policy.stateFile`.
- Apply accepts only a current-directory filename.
- Absolute paths, nested relative paths, and empty names are rejected.
- Plan does not validate or touch the state file.
- State is written after terminal tool results through a same-directory temp
  file and atomic move. Lock files use the same persistence mechanism.
- Incompatible profile names or manifest fingerprints fail unless
  `--reset-state` is used.

## Redaction And Display Safety

Resolution derives redactions from sensitive runtime variable names. Renderers
scrub display lines, command-output tails, plan output, versions output, apply
errors, progress labels, and state messages.

Redaction is display-only: raw values are preserved for filesystem and network
behavior. This prevents corrupting legitimate paths or URLs while reducing
secret exposure in terminal output.

Passwords have a stronger guarantee than ordinary display redactions: password
values are wrapped as secret command input and are never part of the stable
renderable data model. Tests cover no leakage into command argv/spec strings,
command diagnostics, installer events, or apply state.

Terminal-control scrubbing is also display-only. Untrusted text is collapsed
into safe terminal lines before rendering so config values, resolver output,
download diagnostics, and command stdout/stderr snippets cannot inject cursor
movement, alternate-screen toggles, color resets, or mouse-mode escape sequences
into CLI output.

## Remaining Risks

- Downloads and HTTP text/metadata reads have bounded sizes and a deadline for
  full body consumption. Their effectiveness still depends on the underlying
  HTTP client being able to interrupt a stalled stream.
- Missing checksums are still accepted by developer-mode profiles.
- End-to-end release integrity is anchored by keyless Sigstore signatures over
  each release artifact, verified by `scripts/install.sh` when `cosign` is
  present. The per-release SHA-256 files defend against corruption but share the
  release origin, so they are not an independent trust anchor on their own.
- ZIP external attributes remain deferred.
- Credential-provider cancellation is scoped to the credential request/current
  privileged operation. It is not a general cancellation mechanism for an
  already-running download, extraction, or command.
- Native image validation is environment-bound when `native-image` is not
  installed locally; the release workflow remains the native build boundary.
