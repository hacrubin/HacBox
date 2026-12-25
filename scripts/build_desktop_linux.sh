#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE_DIR="${REPO_ROOT}/core-daemon"
DESKTOP_DIR="${REPO_ROOT}/desktop"
OUT_DIR="${HACBOX_OUT_DIR:-${DESKTOP_DIR}/dist}"
CARGO_PROFILE="${HACBOX_CARGO_PROFILE:-release-thin}"
SING_BOX_TAGS="with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_openvpn,with_openconnect,with_tailscale"

CORE_ONLY="0"
TARGET_ARCH="${HACBOX_TARGET_ARCH:-amd64}"
VERSION_OVERRIDE="${HACBOX_VERSION:-${HACBOX_APP_VERSION:-}}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --core-only)
      CORE_ONLY="1"
      shift
      ;;
    --version)
      if [[ $# -lt 2 || -z "$2" ]]; then
        echo "ERROR: --version requires a value (e.g. --version 0.3.0)" >&2
        exit 1
      fi
      VERSION_OVERRIDE="$2"
      shift 2
      ;;
    x86_64|amd64|x64)
      TARGET_ARCH="amd64"
      shift
      ;;
    -h|--help)
      cat <<'USAGE'
Usage: scripts/build_desktop_linux.sh [amd64|x64|x86_64] [--version X.Y.Z] [--core-only]

Builds HacBox Go core-daemon (GOOS=linux GOARCH=amd64 CGO_ENABLED=0 with full sing-box tags)
and pure-Rust Rune desktop client (`cargo build --profile release-thin -p hacbox-desktop -p hacbox-cli`),
then packages canonical Linux x64 artifacts + .sha256 sidecars:
  - HacBox-v<version>-linux-x64.tar.gz
  - HacBox-v<version>-linux-x64.deb      (when dpkg-deb is installed)
  - HacBox-v<version>-linux-x64.AppImage (when appimagetool is installed)

Environment overrides:
  HACBOX_VERSION          Release version without leading 'v' (e.g. 0.3.0 or 4-part hotfix 0.3.0.1; defaults to desktop/Cargo.toml)
  HACBOX_APP_VERSION      Alternate override for embedded display version (automatically exported to cargo build)
  HACBOX_OUT_DIR          Output directory (default: desktop/dist)
  HACBOX_CARGO_PROFILE    Cargo profile (default: release-thin)
  APPIMAGETOOL            Explicit path to appimagetool binary
  REQUIRE_ALL_FORMATS=1   Fail if dpkg-deb or appimagetool is missing (used in release CI)
  SKIP_DASHBOARD_FETCH=1  Skip auto-fetching bundled sing-box dashboard when absent
USAGE
      exit 0
      ;;
    *)
      echo "ERROR: Unsupported Linux build argument or architecture: $1 (supported: amd64/x64/x86_64, --version, --core-only)" >&2
      exit 1
      ;;
  esac
done

case "${TARGET_ARCH}" in
  x86_64|amd64|x64)
    GO_ARCH="amd64"
    ;;
  *)
    echo "ERROR: Unsupported Linux target architecture: ${TARGET_ARCH} (supported: amd64/x64/x86_64)" >&2
    exit 1
    ;;
esac

if [[ -n "${VERSION_OVERRIDE}" ]]; then
  VERSION="${VERSION_OVERRIDE#v}"
