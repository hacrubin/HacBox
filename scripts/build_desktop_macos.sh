#!/usr/bin/env bash
# Build the native Apple Silicon distribution with the macOS SDK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DESKTOP="$ROOT/desktop"
PROFILE="${HACBOX_CARGO_PROFILE:-release-thin}"
OUT="${HACBOX_OUT_DIR:-$DESKTOP/dist}"
VERSION="${HACBOX_VERSION:-${HACBOX_APP_VERSION:-}}"
CORE_ONLY=0
ARCH=arm64
while [[ $# -gt 0 ]]; do
  case "$1" in
    --version) VERSION="${2:?Missing version}"; shift 2 ;;
    --core-only) CORE_ONLY=1; shift ;;
    --arch) ARCH="${2:?Missing architecture}"; shift 2 ;;
    -h|--help)
      echo "Usage: scripts/build_desktop_macos.sh [--version X.Y.Z] [--arch arm64] [--core-only]"
      echo "Build the macOS app, ZIP, DMG and checksums in desktop/dist."
      echo "Only local Apple Silicon code seals are used. No signing identity or profile is needed."
      exit 0 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done
if [[ -z "$VERSION" ]]; then
  VERSION="$(awk -F'"' '/^version = / { print $2; exit }' "$DESKTOP/Cargo.toml")"
fi
VERSION="${VERSION#v}"
if [[ ! "$VERSION" =~ ^([0-9]+\.[0-9]+\.[0-9]+)(\.[0-9]+)?(-[a-zA-Z0-9.-]+)?$ ]]; then
  echo "Invalid version: $VERSION" >&2
  exit 1
fi
SHORT_VERSION="${BASH_REMATCH[1]}"
if [[ "$ARCH" != arm64 || "$(uname -s)-$(uname -m)" != Darwin-arm64 ]]; then
  echo "HacBox for macOS requires a native Apple Silicon (arm64) build." >&2
  exit 1
fi

export MACOSX_DEPLOYMENT_TARGET=13.0 HACBOX_APP_VERSION="$VERSION"
# A release can link successfully but still require a newer macOS than
# Info.plist advertises. Check every executable, including the CGO core.
verify_target() {
  if [[ "$(lipo -archs "$1")" != arm64 ]]; then
    echo "Expected an ARM64 executable at $1." >&2
    exit 1
  fi
  if ! otool -l "$1" | awk -v target="$MACOSX_DEPLOYMENT_TARGET" '
      function version(s, parts) {
        split(s, parts, /[.]/)
        return parts[1] * 65536 + parts[2] * 256 + parts[3]
      }
      $1 == "minos" {
        print "  minimum macOS " $2
        found = 1
        if (version($2) > version(target)) incompatible = 1
      }
      END { exit (!found || incompatible) }'; then
    echo "Cannot verify support for macOS $MACOSX_DEPLOYMENT_TARGET in $1" >&2
    exit 1
  fi
}

# Keep x/net's extended HTTP/2 CONNECT support for MASQUE. With Go 1.27,
# the default transport rejects the :protocol pseudo-header before sending.
TAGS="http2legacy,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_openvpn,with_openconnect,with_tailscale"
SING_BOX_VERSION="$(awk '/github\.com\/sagernet\/sing-box / {sub(/^v/,"",$2); print $2; exit}' "$ROOT/core-daemon/go.mod")"
CORE="$DESKTOP/resources/bin/hacbox-core"
mkdir -p "$(dirname "$CORE")"
(
  cd "$ROOT/core-daemon"
  # Match the other desktop builds for MPTCP. Keep Go's default TLS policy
  # on macOS: no legacy SHA-1 signatures or disabling hybrid key exchange.
  env -u GOOS -u GOARCH HACBOX_TARGET_OS=darwin HACBOX_TARGET_ARCH=arm64 CGO_ENABLED=1 \
    go run ../scripts/with_clash_names.go go build -trimpath -tags "$TAGS" \
    -ldflags "-s -w -X runtime.godebugDefault=multipathtcp=0 -X github.com/sagernet/sing-box/constant.Version=$SING_BOX_VERSION" \
    -o "$CORE" ./cmd/hacbox-core
)
verify_target "$CORE"
if [[ "$CORE_ONLY" == 1 ]]; then
  exit 0
fi

mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/hacbox-macos.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
APP="$WORK/image/HacBox.app"
CONTENTS="$APP/Contents"
RES="$CONTENTS/Resources"
BIN="$CONTENTS/MacOS"
TUN_HELPER="$CONTENTS/Library/LaunchServices/hacbox-tun-helper"
mkdir -p "$BIN" "$RES/rulesets" "$RES/licenses" "$CONTENTS/Library/"{LaunchAgents,LaunchServices}
(
  cd "$ROOT/core-daemon"
  export GOOS=darwin GOARCH=arm64 CGO_ENABLED=1
  go build -mod=readonly -trimpath -ldflags "-s -w" -o "$TUN_HELPER" ./cmd/hacbox-tun-helper
  go build -mod=readonly -trimpath -ldflags "-s -w" -o "$BIN/hacbox-update" ./cmd/hacbox-update
)
if [[ ! -s "$DESKTOP/resources/sb-dashboard/index.html" ]]; then
  (cd "$ROOT" && node scripts/fetch_singbox_dashboard.mjs --dest desktop/resources/sb-dashboard)
