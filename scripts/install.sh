#!/bin/sh
# Install the binstaller CLI from GitHub Releases.
#
# Usage:
#   curl --proto '=https' --tlsv1.2 -sSfL \
#     https://github.com/worxbend/binstaller/releases/latest/download/install.sh | sh
#
# Environment variables:
#   BINSTALLER_VERSION      Release tag to install, e.g. v0.3.0 (default: latest)
#   BINSTALLER_INSTALL_DIR  Directory to install the binary into (default: $HOME/.local/bin)
#   BINSTALLER_UPDATE_PATH  Set to 1 to append the install directory to existing shell rc files

set -eu

REPO="worxbend/binstaller"
VERSION="${BINSTALLER_VERSION:-latest}"
INSTALL_DIR="${BINSTALLER_INSTALL_DIR:-${HOME:?HOME is not set; set BINSTALLER_INSTALL_DIR explicitly}/.local/bin}"

info() {
  printf '%s\n' "$*"
}

die() {
  printf 'error: %s\n' "$*" >&2
  exit 1
}

require() {
  command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"
}

validate_version() {
  case "$1" in
    v*[!0-9A-Za-z.+-]* | *..* | v | "")
      die "invalid release version: $1 (expected a tag like v0.3.0)"
      ;;
    v*) ;;
    *)
      die "invalid release version: $1 (expected a tag starting with v, like v0.3.0)"
      ;;
  esac
}

quote_sh_single() {
  escaped="$(printf '%s\n' "$1" | sed "s/'/'\\\\''/g")"
  printf "'%s'" "${escaped}"
}

require_min_glibc() {
  actual="$1"
  required="$2"
  v1="${actual}"
  v2="${required}"
  while [ -n "${v1}" ] || [ -n "${v2}" ]; do
    p1="${v1%%.*}"
    p2="${v2%%.*}"
    case "${v1}" in
      *.*) v1="${v1#*.}" ;;
      *) v1="" ;;
    esac
    case "${v2}" in
      *.*) v2="${v2#*.}" ;;
      *) v2="" ;;
    esac
    p1="${p1:-0}"
    p2="${p2:-0}"
    while [ "${p1}" != "0" ] && [ "${p1#0}" != "${p1}" ]; do
      p1="${p1#0}"
    done
    while [ "${p2}" != "0" ] && [ "${p2#0}" != "${p2}" ]; do
      p2="${p2#0}"
    done
    if [ "${p1}" -gt "${p2}" ]; then
      return 0
    fi
    if [ "${p1}" -lt "${p2}" ]; then
      die "glibc ${actual} is too old; binstaller requires glibc ${required} or newer"
    fi
  done
  return 0
}

verify_sha256() {
  archive_file="$1"
  checksum_file="$2"

  line_count=0
  checksum_line=""
  while IFS= read -r line || [ -n "${line}" ]; do
    line_count=$((line_count + 1))
    if [ "${line_count}" -gt 1 ]; then
      die "checksum file must contain exactly one entry"
    fi
    checksum_line="${line}"
  done < "${checksum_file}"

  if [ "${line_count}" -ne 1 ]; then
    die "checksum file is empty"
  fi

  expected_hash="${checksum_line%% *}"
  remainder="${checksum_line#"${expected_hash}"}"
  if [ "${remainder}" != "  ${archive_file}" ] && [ "${remainder}" != " *${archive_file}" ]; then
    die "checksum file does not match expected archive ${archive_file}"
  fi

  case "${expected_hash}" in
    *[!0-9A-Fa-f]* | "")
      die "checksum file contains an invalid SHA-256 digest"
      ;;
    *) ;;
  esac
  if [ "${#expected_hash}" -ne 64 ]; then
    die "checksum file contains an invalid SHA-256 digest"
  fi

  expected_hash="$(printf '%s' "${expected_hash}" | tr 'ABCDEF' 'abcdef')"

  if command -v sha256sum >/dev/null 2>&1; then
    actual_line="$(sha256sum -- "${archive_file}")" || die "checksum verification failed"
  elif command -v shasum >/dev/null 2>&1; then
    actual_line="$(shasum -a 256 -- "${archive_file}")" || die "checksum verification failed"
  else
    die "neither sha256sum nor shasum is available to verify the download"
  fi

  actual_hash="${actual_line%% *}"
  actual_hash="$(printf '%s' "${actual_hash}" | tr 'ABCDEF' 'abcdef')"
  case "${actual_hash}" in
    *[!0-9a-f]* | "")
      die "checksum verification failed"
      ;;
    *) ;;
  esac
  if [ "${#actual_hash}" -ne 64 ]; then
    die "checksum verification failed"
  fi
  if [ "${actual_hash}" != "${expected_hash}" ]; then
    die "checksum verification failed"
  fi
}