else
  VERSION="$(awk '
    /^\[workspace\.package\]/ { in_ws=1; next }
    /^\[/ { in_ws=0 }
    in_ws && /^version[[:space:]]*=/ {
      gsub(/.*=[[:space:]]*"/, "", $0)
      gsub(/".*/, "", $0)
      print $0
      exit
    }
  ' "${DESKTOP_DIR}/Cargo.toml")"
  VERSION="${VERSION:-0.3.0}"
fi

SING_BOX_VER="$(awk '/github\.com\/sagernet\/sing-box /{gsub(/^v/,"",$2); print $2; exit}' "${CORE_DIR}/go.mod")"
SING_BOX_VER="${SING_BOX_VER:-1.14.6}"
GO_LDFLAGS="-s -w -X runtime.godebugDefault=multipathtcp=0,tlssha1=1,tlsmlkem=0 -X github.com/sagernet/sing-box/constant.Version=${SING_BOX_VER}"

CORE_BIN_DIR="${DESKTOP_DIR}/resources/bin"
CORE_BIN="${CORE_BIN_DIR}/hacbox-core"
mkdir -p "${CORE_BIN_DIR}" "${OUT_DIR}"

# Prevent stale Windows binaries from leaking into Linux packages when sharing a workspace.
rm -f "${CORE_BIN_DIR}/hacbox-core.exe" \
      "${CORE_BIN_DIR}/WinDivert.dll" \
      "${CORE_BIN_DIR}/WinDivert64.sys" \
      "${CORE_BIN_DIR}/WinDivert-LICENSE.txt"

echo "[HacBox] Building core-daemon (sing-box v${SING_BOX_VER}) for linux/${GO_ARCH}..."
(
  cd "${CORE_DIR}"
  env -u GOOS -u GOARCH \
    HACBOX_TARGET_OS=linux \
    HACBOX_TARGET_ARCH="${GO_ARCH}" \
    CGO_ENABLED=0 \
    go run ../scripts/with_clash_names.go go build \
      -trimpath \
      -ldflags "${GO_LDFLAGS}" \
      -tags "${SING_BOX_TAGS}" \
      -o "${CORE_BIN}" \
      ./cmd/hacbox-core
)

if [[ ! -s "${CORE_BIN}" ]]; then
  echo "ERROR: Expected Linux core binary missing or empty at ${CORE_BIN}" >&2
  exit 1
fi
chmod 0755 "${CORE_BIN}"
if command -v file >/dev/null 2>&1; then
  file "${CORE_BIN}"
  if ! file "${CORE_BIN}" | grep -Eq 'ELF 64-bit.*x86-64'; then
    echo "ERROR: Built core binary is not a Linux x86-64 ELF executable: ${CORE_BIN}" >&2
    exit 1
  fi
fi

if [[ "${CORE_ONLY}" == "1" ]]; then
  echo "[HacBox] Core-only build complete: ${CORE_BIN}"
  exit 0
fi

# Optionally fetch bundled sing-box dashboard if absent and Node.js is available.
DASHBOARD_SRC=""
if [[ -f "${DESKTOP_DIR}/resources/sb-dashboard/index.html" ]]; then
  DASHBOARD_SRC="${DESKTOP_DIR}/resources/sb-dashboard"
elif [[ -f "${REPO_ROOT}/app/src/main/assets/sb-dashboard/index.html" ]]; then
  DASHBOARD_SRC="${REPO_ROOT}/app/src/main/assets/sb-dashboard"
elif [[ "${SKIP_DASHBOARD_FETCH:-0}" != "1" ]] && command -v node >/dev/null 2>&1; then
  echo "[HacBox] Fetching bundled sing-box dashboard..."
  node "${REPO_ROOT}/scripts/fetch_singbox_dashboard.mjs" --dest "${DESKTOP_DIR}/resources/sb-dashboard"
  if [[ -f "${DESKTOP_DIR}/resources/sb-dashboard/index.html" ]]; then
    DASHBOARD_SRC="${DESKTOP_DIR}/resources/sb-dashboard"
  fi
fi

if [[ ! -f "${DESKTOP_DIR}/build/tray-idle.png" || ! -f "${DESKTOP_DIR}/build/icons/256x256.png" ]]; then
  if command -v node >/dev/null 2>&1; then
    echo "[HacBox] Generating desktop icon assets..."
    node "${DESKTOP_DIR}/scripts/generate-icons.mjs"
  else
    echo "ERROR: Missing desktop/build icon assets and node is unavailable to run desktop/scripts/generate-icons.mjs" >&2
    exit 1
  fi
fi

bash "${DESKTOP_DIR}/scripts/sync-rune-patch.sh"

echo "[HacBox] Building pure-Rust Rune desktop (profile=${CARGO_PROFILE}, v${VERSION})..."
HACBOX_APP_VERSION="${VERSION}" \
  cargo build --manifest-path "${DESKTOP_DIR}/Cargo.toml" --profile "${CARGO_PROFILE}" -p hacbox-desktop -p hacbox-cli

CARGO_TARGET_ROOT="${CARGO_TARGET_DIR:-${DESKTOP_DIR}/target}"
CLI_BIN="${CARGO_TARGET_ROOT}/${CARGO_PROFILE}/hacbox-cli"
test -s "${CLI_BIN}"
DESKTOP_BIN="${CARGO_TARGET_ROOT}/${CARGO_PROFILE}/hacbox-desktop"
if [[ ! -s "${DESKTOP_BIN}" ]]; then
  echo "ERROR: Expected pure-Rust desktop binary missing or empty at ${DESKTOP_BIN}" >&2
  exit 1
fi
chmod 0755 "${DESKTOP_BIN}"
if command -v file >/dev/null 2>&1; then
  file "${DESKTOP_BIN}"
  if ! file "${DESKTOP_BIN}" | grep -Eq 'ELF 64-bit.*x86-64'; then
    echo "ERROR: Built desktop binary is not a Linux x86-64 ELF executable: ${DESKTOP_BIN}" >&2
    exit 1
  fi
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/hacbox-linux-pkg.XXXXXX")"
trap 'rm -rf "${WORK_DIR}"' EXIT

stage_resources() {
  local dest_resources="$1"
  mkdir -p "${dest_resources}/bin" "${dest_resources}/rulesets" "${dest_resources}/icons" "${dest_resources}/licenses"

  install -m 0755 "${CORE_BIN}" "${dest_resources}/bin/hacbox-core"

  local ruleset_src=""
  if [[ -d "${REPO_ROOT}/app/src/main/assets/rulesets" ]]; then
    ruleset_src="${REPO_ROOT}/app/src/main/assets/rulesets"
  elif [[ -d "${DESKTOP_DIR}/resources/rulesets" ]]; then
    ruleset_src="${DESKTOP_DIR}/resources/rulesets"
  fi
  if [[ -n "${ruleset_src}" ]]; then
    shopt -s nullglob
    local srs_files=("${ruleset_src}"/*.srs)
    shopt -u nullglob
    if [[ "${#srs_files[@]}" -gt 0 ]]; then
      cp -f "${srs_files[@]}" "${dest_resources}/rulesets/"
    fi
  fi

  if [[ -n "${DASHBOARD_SRC}" && -f "${DASHBOARD_SRC}/index.html" ]]; then
    mkdir -p "${dest_resources}/sb-dashboard"
    cp -a "${DASHBOARD_SRC}/." "${dest_resources}/sb-dashboard/"
  fi

  if [[ -f "${REPO_ROOT}/app/src/main/assets/licenses/ss-plugins.txt" ]]; then
    install -m 0644 "${REPO_ROOT}/app/src/main/assets/licenses/ss-plugins.txt" "${dest_resources}/licenses/ss-plugins.txt"
  fi

  if [[ -f "${DESKTOP_DIR}/build/icon.png" ]]; then
    install -m 0644 "${DESKTOP_DIR}/build/icon.png" "${dest_resources}/icons/icon.png"
  fi
  shopt -s nullglob
  for tray_png in "${DESKTOP_DIR}/build"/tray-*.png; do
    install -m 0644 "${tray_png}" "${dest_resources}/icons/$(basename "${tray_png}")"
  done
  shopt -u nullglob
}

install_hicolor_icons() {
  local icon_root="$1"
  local sizes=(16 24 32 48 64 128 256 512)
  for sz in "${sizes[@]}"; do
    local src="${DESKTOP_DIR}/build/icons/${sz}x${sz}.png"
    if [[ -f "${src}" ]]; then
      install -D -m 0644 "${src}" "${icon_root}/${sz}x${sz}/apps/hacbox.png"
    fi
  done
}

write_desktop_entry() {
  local dest="$1"
  local exec_cmd="$2"
  mkdir -p "$(dirname "${dest}")"
  cat > "${dest}" <<EOF
[Desktop Entry]
Type=Application
Version=1.0
Name=HacBox
GenericName=Proxy Client
Comment=Cross-platform sing-box proxy client
Exec=${exec_cmd}
Icon=hacbox
Terminal=false
Categories=Network;Utility;
StartupNotify=true
StartupWMClass=hacbox-desktop
EOF
  chmod 0644 "${dest}"
}

BASE_NAME="HacBox-v${VERSION}-linux-x64"
PRODUCED=()

# 1. Portable .tar.gz archive
TAR_STAGE="${WORK_DIR}/tar/${BASE_NAME}"
mkdir -p "${TAR_STAGE}"
install -m 0755 "${DESKTOP_BIN}" "${TAR_STAGE}/hacbox-desktop"
install -m 0755 "${CLI_BIN}" "${TAR_STAGE}/hacbox-cli"
stage_resources "${TAR_STAGE}/resources"
write_desktop_entry "${TAR_STAGE}/hacbox.desktop" "hacbox-desktop %U"
TAR_OUT="${OUT_DIR}/${BASE_NAME}.tar.gz"
GZIP=-9 tar -C "${WORK_DIR}/tar" -czf "${TAR_OUT}" "${BASE_NAME}"
PRODUCED+=("${BASE_NAME}.tar.gz")
echo "[HacBox] Packaged ${TAR_OUT}"

# 2. Debian .deb package
if command -v dpkg-deb >/dev/null 2>&1; then
  DEB_STAGE="${WORK_DIR}/deb"
  mkdir -p "${DEB_STAGE}/DEBIAN" "${DEB_STAGE}/usr/lib/hacbox" "${DEB_STAGE}/usr/bin"
  install -m 0755 "${DESKTOP_BIN}" "${DEB_STAGE}/usr/lib/hacbox/hacbox-desktop"
  install -m 0755 "${CLI_BIN}" "${DEB_STAGE}/usr/lib/hacbox/hacbox-cli"
  stage_resources "${DEB_STAGE}/usr/lib/hacbox/resources"
  ln -s /usr/lib/hacbox/hacbox-cli "${DEB_STAGE}/usr/bin/hacbox-cli"
  ln -s /usr/lib/hacbox/hacbox-desktop "${DEB_STAGE}/usr/bin/hacbox"
  write_desktop_entry "${DEB_STAGE}/usr/share/applications/hacbox.desktop" "/usr/lib/hacbox/hacbox-desktop %U"
  install_hicolor_icons "${DEB_STAGE}/usr/share/icons/hicolor"

  DEB_VERSION="${VERSION//-/\~}"
  INSTALLED_KB="$(du -sk "${DEB_STAGE}/usr" | awk '{print $1}')"
  cat > "${DEB_STAGE}/DEBIAN/control" <<EOF
Package: hacbox
Version: ${DEB_VERSION}
Section: net
Priority: optional
Architecture: amd64
Maintainer: hacrubin <https://github.com/hacrubin/HacBox>
Homepage: https://github.com/hacrubin/HacBox
Depends: libc6, libfontconfig1
Recommends: libwayland-client0, libxkbcommon0, libvulkan1, policykit-1 | pkexec
Installed-Size: ${INSTALLED_KB}
Description: HacBox cross-platform sing-box proxy client
 Pure-Rust GPU-native desktop proxy client built on Rune and sing-box.
EOF
  chmod 0644 "${DEB_STAGE}/DEBIAN/control"

  DEB_OUT="${OUT_DIR}/${BASE_NAME}.deb"
  if dpkg-deb --help 2>&1 | grep -q -- '--root-owner-group'; then
    dpkg-deb -Zxz -z9 --root-owner-group --build "${DEB_STAGE}" "${DEB_OUT}"
  else
    dpkg-deb -Zxz -z9 --build "${DEB_STAGE}" "${DEB_OUT}"
  fi
  PRODUCED+=("${BASE_NAME}.deb")
  echo "[HacBox] Packaged ${DEB_OUT}"
elif [[ "${REQUIRE_ALL_FORMATS:-0}" == "1" ]]; then
  echo "ERROR: dpkg-deb is required to build .deb when REQUIRE_ALL_FORMATS=1" >&2
  exit 1
else
  echo "[HacBox] Notice: dpkg-deb not found; skipping .deb package."
fi

# 3. AppImage bundle
APPIMAGETOOL_BIN="${APPIMAGETOOL:-}"
if [[ -z "${APPIMAGETOOL_BIN}" ]]; then
  APPIMAGETOOL_BIN="$(command -v appimagetool || command -v appimagetool-x86_64.AppImage || true)"
fi
if [[ -n "${APPIMAGETOOL_BIN}" && -x "${APPIMAGETOOL_BIN}" ]]; then
  APPDIR="${WORK_DIR}/HacBox.AppDir"
  mkdir -p "${APPDIR}/usr/bin"
  install -m 0755 "${DESKTOP_BIN}" "${APPDIR}/usr/bin/hacbox-desktop"
  install -m 0755 "${CLI_BIN}" "${APPDIR}/usr/bin/hacbox-cli"
  stage_resources "${APPDIR}/usr/bin/resources"
  write_desktop_entry "${APPDIR}/hacbox.desktop" "hacbox-desktop %U"
  write_desktop_entry "${APPDIR}/usr/share/applications/hacbox.desktop" "hacbox-desktop %U"
  install_hicolor_icons "${APPDIR}/usr/share/icons/hicolor"

  APP_ICON_SRC="${DESKTOP_DIR}/build/icons/256x256.png"
  if [[ ! -f "${APP_ICON_SRC}" ]]; then
    APP_ICON_SRC="${DESKTOP_DIR}/build/icon.png"
  fi
  if [[ -f "${APP_ICON_SRC}" ]]; then
    install -m 0644 "${APP_ICON_SRC}" "${APPDIR}/hacbox.png"
    ln -sf hacbox.png "${APPDIR}/.DirIcon"
  fi

  cat > "${APPDIR}/AppRun" <<'EOF'
#!/bin/sh
set -eu
HERE="$(dirname "$(readlink -f "$0")")"
if [ "${1:-}" = "--cli" ]; then
  shift
  exec "${HERE}/usr/bin/hacbox-cli" "$@"
fi
exec "${HERE}/usr/bin/hacbox-desktop" "$@"
EOF
  chmod 0755 "${APPDIR}/AppRun"

  APPIMAGE_OUT="${OUT_DIR}/${BASE_NAME}.AppImage"
  if ! APPIMAGE_EXTRACT_AND_RUN=1 ARCH=x86_64 "${APPIMAGETOOL_BIN}" --comp xz --no-appstream "${APPDIR}" "${APPIMAGE_OUT}"; then
    rm -f "${APPIMAGE_OUT}"
    APPIMAGE_EXTRACT_AND_RUN=1 ARCH=x86_64 "${APPIMAGETOOL_BIN}" --no-appstream "${APPDIR}" "${APPIMAGE_OUT}"
  fi
  chmod 0755 "${APPIMAGE_OUT}"
  PRODUCED+=("${BASE_NAME}.AppImage")
  echo "[HacBox] Packaged ${APPIMAGE_OUT}"
elif [[ "${REQUIRE_ALL_FORMATS:-0}" == "1" ]]; then
  echo "ERROR: appimagetool is required to build .AppImage when REQUIRE_ALL_FORMATS=1" >&2
  exit 1
else
  echo "[HacBox] Notice: appimagetool not found; skipping .AppImage package."
fi

# Generate per-artifact .sha256 sidecars and combined SHA256SUMS-linux.txt
(
  cd "${OUT_DIR}"
  : > SHA256SUMS-linux.txt
  for f in "${PRODUCED[@]}"; do
    if command -v sha256sum >/dev/null 2>&1; then
      sha256sum "${f}" > "${f}.sha256"
    else
      shasum -a 256 "${f}" > "${f}.sha256"
    fi
    cat "${f}.sha256" >> SHA256SUMS-linux.txt
  done
  echo "[HacBox] Generated Linux checksums:"
  cat SHA256SUMS-linux.txt
)

echo "[HacBox] Build complete. Artifacts in ${OUT_DIR}"
echo "[HacBox] Quick start:"
echo "  AppImage:      chmod +x ${BASE_NAME}.AppImage && ./${BASE_NAME}.AppImage"
echo "  Debian/Ubuntu: sudo apt install ./${BASE_NAME}.deb"
echo "  Portable:      tar -xzf ${BASE_NAME}.tar.gz && ./${BASE_NAME}/hacbox-desktop"
