//go:build linux

package appscan

import (
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

const maxIconFileBytes = 512 * 1024

var sharedLinuxBinDirs = map[string]bool{
	"/bin":            true,
	"/sbin":           true,
	"/usr/bin":        true,
	"/usr/sbin":       true,
	"/usr/local/bin":  true,
	"/usr/local/sbin": true,
	"/snap/bin":       true,
}

// sharedExcludedBinaries lists generic interpreters, shells, and wrapper launchers
// that must never be exposed as a standalone per-app match target because matching
// them would hijack unrelated system tools or scripts.
var sharedExcludedBinaries = map[string]bool{
	"env":              true,
	"sh":               true,
	"bash":             true,
	"dash":             true,
	"zsh":              true,
	"fish":             true,
	"csh":              true,
	"tcsh":             true,
	"ksh":              true,
	"flatpak":          true,
	"snap":             true,
	"python":           true,
	"python2":          true,
	"python3":          true,
	"node":             true,
	"nodejs":           true,
	"bun":              true,
	"deno":             true,
	"perl":             true,
	"ruby":             true,
	"php":              true,
	"java":             true,
	"javaw":            true,
	"xdg-open":         true,
	"gio":              true,
	"pkexec":           true,
	"sudo":             true,
	"su":               true,
	"gksudo":           true,
	"kdesudo":          true,
	"dbus-launch":      true,
	"dbus-run-session": true,
	"setsid":           true,
	"nohup":            true,
	"nice":             true,
	"ionice":           true,
	"taskset":          true,
	"firejail":         true,
	"bwrap":            true,
	"steam-runtime":    true,
	"gamemoderun":      true,
	"mangohud":         true,
	"prime-run":        true,
}

func isExcludedSharedBinary(baseName string) bool {
	low := strings.ToLower(strings.TrimSpace(baseName))
	if low == "" {
		return true
	}
	if sharedExcludedBinaries[low] {
		return true
	}
	// Versioned python binaries (python3.11, python3.12, etc.)
	if strings.HasPrefix(low, "python3.") || strings.HasPrefix(low, "python2.") {
		return true
	}
	return false
}

func isSharedLinuxDir(dir, userHome string) bool {
	clean := filepath.Clean(strings.TrimSpace(dir))
	if clean == "" || clean == "." || clean == "/" {
		return true
	}
	if sharedLinuxBinDirs[clean] {
		return true
	}
	if userHome != "" {
		uh := filepath.Clean(userHome)
		if clean == uh ||
			clean == filepath.Join(uh, ".local") ||
			clean == filepath.Join(uh, ".local", "bin") ||
			clean == filepath.Join(uh, ".local", "share") {
			return true
		}
	}
	return false
}

func resolveLinuxUserHome(dataDir string) string {
	clean := filepath.Clean(strings.TrimSpace(dataDir))
	if clean != "" && clean != "." {
		if idx := strings.Index(clean, "/.config/"); idx > 0 {
			cand := clean[:idx]
			if st, err := os.Stat(cand); err == nil && st.IsDir() {
				return cand
			}
		}
		if filepath.Base(clean) == ".hacbox" {
			cand := filepath.Dir(clean)
			if st, err := os.Stat(cand); err == nil && st.IsDir() {
				return cand
			}
		}
	}
	if uid, _, ok := userfile.ResolveTargetOwner(dataDir); ok && uid > 0 {
		if usr, err := user.LookupId(strconv.Itoa(uid)); err == nil && usr.HomeDir != "" {
			return usr.HomeDir
		}
	}
	home, _ := os.UserHomeDir()
	return home
}

func defaultDesktopEntryDirs(userHome string) []string {
	candidates := []string{
		"/usr/share/applications",
		"/usr/local/share/applications",
		"/var/lib/flatpak/exports/share/applications",
		"/var/lib/snapd/desktop/applications",
	}
	if userHome != "" {
		candidates = append(candidates,
			filepath.Join(userHome, ".local", "share", "applications"),
			filepath.Join(userHome, ".local", "share", "flatpak", "exports", "share", "applications"),
		)
	}
	if xdgDirs := strings.TrimSpace(os.Getenv("XDG_DATA_DIRS")); xdgDirs != "" {
		for _, dir := range strings.Split(xdgDirs, ":") {
			if d := strings.TrimSpace(dir); d != "" {
				candidates = append(candidates, filepath.Join(d, "applications"))
			}
		}
	}
	seen := make(map[string]bool, len(candidates))
	out := make([]string, 0, len(candidates))
	for _, c := range candidates {
		clean := filepath.Clean(c)
		if !seen[clean] {
			seen[clean] = true
			out = append(out, clean)
		}
	}
	return out
}

func ScanInstalledAppPaths(dataDir string) ([]model.InstalledAppInfo, error) {
	userHome := resolveLinuxUserHome(dataDir)
	return scanDesktopDirs(defaultDesktopEntryDirs(userHome), userHome, "", false), nil
}

func ScanInstalledApps(dataDir string) ([]model.InstalledAppInfo, error) {
	userHome := resolveLinuxUserHome(dataDir)
	iconDir := ""
	if strings.TrimSpace(dataDir) != "" {
		iconDir = filepath.Join(dataDir, "app-icons")
	}
	return scanDesktopDirs(defaultDesktopEntryDirs(userHome), userHome, iconDir, true), nil
}

type desktopEntry struct {
	FilePath  string
	DesktopID string
	Name      string
	Exec      string
	TryExec   string
	Icon      string
	FlatpakID string
	NoDisplay bool
	Hidden    bool
	Type      string
}

func parseDesktopFile(path string) (*desktopEntry, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	ent := &desktopEntry{
		FilePath:  path,
		DesktopID: filepath.Base(path),
	}
	inMainSection := false
	for _, line := range strings.Split(string(raw), "\n") {
		trim := strings.TrimSpace(line)
		if trim == "" || strings.HasPrefix(trim, "#") {
			continue
		}
		if strings.HasPrefix(trim, "[") && strings.HasSuffix(trim, "]") {
			if inMainSection {
				break
			}
			inMainSection = trim == "[Desktop Entry]"
			continue
		}
		if !inMainSection {
			continue
		}
		k, v, ok := strings.Cut(trim, "=")
		if !ok {
			continue
		}
		key := strings.TrimSpace(k)
		val := strings.TrimSpace(v)
		switch key {
		case "Type":
			ent.Type = val
		case "Name":
			if ent.Name == "" {
				ent.Name = val
			}
		case "Exec":
			ent.Exec = val
		case "TryExec":
			ent.TryExec = val
		case "Icon":
			ent.Icon = val
		case "X-Flatpak":
			ent.FlatpakID = val
		case "NoDisplay":
			ent.NoDisplay = strings.EqualFold(val, "true")
		case "Hidden":
			ent.Hidden = strings.EqualFold(val, "true")
		}
	}
	return ent, nil
}

// tokenizeDesktopExec splits a FreeDesktop Exec= value into argv tokens,
// honoring single/double quotes and backslash escapes.
func tokenizeDesktopExec(raw string) []string {
	var tokens []string
	var cur strings.Builder
	var quote byte
	escaped := false
	hasToken := false

	flush := func() {
		if hasToken {
			tokens = append(tokens, cur.String())
			cur.Reset()
			hasToken = false
		}
	}

	for i := 0; i < len(raw); i++ {
		ch := raw[i]
		if escaped {
			cur.WriteByte(ch)
			hasToken = true
			escaped = false
			continue
		}
		if quote != 0 {
			if ch == '\\' && quote == '"' {
				escaped = true
				continue
			}
			if ch == quote {
				quote = 0
				continue
			}
			cur.WriteByte(ch)
			hasToken = true
			continue
		}
		switch ch {
		case '\\':
			escaped = true
			hasToken = true
		case '"', '\'':
			quote = ch
			hasToken = true
		case ' ', '\t', '\r', '\n':
			flush()
		default:
			cur.WriteByte(ch)
			hasToken = true
		}
	}
	flush()
	return tokens
}

func isDesktopFieldCode(tok string) bool {
	if len(tok) != 2 || tok[0] != '%' {
		return false
	}
	switch tok[1] {
	case 'f', 'F', 'u', 'U', 'd', 'D', 'n', 'N', 'i', 'c', 'k', 'v', 'm':
		return true
	}
	return false
}

func resolveDesktopTarget(ent *desktopEntry, userHome string, lookPath func(string) (string, error)) (execPath, installDir, bundleID string, ok bool) {
	if ent == nil {
		return "", "", "", false
	}
	bundleID = strings.TrimSpace(ent.FlatpakID)
	if bundleID == "" {
		bundleID = strings.TrimSuffix(ent.DesktopID, ".desktop")
	}
	if lookPath == nil {
		lookPath = exec.LookPath
	}

	rawTokens := tokenizeDesktopExec(ent.Exec)
	tokens := make([]string, 0, len(rawTokens))
	for _, t := range rawTokens {
		if t == "" || isDesktopFieldCode(t) {
			continue
		}
		tokens = append(tokens, t)
	}
	if len(tokens) == 0 && strings.TrimSpace(ent.TryExec) != "" {
		tokens = []string{strings.TrimSpace(ent.TryExec)}
	}
	if len(tokens) == 0 {
		return "", "", bundleID, false
	}

	// Unwrap leading wrappers: env KEY=VAL ..., dbus-launch, sh -c "...", etc.
	for depth := 0; depth < 5 && len(tokens) > 0; depth++ {
		headBase := strings.ToLower(filepath.Base(tokens[0]))
		switch headBase {
		case "env":
			i := 1
			for i < len(tokens) {
				if strings.HasPrefix(tokens[i], "-") || strings.Contains(tokens[i], "=") {
					i++
					continue
				}
				break
			}
			tokens = tokens[i:]
		case "dbus-launch", "dbus-run-session", "setsid", "nohup", "gamemoderun", "mangohud", "prime-run":
			i := 1
			for i < len(tokens) && strings.HasPrefix(tokens[i], "-") {
				i++
			}
			tokens = tokens[i:]
		case "sh", "bash", "dash", "zsh":
			// Only unwrap simple `sh -c "<cmd>"` forms.
			if len(tokens) >= 3 && (tokens[1] == "-c" || tokens[1] == "-lc") {
				inner := tokenizeDesktopExec(tokens[2])
				if len(inner) > 0 {
					tokens = inner
					continue
				}
			}
			return "", "", bundleID, false
		case "flatpak":
			appID := extractFlatpakAppID(tokens[1:])
			if appID == "" {
				appID = strings.TrimSpace(ent.FlatpakID)
			}
			if appID == "" {
				return "", "", bundleID, false
			}
			bundleID = appID
			fpDir := resolveFlatpakAppDir(appID, userHome)
			if fpDir == "" {
				return "", "", bundleID, false
			}
			return fpDir, fpDir, bundleID, true
		case "snap":
			snapName := extractSnapName(tokens[1:])
			if snapName == "" {
				return "", "", bundleID, false
			}
			snapDir := filepath.Join("/snap", snapName, "current")
			if st, err := os.Stat(snapDir); err == nil && st.IsDir() {
				return snapDir, snapDir, snapName, true
			}
			return "", "", bundleID, false
		default:
			depth = 5
		}
	}

	if len(tokens) == 0 {
		return "", "", bundleID, false
	}
	candidate := tokens[0]
	if !filepath.IsAbs(candidate) {
		resolved, err := lookPath(candidate)
		if err != nil || resolved == "" {
			return "", "", bundleID, false
		}
		candidate = resolved
	}
	candidate = filepath.Clean(candidate)

	// Guard against generic shared interpreters/shells/launchers both before and after symlink resolution.
	if isExcludedSharedBinary(filepath.Base(candidate)) {
		return "", "", bundleID, false
	}
	resolved := candidate
	if realPath, err := filepath.EvalSymlinks(candidate); err == nil && realPath != "" {
		if isExcludedSharedBinary(filepath.Base(realPath)) {
			// Wrapper script or symlink directly to python/node/sh/snap/flatpak:
			// reject generic interpreter targets so per-app matching never hijacks all scripts.
			return "", "", bundleID, false
		}
		resolved = realPath
	}
	if _, err := os.Stat(resolved); err != nil {
		return "", "", bundleID, false
	}

	dir := filepath.Dir(resolved)
	if isSharedLinuxDir(dir, userHome) {
		// Never populate InstallDir with /usr/bin or ~/.local/bin so dir_prefix
		// cannot accidentally match every OS utility.
		installDir = ""
	} else {
		installDir = dir
	}
	return resolved, installDir, bundleID, true
}

func extractFlatpakAppID(args []string) string {
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "run" {
			continue
		}
		if strings.HasPrefix(arg, "--") {
			if !strings.Contains(arg, "=") && i+1 < len(args) && (arg == "--branch" || arg == "--arch" || arg == "--command" || arg == "--file-forwarding") {
				if arg != "--file-forwarding" {
					i++
				}
			}
			continue
		}
		if strings.HasPrefix(arg, "-") {
			continue
		}
		if strings.Count(arg, ".") >= 2 {
			return arg
		}
	}
	return ""
}

