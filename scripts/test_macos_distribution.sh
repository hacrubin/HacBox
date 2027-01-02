#!/usr/bin/env bash
# Check one native ZIP/DMG pair built from the current checkout. No installation.
set -euo pipefail

if [[ $# -ne 1 || "$1" != *-macos-arm64.zip ]]; then
  echo 'Usage: scripts/test_macos_distribution.sh desktop/dist/HacBox-vX.Y.Z-macos-arm64.zip' >&2
  exit 2
fi
if [[ "$(uname -s)-$(uname -m)" != Darwin-arm64 ]]; then
  echo 'Run the macOS distribution tests on Apple Silicon.' >&2
  exit 1
fi
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ZIP="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
DMG="${ZIP%.zip}.dmg"
cd "$ROOT"
for package in "$ZIP" "$DMG"; do
  # Check this exact file even when other versions are present.
  (cd "$(dirname "$package")" && shasum -a 256 "$(basename "$package")") | diff - "$package.sha256"
done

WORK="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/HacBox check.XXXXXXXX")"
volume="$WORK/volume"
mounted=0
cleanup() {
  if [[ "$mounted" == 1 ]]; then
    diskutil eject "$volume" || return 1
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
mkdir "$volume"
ditto -x -k "$ZIP" "$WORK/extracted"
app="$WORK/extracted/HacBox.app"
codesign --verify --deep --strict --verbose=2 "$app"
hdiutil verify -quiet "$DMG"
hdiutil attach -readonly -nobrowse -noautoopen -mountpoint "$volume" "$DMG"
mounted=1
test "$(readlink "$volume/Applications")" = /Applications
codesign --verify --deep --strict "$volume/HacBox.app"
diff -qr "$volume/HacBox.app" "$app"
diskutil eject "$volume"
mounted=0
echo 'ARM64 checksums, signatures and ZIP/DMG contents match.'

export HACBOX_TEST_MACOS_ZIP="$ZIP" HACBOX_TEST_MACOS_APP="$app" RUNE_LOGIN_ITEM=memory
(cd core-daemon && go test -mod=readonly -count=1 ./cmd/hacbox-update)
xcrun clang -arch arm64 -mmacosx-version-min=13.0 -fobjc-arc -fblocks -framework Foundation -framework Security \
  core-daemon/internal/mactun/testdata/Peer.m -o "$WORK/peer"
codesign --force --sign - --options runtime --identifier com.hacrubin.hacbox.core "$WORK/peer"
"$WORK/peer"
echo 'Local executable identity and anonymous XPC round trip passed.'

# Exercise the real host approval, helper handshake, swap and rollback without
# touching an installed .app, asking for elevation or launching the desktop.
fixture="$WORK/update fixture"
mkdir -p "$fixture"
fixture="$(cd "$fixture" && pwd -P)"
xcrun clang -arch arm64 -mmacosx-version-min=13.0 -fobjc-arc -framework Foundation -framework Security \
  core-daemon/cmd/hacbox-update/testdata/UpdateFixture.m desktop/installer/macos/update_host.m -o "$fixture/host"
make_update_fixture() {
  local target="$1/Contents" version="$2" name
  mkdir -p "$target/MacOS" "$target/Library/LaunchServices"
  cp "$app/Contents/Info.plist" "$target/Info.plist"
  plutil -replace HacBoxVersion -string "$version" "$target/Info.plist"
  cp "$fixture/host" "$target/MacOS/HacBox"
  cp "$app/Contents/MacOS/hacbox-update" "$target/MacOS/"
  for name in core cli; do
    cp "$fixture/host" "$target/MacOS/hacbox-$name"
    codesign --force --sign - --identifier "com.hacrubin.hacbox.$name" "$target/MacOS/hacbox-$name"
  done
  cp "$app/Contents/Library/LaunchServices/hacbox-tun-helper" "$target/Library/LaunchServices/"
  codesign --force --sign - "$1"
}
make_update_fixture "$fixture/HacBox.app" 1.0.0
for target in 2.0.0 3.0.0; do
  updates="$fixture/$target"
  make_update_fixture "$updates/HacBox.app" "$target"
  ditto -c -k --sequesterRsrc --keepParent "$updates/HacBox.app" "$updates/update.zip"
  digest="$(shasum -a 256 "$updates/update.zip" | awk '{print $1}')"
  host="$fixture/HacBox.app/Contents/MacOS/HacBox"
  "$host" "$updates" "$target" "$(printf '%064d' 0)" error
  "$host" "$updates" "$target" "$digest" ready
  for ((i=0; i<60; i++)); do
    if [[ -f "$updates/last-apply-result.json" ]]; then break; fi
    sleep 1
  done
  node -e '
    const r = require(process.argv[1]), ok = process.argv[2] === "2.0.0"
    if (r.targetVersion !== process.argv[2] || r.ok !== ok || r.rolledBack !== !ok) throw Error(JSON.stringify(r))
  ' "$updates/last-apply-result.json" "$target"
  test "$(plutil -extract HacBoxVersion raw "$fixture/HacBox.app/Contents/Info.plist")" = 2.0.0
done
echo 'Local update, bad digest rejection and early-exit rollback passed.'

node scripts/test_desktop_macos.mjs "$app"
node scripts/test_macos_network.mjs "$app/Contents/MacOS/hacbox-core"
(
  cd desktop
  # Give the non-isolated core a clean user-wide proxy journal.
  export CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}" RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}"
  export HOME="$WORK/home"
  mkdir "$HOME"
  # Match the workspace test feature set so Cargo reuses the same Rune build.
  cargo test --locked --workspace packaged_macos_background
  test ! -e "$HOME/Library/Application Support/HacBox/macos-proxy.json"
)
