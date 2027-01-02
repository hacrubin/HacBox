//go:build darwin && cgo

package appscan

/*
#cgo LDFLAGS: -framework Foundation -framework CoreGraphics -framework ImageIO
#include <stdlib.h>
#include <libproc.h>
char *hacbox_bundle_fields(const char *path);
void hacbox_icon_thumbnail(const char *src, const char *dst);
*/
import "C"

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/appbundle"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func appRoots() []string {
	roots := []string{"/Applications", "/System/Applications"}
	if home, err := os.UserHomeDir(); err == nil {
		roots = append(roots, filepath.Join(home, "Applications"))
	}
	return roots
}

func ScanInstalledAppPaths(_ string) ([]model.InstalledAppInfo, error) {
	return scanBundles(appRoots(), ""), nil
}

func ScanInstalledApps(dataDir string) ([]model.InstalledAppInfo, error) {
	icons := filepath.Join(dataDir, "app-icons")
	if dataDir == "" || os.MkdirAll(icons, 0700) != nil {
		icons = ""
	}
	return scanBundles(appRoots(), icons), nil
}

// Include subfolders such as Utilities but never recurse into a package or
// follow a symlink to a directory tree. A terminal .app link (notably Safari
// on a system cryptex) is indexed by its actual executable's bundle path.
func scanBundles(roots []string, icons string) []model.InstalledAppInfo {
	apps := []model.InstalledAppInfo{}
	seen := make(map[string]bool)
	var scan func(string, int)
	scan = func(dir string, depth int) {
		entries, _ := os.ReadDir(dir)
		for _, entry := range entries {
			if strings.HasPrefix(entry.Name(), ".") {
				continue
			}
			path := filepath.Join(dir, entry.Name())
			if !entry.IsDir() {
				if entry.Type()&os.ModeSymlink == 0 || !strings.EqualFold(filepath.Ext(path), ".app") {
					continue
				}
				target, err := filepath.EvalSymlinks(path)
				if err != nil || appbundle.MacBundleRoot(target) != target {
					continue
				}
				path = target
			}
			if seen[path] {
				continue
			}
			seen[path] = true
			if strings.EqualFold(filepath.Ext(path), ".app") {
				if app, ok := bundleInfo(path, icons); ok {
					apps = append(apps, app)
				}
			} else if depth > 0 && filepath.Ext(path) == "" {
				scan(path, depth-1)
			}
		}
	}
	for _, root := range roots {
		scan(root, 2)
	}
	sort.SliceStable(apps, func(i, j int) bool { return strings.ToLower(apps[i].Name) < strings.ToLower(apps[j].Name) })
	return apps
}

func bundleLeaf(name string) bool {
	return name != "." && filepath.Base(name) == name && filepath.IsLocal(name) && !strings.ContainsRune(name, 0)
}

func bundleInfo(path, icons string) (model.InstalledAppInfo, bool) {
	var app model.InstalledAppInfo
	plist := C.CString(filepath.Join(path, "Contents", "Info.plist"))
	defer C.free(unsafe.Pointer(plist))
	raw := C.hacbox_bundle_fields(plist)
	if raw == nil {
		return app, false
	}
	defer C.free(unsafe.Pointer(raw))
	var fields map[string]string
	if json.Unmarshal([]byte(C.GoString(raw)), &fields) != nil {
		return app, false
	}
	executable := fields["CFBundleExecutable"]
	if !bundleLeaf(executable) {
		return app, false
	}
	exe := filepath.Join(path, "Contents", "MacOS", executable)
	if info, err := os.Stat(exe); err != nil || !info.Mode().IsRegular() || info.Mode()&0111 == 0 {
		return app, false
	}
	name := fields["CFBundleDisplayName"]
	if name == "" {
		name = fields["CFBundleName"]
	}
	if name == "" {
		name = strings.TrimSuffix(filepath.Base(path), filepath.Ext(path))
	}
	app = model.InstalledAppInfo{ID: path, Name: name, ExecPath: exe, InstallDir: path,
		BundleID: fields["CFBundleIdentifier"], Platform: "darwin"}
	if icon := fields["CFBundleIconFile"]; icons != "" && bundleLeaf(icon) {
		if filepath.Ext(icon) == "" {
			icon += ".icns"
		}
		src := filepath.Join(path, "Contents", "Resources", icon)
		cache := iconCachePath(icons, path)
		if info, err := os.Lstat(src); err == nil && info.Mode().IsRegular() && isIconCacheStale(cache, src) {
			in, out := C.CString(src), C.CString(cache)
			defer C.free(unsafe.Pointer(in))
			defer C.free(unsafe.Pointer(out))
			C.hacbox_icon_thumbnail(in, out)
		}
		app.IconData = readCachedIconDataURI(cache)
	}
	return app, true
}

// Read executable paths directly. Do not collect command-line arguments.
func ListRunningProcesses(dataDir string) ([]model.RunningProcessInfo, error) {
	n := int(C.proc_listallpids(nil, 0))
	if n <= 0 {
		return nil, errors.New("cannot list macOS processes")
	}
	pids := make([]C.int, n+64)
	n = int(C.proc_listallpids(unsafe.Pointer(&pids[0]), C.int(len(pids)*C.sizeof_int)))
	if n < 0 {
		return nil, errors.New("cannot read macOS processes")
	}
	seen := make(map[string]bool)
	list := []model.RunningProcessInfo{}
	buf := make([]byte, C.PROC_PIDPATHINFO_MAXSIZE)
	for _, pid := range pids[:min(n, len(pids))] {
		if pid <= 0 {
			continue
		}
		size := int(C.proc_pidpath(pid, unsafe.Pointer(&buf[0]), C.uint(len(buf))))
		if size <= 0 || size > len(buf) {
			continue
		}
		path := strings.TrimRight(string(buf[:size]), "\x00")
		if !filepath.IsAbs(path) || seen[path] || strings.HasPrefix(path, "/System/Library/") || strings.HasPrefix(path, "/usr/libexec/") {
			continue
		}
		seen[path] = true
		proc := model.RunningProcessInfo{PID: uint32(pid), Name: filepath.Base(path), ExecPath: path, Dir: filepath.Dir(path)}
		if bundle := appbundle.MacBundleRoot(path); bundle != "" {
			proc.Dir = bundle
			if dataDir != "" {
				proc.IconData = readCachedIconDataURI(iconCachePath(filepath.Join(dataDir, "app-icons"), proc.Dir))
			}
		}
		list = append(list, proc)
	}
	sort.Slice(list, func(i, j int) bool { return list[i].Name < list[j].Name })
	return list, nil
}
