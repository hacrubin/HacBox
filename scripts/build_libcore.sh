#!/usr/bin/env bash
set -euo pipefail

TARGET="${1:-android/arm64}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
LIBCORE_DIR="${REPO_ROOT}/libcore"
OUT_DIR="${REPO_ROOT}/app/libs"
OUT_AAR="${OUT_DIR}/libcore.aar"

: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-}}"
if [[ -z "${ANDROID_HOME}" ]]; then
  echo "ERROR: ANDROID_HOME or ANDROID_SDK_ROOT must be set." >&2
  exit 1
fi
export ANDROID_HOME
export ANDROID_SDK_ROOT="${ANDROID_HOME}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  NDK_DIR="$(find "${ANDROID_HOME}/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -n 1 || true)"
  if [[ -z "${NDK_DIR}" ]]; then
    echo "ERROR: Android NDK not found under ${ANDROID_HOME}/ndk" >&2
    exit 1
  fi
  export ANDROID_NDK_HOME="${NDK_DIR}"
fi

GOPATH_BIN="$(go env GOPATH)/bin"
export PATH="${GOPATH_BIN}:${ANDROID_HOME}/platform-tools:${PATH}"

if ! command -v gomobile >/dev/null 2>&1 || ! command -v gobind >/dev/null 2>&1; then
  echo "Installing sagernet/gomobile v0.1.12..."
  go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.12
  go install github.com/sagernet/gomobile/cmd/gobind@v0.1.12
fi

mkdir -p "${OUT_DIR}"

SING_BOX_VER="${SING_BOX_VERSION:-$(awk '/github.com\/sagernet\/sing-box /{gsub(/^v/,"",$2); print $2; exit}' "${LIBCORE_DIR}/go.mod")}"
SING_BOX_VER="${SING_BOX_VER:-1.14.6}"

TAGS="with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_openvpn,with_openconnect,with_tailscale,badlinkname,tfogo_checklinkname0"
LDFLAGS="-X github.com/sagernet/sing-box/constant.Version=${SING_BOX_VER} -X runtime.godebugDefault=multipathtcp=0,tlssha1=1,tlsmlkem=0 -checklinkname=0 -s -w -buildid="

# Android 15+/17 16 KB ELF LOAD segment alignment
export CGO_LDFLAGS="-Wl,-z,max-page-size=16384"

echo "Building HacBox libcore (sing-box v${SING_BOX_VER}, 16KB ELF aligned)..."
echo "  Target: ${TARGET}"
echo "  NDK:    ${ANDROID_NDK_HOME}"
echo "  Output: ${OUT_AAR}"

pushd "${LIBCORE_DIR}" >/dev/null
if [[ "${SKIP_GO_MOD_TIDY:-0}" != "1" ]]; then
  go mod tidy
fi
go run ../scripts/with_clash_names.go gomobile bind \
  -v \
  -androidapi 26 \
  -target "${TARGET}" \
  -javapkg "com.hacrubin.hacbox" \
  -libname "hacboxcore" \
  -trimpath \
  -buildvcs=false \
  -ldflags "${LDFLAGS}" \
  -tags "${TAGS}" \
  -o "${OUT_AAR}" \
  .
popd >/dev/null

echo "Built ${OUT_AAR} ($(du -h "${OUT_AAR}" | cut -f1))"

# Verify 16 KB (0x4000) ELF LOAD segment alignment on arm64-v8a
READELF="$(find "${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt" -name llvm-readelf -type f 2>/dev/null | head -n 1 || true)"
if [[ -n "${READELF}" ]]; then
  TMP_SO_DIR="$(mktemp -d)"
  trap 'rm -rf "${TMP_SO_DIR}"' EXIT
  if unzip -q -j "${OUT_AAR}" "jni/arm64-v8a/libhacboxcore.so" -d "${TMP_SO_DIR}" 2>/dev/null; then
    echo "Verifying 16 KB ELF LOAD alignment on libhacboxcore.so..."
    "${READELF}" -l "${TMP_SO_DIR}/libhacboxcore.so" | grep -E "Type|LOAD"
    if "${READELF}" -l "${TMP_SO_DIR}/libhacboxcore.so" | grep "LOAD" | grep -vq "0x4000"; then
      echo "ERROR: libhacboxcore.so has non-16KB LOAD alignment!" >&2
      exit 1
    fi
    echo "PASS: All LOAD segments aligned to 0x4000 (16 KB)."
  fi
fi
