#!/usr/bin/env bash
set -euo pipefail

RUNE_REPO_URL="https://github.com/anomalyco/rune.git"
RUNE_REV="0e5f8f964e8aec95c4381af0bb019e2b6d19f865"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DESKTOP_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PATCH_FILE="${DESKTOP_DIR}/patches/rune-win32-vulkan.patch"
DEST_DIR="${DESKTOP_DIR}/.rune-patched"
STAMP_FILE="${DEST_DIR}/.hacbox-patch-stamp"

FORCE="0"
if [[ "${1:-}" == "--force" ]]; then
  FORCE="1"
fi

if [[ ! -f "${PATCH_FILE}" ]]; then
  echo "ERROR: Missing Rune patch file: ${PATCH_FILE}" >&2
  exit 1
fi

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print tolower($1)}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print tolower($1)}'
  else
    python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$1"
  fi
}

PATCH_HASH="$(sha256_file "${PATCH_FILE}")"
EXPECTED_STAMP="${RUNE_REV} ${PATCH_HASH}"

has_commit() {
  local repo="$1"
  [[ -d "${repo}" ]] && git -C "${repo}" cat-file -e "${RUNE_REV}^{commit}" 2>/dev/null
}

# Fast idempotent check: skip if HEAD, stamp, and applied patch all match.
if [[ "${FORCE}" != "1" && -d "${DEST_DIR}/.git" && -f "${STAMP_FILE}" ]]; then
  CURRENT_STAMP="$(tr -d '\r\n' < "${STAMP_FILE}")"
  if [[ "${CURRENT_STAMP}" == "${EXPECTED_STAMP}" ]]; then
    HEAD_REV="$(git -C "${DEST_DIR}" rev-parse HEAD 2>/dev/null || true)"
    if [[ "${HEAD_REV}" == "${RUNE_REV}" ]] && git -C "${DEST_DIR}" apply --check --reverse "${PATCH_FILE}" 2>/dev/null; then
      echo "[sync-rune-patch] Up to date (${RUNE_REV:0:8}, patch ${PATCH_HASH:0:12})."
      exit 0
    fi
  fi
fi

# Resolve optional local seed repository (RUNE_SOURCE_SEED or Cargo's local git db) to avoid re-downloading.
SEED_REPO=""
if [[ -n "${RUNE_SOURCE_SEED:-}" ]] && has_commit "${RUNE_SOURCE_SEED}"; then
  SEED_REPO="${RUNE_SOURCE_SEED}"
else
  CARGO_HOME_DIR="${CARGO_HOME:-${HOME}/.cargo}"
  if [[ -d "${CARGO_HOME_DIR}/git/db" ]]; then
    for cand in "${CARGO_HOME_DIR}"/git/db/rune-*; do
      if has_commit "${cand}"; then
        SEED_REPO="${cand}"
        break
      fi
    done
  fi
fi

if [[ ! -d "${DEST_DIR}/.git" ]]; then
  rm -rf "${DEST_DIR}"
  mkdir -p "${DEST_DIR}"
  git init -q "${DEST_DIR}"
  git -C "${DEST_DIR}" config core.autocrlf false
  git -C "${DEST_DIR}" remote add origin "${RUNE_REPO_URL}"
else
  git -C "${DEST_DIR}" config core.autocrlf false
fi

if ! has_commit "${DEST_DIR}"; then
  if [[ -n "${SEED_REPO}" ]]; then
    echo "[sync-rune-patch] Fetching ${RUNE_REV} from local seed (${SEED_REPO})..."
    git -C "${DEST_DIR}" fetch --no-tags "${SEED_REPO}" "${RUNE_REV}"
  else
    echo "[sync-rune-patch] Fetching ${RUNE_REV} from ${RUNE_REPO_URL}..."
    git -C "${DEST_DIR}" fetch --depth=1 --no-tags origin "${RUNE_REV}"
  fi
fi

echo "[sync-rune-patch] Resetting ${DEST_DIR} to ${RUNE_REV} and applying patch..."
git -C "${DEST_DIR}" checkout --force --detach "${RUNE_REV}"
git -C "${DEST_DIR}" reset --hard "${RUNE_REV}"
git -C "${DEST_DIR}" clean -fdx
git -C "${DEST_DIR}" apply --whitespace=nowarn "${PATCH_FILE}"

printf '%s\n' "${EXPECTED_STAMP}" > "${STAMP_FILE}"
echo "[sync-rune-patch] Materialized ${DEST_DIR} (${RUNE_REV:0:8} + patch ${PATCH_HASH:0:12})."
