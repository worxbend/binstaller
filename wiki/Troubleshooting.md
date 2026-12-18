# 🩺 Troubleshooting

Error messages, decoded. Each row is what `binstaller` actually prints, what it means, and the fix.

> 💡 First move for almost anything: run `binstaller plan` (writes nothing) and add `--verbose`.
> The plan header alone answers most "why did it do that?" questions.

Every apply-time failure prints a summary line followed by indented detail pairs,
ending with a `suggestion:` line that names what to check or change — read that
line first.

---

## 🐧 Linux: glibc too old

`install.sh` stops with one of:

```text
error: glibc 2.35 is too old; binstaller requires glibc 2.39 or newer
error: unsupported C library: musl libc (x86_64) (binstaller requires glibc 2.39 or newer)
```

The release binary is a GraalVM native image built on **ubuntu-24.04** and dynamically
linked against **glibc 2.39** — that is the floor. Older glibc, and non-glibc systems
such as Alpine (musl), cannot run it.

| Situation | Fix |
|---|---|
| `ldd --version` reports glibc older than 2.39 | Upgrade to a newer distro release (Ubuntu 24.04+, Debian 13+, Fedora 40+). |
| musl-based distro (Alpine, some containers) | No musl build is published — run binstaller inside a glibc-based container or VM. |

macOS is unaffected: the `macos-amd64` / `macos-arm64` tarballs have no glibc dependency.

---

## 📄 Manifest won't load

| Message | Meaning | Fix |
|---|---|---|
| `installer scripts are not supported; use direct binary or archive download` | The profile has an `installer:` block. | Convert it to a `download:` + optional `archive:` block. Script execution is intentionally unsupported. |
| `duplicate tool name 'X'` | Two `spec.plan` entries share a name. | Rename one. Names are the selection key for `--only` / `--skip`. |
| `tool 'X' references unknown version 'Y'` | `spec.versionRef` has no matching `spec.versions` entry. | Add the version, or fix the reference. |
| `spec.plan[0].spec: required map is missing` | Fields were placed directly on the plan entry instead of under `spec:`. | Nest `versionRef`, `installDir`, `download`, `executables` under `spec:`. |
| `spec.plan[0].download: unknown field 'download'` | Same cause as above — unknown keys are rejected rather than ignored. | Move it under `spec:`. |

> 🧭 Decoding reports **every** problem at once, not just the first. Read the whole block —
> the "unknown field" and "required … is missing" lines usually describe the same mistake twice.

---

## 🧱 Strict-mode refusals

Strict failures have stable, greppable codes:

```text
strict-policy[<code>]: <reason>; suggestion[<code>]: <suggestion>
```

| Situation | Fix |
|---|---|
| Dynamic `latest-url` version, or a download URL containing `/latest` | Pin the version, or set `policy.allowDynamicLatestUrls: true` after review. |
| Missing `download.checksum` | Add a checksum, use `checksum.discover`, or set `policy.allowMissingChecksums: true`. |
| `sudo: true` symlink | Drop it, or set `policy.allowSudoSymlinks: true`. |

Prefer fixing the profile over adding the opt-in. The opt-ins exist so exceptions are **explicit
and reviewable**, not so they become the default.

---

## 🌐 Network and URL problems

| Symptom | Cause | Fix |
|---|---|---|
| URL rejected before any request | Not HTTPS, or no host. | Use a full `https://` URL. |
| Host rejected | It names or resolves to loopback, link-local, private, site-local, multicast or a cloud-metadata endpoint. | Use a public host. This guard also applies to **every redirect hop**. |
| `http-text resolver failed: …` | The `resolver.url` fetch failed. | Check the URL by hand: `curl -sSfL <url>`. |
| `version 'X' did not resolve to a concrete value` | A resolver returned nothing usable. | Verify the endpoint returns a bare version string. |
| `binstaller-download-*.artifact` files in the temp directory | A run was interrupted in the middle of a download. | Nothing to do. Ctrl-C and SIGTERM remove them on exit. After a hard kill, the next download removes any that are over an hour old. |