func extractSnapName(args []string) string {
	for _, arg := range args {
		if arg == "run" || strings.HasPrefix(arg, "-") {
			continue
		}
		return strings.TrimSpace(arg)
	}
	return ""
}

func resolveFlatpakAppDir(appID, userHome string) string {
	candidates := []string{
		filepath.Join("/var/lib/flatpak/app", appID, "current", "active", "files"),
	}
	if userHome != "" {
		candidates = append([]string{
			filepath.Join(userHome, ".local", "share", "flatpak", "app", appID, "current", "active", "files"),
		}, candidates...)
	}
	for _, c := range candidates {
		if st, err := os.Stat(c); err == nil && st.IsDir() {
			return c
		}
	}
	return ""
}

func scanDesktopDirs(dirs []string, userHome, iconDir string, withIcons bool) []model.InstalledAppInfo {
	if withIcons && iconDir != "" {
		_ = os.MkdirAll(iconDir, 0o755)
	}
	byKey := make(map[string]model.InstalledAppInfo)
	for _, root := range dirs {
		entries, err := os.ReadDir(root)
		if err != nil {
			continue
		}
		for _, de := range entries {
			if de.IsDir() || !strings.HasSuffix(de.Name(), ".desktop") {
				continue
			}
			ent, err := parseDesktopFile(filepath.Join(root, de.Name()))
			if err != nil || ent.Hidden || ent.NoDisplay {
				continue
			}
			if ent.Type != "" && !strings.EqualFold(ent.Type, "Application") {
				continue
			}
			execPath, installDir, bundleID, ok := resolveDesktopTarget(ent, userHome, exec.LookPath)
			if !ok {
				continue
			}
			name := strings.TrimSpace(ent.Name)
			if name == "" {
				name = filepath.Base(execPath)
			}
			key := execPath
			if _, exists := byKey[key]; exists {
				continue
			}
			iconData := ""
			if withIcons && iconDir != "" && ent.Icon != "" {
				iconData = loadLinuxIconDataURI(ent.Icon, execPath, userHome, iconDir)
			}
			byKey[key] = model.InstalledAppInfo{
				ID:         execPath,
				Name:       name,
				ExecPath:   execPath,
				InstallDir: installDir,
				BundleID:   bundleID,
				IconData:   iconData,
				Platform:   "linux",
			}
		}
	}
	apps := make([]model.InstalledAppInfo, 0, len(byKey))
	for _, app := range byKey {
		apps = append(apps, app)
	}
	sort.Slice(apps, func(i, j int) bool {
		return strings.ToLower(apps[i].Name) < strings.ToLower(apps[j].Name)
	})
	return apps
}

