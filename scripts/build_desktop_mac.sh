#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DESKTOP_DIR="${REPO_ROOT}/desktop"
TARGET_ARCH="${1:-$(uname -m)}"

if [[ "${TARGET_ARCH}" == "x86_64" || "${TARGET_ARCH}" == "amd64" ]]; then
  GO_ARCH="amd64"
  EB_ARCH="--x64"
else
  GO_ARCH="arm64"
  EB_ARCH="--arm64"
fi

echo "[HacBox] Building macOS desktop (${GO_ARCH})..."
cd "${DESKTOP_DIR}"
npm install --no-audit --no-fund
npm run build:icons
HACBOX_TARGET_OS=darwin HACBOX_TARGET_ARCH="${GO_ARCH}" npm run build:core
npm run typecheck
npm run build
npx electron-builder --mac ${EB_ARCH} --publish never

echo "[HacBox] Build complete. Artifacts in ${DESKTOP_DIR}/dist"
echo "[HacBox] If macOS Gatekeeper prompts on first launch, run:"
echo "  sudo xattr -rd com.apple.quarantine /Applications/HacBox.app"