---

## 🔐 Checksum failures

```text
checksum: sha256 expected <a>, got <b>
```

Something changed. In order of likelihood:

1. **The upstream artifact was re-published** under the same version — common with `latest` URLs.
2. **Your pinned checksum is stale** after a version bump.
3. **The download was truncated or corrupted.**
4. Something is genuinely wrong. Don't paste in the new digest reflexively.

The error deliberately tells you to *verify the downloaded artifact before updating the manifest
checksum*. Do that. Then update the value, or switch to `checksum.discover` so the digest comes
from the upstream `SHA256SUMS` file.

Under `--locked`, a tool with no manifest checksum is verified against the lock file. The error
then reads `checksum source: pinned by lock file <path>`. Verify the artifact, then re-run
`binstaller lock` to record the new digest.

> ⚠️ A checksum must be exactly 64 hexadecimal characters. Anything else is rejected at load time.

---

## 🗜️ Archive and path errors

| Message | Meaning |
|---|---|
| `archive extraction: …` | Extraction failed — usually a `from:` path that doesn't exist in the archive. |
| `… must not contain traversal segments` | A `to:` path contains `..`. |
| `… must not be drive-prefixed` / `must not contain backslashes` | Windows-style path in a `to:` target. |
| `… must not contain control characters` | Non-printable characters in a resolved path. |
| `verify executable: missing <path>` | The declared executable isn't there after extraction. |
| `staging: <path>: permission denied` | The account running `apply` can't write next to the install directory. Filesystem failures name the reason after the path: `permission denied`, `no such file`, `already exists` or `directory not empty`. |
| `symlink path must not equal its target` | A symlink's `path` and `target` name the same file. Creating the link would delete the executable it should expose. Give the link its own name. |
| `installDir must not be nested inside tool 'X' installDir` / `installDir must not contain the installDir of tool 'X'` | Two tools share an install directory, or one sits inside the other. Installing one would replace the other, so this fails even when `--only` or `--skip` leaves X out. Give each tool its own directory. |
| `archive source must not be current directory` / `archive target must not be current directory` | A `files` mapping uses `.` as its `from:` or `to:`. Only a `directories` mapping may: `from: "."` is the whole archive, `to: "."` the install directory. |
| `zip end of central directory record not found` / `malformed zip central directory` | The file is not a zip, is damaged or truncated, or has so much appended after it that its end record is no longer within the last 64 KiB. Check the checksum and download it again. |
| `multi-disk zip archives are not supported` | The zip is one part of a split archive. Download the single-file release instead. |
| `invalid tar entry mode` | A file member's mode field in the tar is not an octal number. The archive is damaged or was written by a broken tool. |