func resolveLinuxIconPNG(iconName, userHome string) string {
	name := strings.TrimSpace(iconName)
	if name == "" {
		return ""
	}
	if filepath.IsAbs(name) {
		if strings.HasSuffix(strings.ToLower(name), ".png") {
			if st, err := os.Stat(name); err == nil && !st.IsDir() && st.Size() > 0 && st.Size() <= maxIconFileBytes {
				return name
			}
		}
		return ""
	}
	fileName := name
	if !strings.HasSuffix(strings.ToLower(fileName), ".png") {
		fileName += ".png"
	}
	iconRoots := []string{}
	if userHome != "" {
		iconRoots = append(iconRoots,
			filepath.Join(userHome, ".local", "share", "icons"),
			filepath.Join(userHome, ".local", "share", "flatpak", "exports", "share", "icons"),
		)
	}
	iconRoots = append(iconRoots,
		"/usr/share/icons",
		"/usr/local/share/icons",
		"/var/lib/flatpak/exports/share/icons",
	)
	sizes := []string{"64x64", "48x48", "128x128", "256x256", "32x32"}
	for _, root := range iconRoots {
		for _, sz := range sizes {
			cand := filepath.Join(root, "hicolor", sz, "apps", fileName)
			if st, err := os.Stat(cand); err == nil && !st.IsDir() && st.Size() > 0 && st.Size() <= maxIconFileBytes {
				return cand
			}
		}
	}
	pixmap := filepath.Join("/usr/share/pixmaps", fileName)
	if st, err := os.Stat(pixmap); err == nil && !st.IsDir() && st.Size() > 0 && st.Size() <= maxIconFileBytes {
		return pixmap
	}
	return ""
}