# The download is unpacked from a temporary working directory that is deleted on exit, so a
# relative install directory has to be anchored to the caller's directory first.
case "${INSTALL_DIR}" in
  /*) ;;
  *) INSTALL_DIR="$(pwd)/${INSTALL_DIR}" ;;
esac

nl='
'
case "${INSTALL_DIR}" in
  *"${nl}"*) die "BINSTALLER_INSTALL_DIR must not contain newlines" ;;
  *) ;;
esac

require curl
require tar
require uname
require mktemp
require sed
require tr

os="$(uname -s)"
case "${os}" in
  Linux) os=linux ;;
  Darwin) os=macos ;;
  *) die "unsupported OS: ${os} (supported: Linux and macOS)" ;;
esac

arch="$(uname -m)"
case "${arch}" in
  x86_64 | amd64) arch=amd64 ;;
  aarch64 | arm64) arch=arm64 ;;
  *) die "unsupported architecture: ${arch}" ;;
esac

target="${os}-${arch}"

# The release binaries are GraalVM native images built on ubuntu-24.04 and
# dynamically linked, so Linux hosts need glibc 2.39 or newer.
min_glibc="2.39"

if [ "${os}" = "linux" ]; then
  glibc_version=""
  if command -v getconf >/dev/null 2>&1; then
    getconf_libc="$(getconf GNU_LIBC_VERSION 2>/dev/null || true)"
    case "${getconf_libc}" in
      "glibc "*)
        glibc_version="$(printf '%s\n' "${getconf_libc}" | sed -n 's/^glibc \([0-9][0-9.]*\).*/\1/p')"
        ;;
      *) ;;
    esac
  fi
  if [ -z "${glibc_version}" ]; then
    require ldd
    libc_output="$(ldd --version 2>&1 || true)"
    libc_line="$(printf '%s\n' "${libc_output}" | sed -n '1p')"
    case "${libc_line}" in
      *"GNU libc"* | *GLIBC*) ;;
      *) die "unsupported C library: ${libc_line:-unknown} (binstaller requires glibc ${min_glibc} or newer)" ;;
    esac
    glibc_version="$(printf '%s\n' "${libc_line}" | sed -n 's/.* \([0-9][0-9.]*\)$/\1/p')"
  fi
  case "${glibc_version}" in
    "" | .* | *. | *..* | *[!0-9.]*)
      die "could not determine the glibc version (binstaller requires glibc ${min_glibc} or newer)"
      ;;
    *) ;;
  esac
  require_min_glibc "${glibc_version}" "${min_glibc}"
fi

if [ "${VERSION}" = "latest" ]; then
  info "resolving latest release version"
  latest_url="$(curl --proto '=https' --tlsv1.2 --connect-timeout 15 --max-time 60 \
    -fsSL -o /dev/null -w '%{url_effective}' \
    "https://github.com/${REPO}/releases/latest")"
  case "${latest_url}" in
    "https://github.com/${REPO}/releases/tag/"*)
      VERSION="${latest_url#"https://github.com/${REPO}/releases/tag/"}"
      ;;
    *)
      die "failed to resolve the latest release version (unexpected redirect: ${latest_url})"
      ;;
  esac
fi

validate_version "${VERSION}"

archive="binstaller-${VERSION}-${target}.tar.gz"
base_url="https://github.com/${REPO}/releases/download/${VERSION}"