**A helper fails with `permission denied`** — a binstaller older than the release that keeps
archive execute bits installed unlisted helpers (Go's `pkg/tool/<os>_<arch>/compile`, for example)
without them. The first `apply` after upgrading reinstalls every tool whose `.binstaller-checksum`
lacks the install spec (see State and resume below), which restores those bits. A tool whose
install directory has neither `.binstaller-version` nor `.binstaller-checksum` can still be skipped
from saved state and keep the old modes: reinstall it once with `binstaller apply --force-installed`.

**Debugging a `from:` mismatch** — list the archive's real member names:

```bash
tar -tzf downloaded.tar.gz | head -30     # tar.gz
unzip -l downloaded.zip | head -30        # zip
```

Then match `from:` exactly, including any leading directory such as
`nvim-linux-x86_64/bin/nvim`.

`verify executable: missing` almost always means your `to:` target and your `executables[].path`
disagree. They must point at the same relative path inside `installDir`.

---

## 💾 State and resume

| Message | Fix |
|---|---|
| `state file … does not match this manifest: expected profile 'A' with fingerprint …` | You edited the manifest or renamed the profile. Re-run with `--reset-state`. |
| `state file … uses schema version N, expected M` | State from an older binstaller. Re-run with `--reset-state`. |
| `absolute state paths are not allowed` | `stateFile` must be a bare filename. |
| `state path must be a filename in the current working directory` | Remove directory components from `stateFile`. |
| `state filename must not be empty` | Set a real filename, or drop the field. |

Tools that already succeeded are skipped on a compatible re-run — both via apply state and via
the `.binstaller-version` / `.binstaller-checksum` files stored in each install directory — that's
the feature, not a bug. Use `--reset-state` to ignore incompatible or stale state files, and use
`--force-installed` when you want to bypass on-disk version/checksum checks and reinstall every
selected tool.

A tool is reinstalled, not skipped, when its install spec changed: the download URL, archive type
or mappings, executables or their modes, `createDirectories`, or local symlinks. Fixing a wrong
`download.url` therefore takes effect on the next `apply` without `--force-installed`.

Every tool reinstalling once on the first `apply` after upgrading binstaller is expected: older
releases did not record the install spec in `.binstaller-checksum`. That run needs network access.
Offline, the first tool in manifest order fails its download and the run stops there and exits
failed, while existing installs stay untouched. Run one online `apply`, or `--skip` the tools that
cannot be reached: with the default policy they show up one per run, and with
`spec.policy.continueOnError: true` all in one run. Tools with sudo symlinks ask for sudo once.

---

## 🧑‍💼 Sudo symlinks

| Message | Fix |
|---|---|
| `sudo symlinks are not allowed by policy.allowSudoSymlinks` | Set `policy.allowSudoSymlinks: true`, or remove `sudo: true`. |
| `sudo credentials unavailable for <link> -> <target>` | The run is non-interactive and there's no cached sudo credential. Run `sudo -v` first, or run interactively — binstaller **fails closed** rather than guessing. |
| `sudo credentials canceled for <link> -> <target>` | You cancelled the prompt. That symlink fails; `continueOnError` decides whether the rest proceeds. |

---

## 🧊 Locked apply refusals

All rendered as `locked apply refused by <path>: <reason>`.

| Reason | Fix |
|---|---|
| `lock file … is missing` | Run `binstaller lock`, or drop `--locked`. |
| `manifest fingerprint changed: …` | You edited the profile. Re-run `binstaller lock` and commit both files together. |
| `tool 'X' version changed: lock has 'A', resolved 'B'` | Upstream moved. Re-lock deliberately. |
| `tool 'X' has no locked sha256 digest` | The lock entry lost its digest, usually through a hand edit. Re-run `binstaller lock`; it records a digest for every tool. |
| `tool 'X' sha256 changed`, `size changed` or `download provenance changed` | The gate downloaded the artifact and it no longer matches the lock. Find out why upstream changed it before you re-lock. |
| `missing lock entry for tool 'X'` | The lock file never got an entry for X. It was written for a subset of tools: by `lock --only` without X, or by `lock` on a host whose `when` selectors leave X out. (A tool added to the manifest later shows up as `manifest fingerprint changed` instead.) Run `binstaller lock --only X` with the same `--lock-file`; the entries already there are kept. |

---

## 🖥️ Output looks wrong

| Symptom | Explanation |
|---|---|
| No colours, no progress bars | Output isn't a terminal. Plain line-oriented text is intentional so piping stays safe. |
| `WARNING: A terminally deprecated method in sun.misc.Unsafe has been called` | Harmless. Older release binaries print this JDK notice once per run, because some dependencies still use an old Scala lazy-initialization scheme. Nothing is wrong with the install; upgrade binstaller to get rid of it. |
| Progress bars overwrite each other | Concurrent downloads share a redrawn progress block. It settles once downloads finish. |
| A download label shows an opaque ID instead of a filename | The label comes from the **final** URL, and some CDNs use signed, opaque asset paths. The install itself is unaffected. |

---

## 🐛 Still stuck?

Collect this before filing an issue:

```bash
binstaller --version
binstaller plan --config your.yaml --verbose 2>&1 | head -60
```

Then open a [GitHub issue](https://github.com/worxbend/binstaller/issues/new) with the profile
snippet (redact anything private), the command, and the full output.
