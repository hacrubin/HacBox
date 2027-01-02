package mactun

import (
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

const (
	// Reuse the original job for explicit upgrades from the TUN-only service.
	label           = "com.hacrubin.hacbox.tun"
	installedHelper = "/Library/PrivilegedHelperTools/" + label
	installedJob    = "/Library/LaunchDaemons/" + label + ".plist"
)

// The privileged script is part of the running core, not read from the app,
// a configuration file, or a caller-provided path at authorization time.
//
//go:embed install.sh
var serviceScript string

// Pass the script and its positional arguments as data, including paths with
// spaces and quotes. Never interpolate values into AppleScript or shell code.
const authorizeScript = `on run argv
    set cmd to "/bin/sh -c"
    repeat with arg in argv
        set cmd to cmd & " " & quoted form of (contents of arg)
    end repeat
    set removing to (item 3 of argv is "remove")
    if (user locale of (system info)) starts with "zh" then
        set reason to "允许 HacBox 安装网络后台服务，管理 TUN 和指向本机的系统代理。"
        if removing then set reason to "允许 HacBox 移除网络后台服务。"
    else
        set reason to "Allow HacBox to install its network service to manage TUN and the local system proxy."
        if removing then set reason to "Allow HacBox to remove its network service."
    end if
    do shell script cmd with prompt reason with administrator privileges
end run`

func serviceArgs(install bool, exe, coreHash string, uid int) ([]string, error) {
	contents := filepath.Dir(filepath.Dir(exe))
	if uid <= 0 || uint64(uid) >= 0xffffffff ||
		!filepath.IsAbs(exe) || filepath.Clean(exe) != exe ||
		filepath.Base(contents) != "Contents" || filepath.Ext(filepath.Dir(contents)) != ".app" ||
		filepath.Join(contents, "MacOS", "hacbox-core") != exe {
		return nil, errors.New("the network service requires the bundled, non-root HacBox core")
	}
	hash, err := hex.DecodeString(coreHash)
	if err != nil || len(hash) != 20 || coreHash != strings.ToLower(coreHash) {
		return nil, errors.New("cannot identify the running HacBox core")
	}
	args := []string{"-e", authorizeScript, serviceScript, "HacBox-Network"}
	if !install {
		return append(args, "remove"), nil
	}
	source := filepath.Join(contents, "Library", "LaunchServices", "hacbox-tun-helper")
	info, err := os.Lstat(source)
	const limit = 64 << 20
	if err != nil || !info.Mode().IsRegular() || info.Mode()&0111 == 0 || info.Size() == 0 || info.Size() > limit {
		return nil, errors.New("missing or invalid HacBox network helper")
	}
	f, err := os.Open(source)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	opened, err := f.Stat()
	if err != nil || !os.SameFile(info, opened) {
		return nil, errors.New("HacBox network helper changed before authorization")
	}
	digest := sha256.New()
	n, err := io.Copy(digest, io.LimitReader(f, limit+1))
	if err != nil || n != info.Size() {
		return nil, errors.New("could not read the complete network helper")
	}
	return append(args, "install", source, fmt.Sprintf("%x", digest.Sum(nil)), strconv.Itoa(uid), coreHash), nil
}