fi
test -s "$DESKTOP/resources/sb-dashboard/index.html"
bash "$DESKTOP/scripts/sync-rune-patch.sh"
(
  # Cargo must see desktop/rust-toolchain.toml even when invoked from the repository root.
  cd "$DESKTOP"
  TARGET="${CARGO_TARGET_DIR:-target}"
  cargo build --locked --profile "$PROFILE" -p hacbox-desktop -p hacbox-cli
  if [[ "$PROFILE" == dev ]]; then TARGET="$TARGET/debug"; else TARGET="$TARGET/$PROFILE"; fi
  install -m 0755 "$TARGET/hacbox-desktop" "$BIN/HacBox"
  install -m 0755 "$TARGET/hacbox-cli" "$BIN/hacbox-cli"
)
install -m 0755 "$CORE" "$BIN/hacbox-core"
cp "$ROOT"/app/src/main/assets/rulesets/*.srs "$RES/rulesets/"
cp -R "$DESKTOP/resources/sb-dashboard" "$RES/"
cp "$ROOT"/{LICENSE,NOTICE} "$ROOT/app/src/main/assets/licenses/ss-plugins.txt" "$RES/licenses/"

cp "$DESKTOP/installer/macos/Info.plist" "$CONTENTS/"
cp -R "$DESKTOP/installer/macos"/*.lproj "$RES/"
cp "$DESKTOP/installer/macos/com.hacrubin.hacbox.login.plist" "$CONTENTS/Library/LaunchAgents/"
plutil -replace CFBundleShortVersionString -string "$SHORT_VERSION" "$CONTENTS/Info.plist"
plutil -replace HacBoxVersion -string "$VERSION" "$CONTENTS/Info.plist"
plutil -replace CFBundleVersion -string "${GITHUB_RUN_NUMBER:-1}" "$CONTENTS/Info.plist"
plutil -lint "$CONTENTS/Info.plist" "$CONTENTS"/Library/LaunchAgents/*.plist \
  "$DESKTOP/installer/macos/HacBox.entitlements" "$RES"/*.lproj/InfoPlist.strings

ICONSET="$WORK/HacBox.iconset"
mkdir -p "$ICONSET"
for size in 16 32 128 256 512; do
  cp "$DESKTOP/build/icons/${size}x${size}.png" "$ICONSET/icon_${size}x${size}.png"
  double=$((size * 2))
  if [[ "$double" -le 512 ]]; then
    cp "$DESKTOP/build/icons/${double}x${double}.png" "$ICONSET/icon_${size}x${size}@2x.png"
  else
    sips -z 1024 1024 "$DESKTOP/build/icon.png" --out "$ICONSET/icon_512x512@2x.png" >/dev/null
  fi
done
iconutil -c icns "$ICONSET" -o "$RES/HacBox.icns"

# One build for local use, CI and releases. Apple Silicon requires a code
# seal for native executables. "-" uses no certificate, team or timestamp.
verify_target "$BIN/HacBox"
verify_target "$BIN/hacbox-cli"
verify_target "$TUN_HELPER"
verify_target "$BIN/hacbox-update"
codesign --force --sign - --options runtime --identifier com.hacrubin.hacbox.core "$BIN/hacbox-core"
codesign --force --sign - --identifier com.hacrubin.hacbox.cli "$BIN/hacbox-cli"
codesign --force --sign - --options runtime --identifier com.hacrubin.hacbox.tun "$TUN_HELPER"
codesign --force --sign - --options runtime --identifier com.hacrubin.hacbox.update "$BIN/hacbox-update"
codesign --force --sign - --entitlements "$DESKTOP/installer/macos/HacBox.entitlements" "$APP"
codesign --verify --deep --strict --verbose=2 "$APP"

BASE="HacBox-v$VERSION-macos-$ARCH"
ditto -c -k --sequesterRsrc --keepParent "$APP" "$WORK/$BASE.zip"
ln -s /Applications "$WORK/image/Applications"
hdiutil create -quiet -volname HacBox -srcfolder "$WORK/image" -format UDZO "$WORK/$BASE.dmg"
hdiutil verify -quiet "$WORK/$BASE.dmg"
(
  cd "$WORK"
  for file in "$BASE.zip" "$BASE.dmg"; do
    shasum -a 256 "$file" > "$file.sha256"
    mv "$file" "$file.sha256" "$OUT/"
  done
)
echo "Built $OUT/$BASE.{zip,dmg} and SHA-256 sidecars."