tmp_dir="$(mktemp -d)"
install_tmp=""
cleanup() {
  if [ -n "${install_tmp}" ]; then
    rm -f -- "${install_tmp}"
  fi
  rm -rf -- "${tmp_dir}"
}
trap cleanup EXIT
trap 'exit 1' INT TERM

info "downloading ${base_url}/${archive}"
curl --proto '=https' --tlsv1.2 --connect-timeout 15 --max-time 300 \
  -fsSL "${base_url}/${archive}" -o "${tmp_dir}/${archive}"
curl --proto '=https' --tlsv1.2 --connect-timeout 15 --max-time 300 \
  -fsSL "${base_url}/${archive}.sha256" -o "${tmp_dir}/${archive}.sha256"

if command -v cosign >/dev/null 2>&1; then
  info "downloading Sigstore bundle"
  curl --proto '=https' --tlsv1.2 --connect-timeout 15 --max-time 300 \
    -fsSL "${base_url}/${archive}.sigstore.json" \
    -o "${tmp_dir}/${archive}.sigstore.json"
fi

cd -- "${tmp_dir}"

info "verifying checksum"
verify_sha256 "${archive}" "${archive}.sha256"

if command -v cosign >/dev/null 2>&1; then
  info "verifying keyless release signature"
  repo_regexp="$(printf '%s\n' "${REPO}" | sed 's/\./\\./g')"
  cosign verify-blob "${archive}" \
    --bundle "${archive}.sigstore.json" \
    --certificate-identity-regexp \
      "^https://github\\.com/${repo_regexp}/\\.github/workflows/release\\.yml@refs/(tags/.+|heads/main)$" \
    --certificate-oidc-issuer 'https://token.actions.githubusercontent.com' \
    >/dev/null || die "Sigstore verification failed"
else
  info "cosign not found; skipping optional Sigstore verification"
fi

tar -xzf "${archive}"

extract_dir="binstaller-${VERSION}-${target}"
binary_path="${extract_dir}/binstaller"
if [ -L "${extract_dir}" ] || [ ! -d "${extract_dir}" ]; then
  die "extracted archive has an invalid package directory"
fi
if [ -L "${binary_path}" ] || [ ! -f "${binary_path}" ]; then
  die "extracted archive is missing a regular binstaller binary"
fi

mkdir -p -- "${INSTALL_DIR}"
install_tmp="$(mktemp "${INSTALL_DIR}/.binstaller.XXXXXX")"
cp -- "${binary_path}" "${install_tmp}"
# INSTALL_DIR is anchored to an absolute path above, so install_tmp never starts with '-'.
# BSD chmod treats '--' after the mode operand as a filename.
chmod 0755 "${install_tmp}"
mv -f -- "${install_tmp}" "${INSTALL_DIR}/binstaller"
install_tmp=""

info "installed binstaller ${VERSION} to ${INSTALL_DIR}/binstaller"

quoted_install_dir="$(quote_sh_single "${INSTALL_DIR}")"
path_line="export PATH=${quoted_install_dir}:\"\$PATH\""

# add_to_rc adds the install directory to an existing shell startup file when it is not already
# present. A missing file is left alone: creating ~/.zshrc for a bash user changes their setup.
add_to_rc() {
  rc_file="$1"
  [ -f "${rc_file}" ] || return 0
  if grep -qxF -- "${path_line}" "${rc_file}"; then
    return 0
  fi
  printf '\n# Added by the binstaller install script\n%s\n' "${path_line}" >> "${rc_file}"
  info "updated PATH in ${rc_file}"
}

if [ "${BINSTALLER_UPDATE_PATH:-0}" = "1" ]; then
  [ -n "${HOME:-}" ] || die "HOME is not set; cannot update shell rc files"
  add_to_rc "${HOME}/.bashrc"
  add_to_rc "${HOME}/.zshrc"
else
  info "PATH was not modified. Set BINSTALLER_UPDATE_PATH=1 to update existing shell rc files."
fi

info ""
info "binstaller ${VERSION} is installed. For this shell, run:"
info "  ${path_line}"