func loadLinuxIconDataURI(iconName, cacheKey, userHome, iconDir string) string {
	cacheFile := iconCachePath(iconDir, cacheKey)
	src := resolveLinuxIconPNG(iconName, userHome)
	if src != "" && isIconCacheStale(cacheFile, src) {
		if raw, err := os.ReadFile(src); err == nil && len(raw) > 0 && len(raw) <= maxIconFileBytes {
			_ = userfile.Replace(cacheFile, raw)
		}
	}
	return readCachedIconDataURI(cacheFile)
}

func isIgnoredLinuxProcessPath(execPath string) bool {
	if execPath == "" {
		return true
	}
	for _, prefix := range []string{
		"/usr/lib/systemd/",
		"/lib/systemd/",
		"/sbin/",
		"/usr/sbin/",
		"/usr/libexec/",
	} {
		if strings.HasPrefix(execPath, prefix) {
			return true
		}
	}
	return false
}

func ListRunningProcesses(dataDir string) ([]model.RunningProcessInfo, error) {
	iconDir := ""
	if strings.TrimSpace(dataDir) != "" {
		iconDir = filepath.Join(dataDir, "app-icons")
	}
	return scanProcRunningProcesses("/proc", iconDir)
}

func scanProcRunningProcesses(procRoot, iconDir string) ([]model.RunningProcessInfo, error) {
	entries, err := os.ReadDir(procRoot)
	if err != nil {
		return nil, err
	}
	seen := make(map[string]bool)
	var list []model.RunningProcessInfo

	for _, ent := range entries {
		if !ent.IsDir() {
			continue
		}
		pid64, err := strconv.ParseUint(ent.Name(), 10, 32)
		if err != nil || pid64 == 0 {
			continue
		}
		exePath, err := os.Readlink(filepath.Join(procRoot, ent.Name(), "exe"))
		if err != nil {
			continue
		}
		exePath = strings.TrimSuffix(strings.TrimSpace(exePath), " (deleted)")
		if exePath == "" || isIgnoredLinuxProcessPath(exePath) {
			continue
		}
		if seen[exePath] {
			continue
		}
		seen[exePath] = true
		iconData := ""
		if iconDir != "" {
			iconData = readCachedIconDataURI(iconCachePath(iconDir, exePath))
		}
		list = append(list, model.RunningProcessInfo{
			PID:      uint32(pid64),
			Name:     filepath.Base(exePath),
			ExecPath: exePath,
			Dir:      filepath.Dir(exePath),
			IconData: iconData,
		})
	}

	sort.Slice(list, func(i, j int) bool {
		return strings.ToLower(list[i].Name) < strings.ToLower(list[j].Name)
	})
	return list, nil
}
