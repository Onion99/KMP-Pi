#!/usr/bin/env sh
set -eu

REPO="${PIK_GITHUB_REPO:-Onion99/pik}"
REQUESTED_VERSION="${PIK_VERSION:-}"
REQUESTED_ARCH="${PIK_ARCH:-}"
INSTALL_DIR="${PIK_INSTALL_DIR:-$HOME/.pik/bin}"
NO_MODIFY_PATH="${PIK_NO_MODIFY_PATH:-0}"

for arg in "$@"; do
  case "$arg" in
    --version=*)
      REQUESTED_VERSION="${arg#--version=}"
      ;;
    --arch=*)
      REQUESTED_ARCH="${arg#--arch=}"
      ;;
    --dir=*)
      INSTALL_DIR="${arg#--dir=}"
      ;;
    --no-modify-path)
      NO_MODIFY_PATH=1
      ;;
    -h|--help)
      cat <<'EOF'
Download and install prebuilt native Pik CLI from GitHub Releases and configure PATH.

Usage:
  curl -fsSL https://raw.githubusercontent.com/Onion99/pik/pik/scripts/install-release.sh | sh
  sh install-release.sh [--version=v0.1.0] [--dir=~/.pik/bin] [--no-modify-path]

Environment variables:
  PIK_VERSION          Release tag or version (default: latest release)
  PIK_ARCH             Override architecture: x64 or arm64
  PIK_INSTALL_DIR      Destination bin directory (default: $HOME/.pik/bin)
  PIK_NO_MODIFY_PATH   Set to 1 to skip modifying shell profile files
  PIK_GITHUB_REPO      GitHub repository owner/name (default: Onion99/pik)
EOF
      exit 0
      ;;
    *)
      printf 'Unknown option: %s\n' "$arg" >&2
      exit 2
      ;;
  esac
done

download_file() {
  url="$1"
  out="$2"
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 3 -o "$out" "$url"
  elif command -v wget >/dev/null 2>&1; then
    wget -qO "$out" "$url"
  else
    printf 'Error: neither curl nor wget was found in PATH.\n' >&2
    exit 1
  fi
}

fetch_text() {
  url="$1"
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 3 "$url"
  elif command -v wget >/dev/null 2>&1; then
    wget -qO- "$url"
  else
    printf 'Error: neither curl nor wget was found in PATH.\n' >&2
    exit 1
  fi
}

os_raw="$(uname -s)"
case "$os_raw" in
  Linux)
    OS_LABEL="linux"
    ;;
  Darwin)
    OS_LABEL="macos"
    ;;
  *)
    printf 'Error: unsupported OS "%s". On Windows, use install-release.ps1.\n' "$os_raw" >&2
    exit 1
    ;;
esac

if [ -n "$REQUESTED_ARCH" ]; then
  ARCH_LABEL="$REQUESTED_ARCH"
else
  arch_raw="$(uname -m)"
  case "$arch_raw" in
    x86_64|amd64)
      if [ "$OS_LABEL" = "macos" ] && [ "$(sysctl -n sysctl.proc_translated 2>/dev/null || echo 0)" = "1" ]; then
        ARCH_LABEL="arm64"
      else
        ARCH_LABEL="x64"
      fi
      ;;
    arm64|aarch64)
      ARCH_LABEL="arm64"
      ;;
    *)
      printf 'Error: unsupported architecture "%s". Set PIK_ARCH=x64 or PIK_ARCH=arm64, or use the JVM portable package.\n' "$arch_raw" >&2
      exit 1
      ;;
  esac
fi

if [ -n "$REQUESTED_VERSION" ]; then
  case "$REQUESTED_VERSION" in
    v*) TAG="$REQUESTED_VERSION" ;;
    *) TAG="v$REQUESTED_VERSION" ;;
  esac
else
  api_json="$(fetch_text "https://api.github.com/repos/$REPO/releases/latest")"
  TAG="$(printf '%s' "$api_json" | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
  if [ -z "$TAG" ]; then
    printf 'Error: could not resolve latest release tag from https://github.com/%s/releases\n' "$REPO" >&2
    exit 1
  fi
fi

VERSION="${TAG#v}"
ARCHIVE="pik-${VERSION}-${OS_LABEL}-${ARCH_LABEL}.tar.gz"
BASE_URL="https://github.com/${REPO}/releases/download/${TAG}"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

printf 'Downloading %s (%s)...\n' "$ARCHIVE" "$TAG"
download_file "${BASE_URL}/${ARCHIVE}" "${TMP_DIR}/${ARCHIVE}"
download_file "${BASE_URL}/SHA256SUMS.txt" "${TMP_DIR}/SHA256SUMS.txt"

expected_sha="$(grep " ${ARCHIVE}\$" "${TMP_DIR}/SHA256SUMS.txt" | awk '{print $1}' | head -n 1 || true)"
if [ -z "$expected_sha" ]; then
  printf 'Error: checksum for %s not found in SHA256SUMS.txt\n' "$ARCHIVE" >&2
  exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
  actual_sha="$(sha256sum "${TMP_DIR}/${ARCHIVE}" | awk '{print $1}')"
elif command -v shasum >/dev/null 2>&1; then
  actual_sha="$(shasum -a 256 "${TMP_DIR}/${ARCHIVE}" | awk '{print $1}')"
else
  printf 'Error: neither sha256sum nor shasum found to verify download integrity.\n' >&2
  exit 1
fi

if [ "$actual_sha" != "$expected_sha" ]; then
  printf 'Error: SHA-256 mismatch for %s\n  expected: %s\n  actual:   %s\n' "$ARCHIVE" "$expected_sha" "$actual_sha" >&2
  exit 1
fi

tar -xzf "${TMP_DIR}/${ARCHIVE}" -C "${TMP_DIR}"
EXTRACT_DIR="${TMP_DIR}/pik-${VERSION}-${OS_LABEL}-${ARCH_LABEL}"
if [ -x "${EXTRACT_DIR}/install.sh" ]; then
  PIK_INSTALL_DIR="$INSTALL_DIR" PIK_NO_MODIFY_PATH="$NO_MODIFY_PATH" sh "${EXTRACT_DIR}/install.sh"
else
  printf 'Error: install.sh not found inside %s\n' "$ARCHIVE" >&2
  exit 1
fi
