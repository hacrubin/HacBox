package appbundle

import (
	"os"
	"os/exec"
	"os/user"
	"path"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

type bundleSpec struct {
	ID               string
	Name             string
	Category         string // ai_ide | dev_tools | chat_media | browser | gaming
	WinProcesses     []string
	WinDirKeywords   []string // matched against installed app paths / names
	WinRelHomeDirs   []string // relative to resolved user home (e.g. ".gemini/antigravity", "AppData/Local/Programs/Antigravity")
	LinuxProcesses   []string
	LinuxDesktopIDs  []string
	LinuxDirKeywords []string
	LinuxRelHomeDirs []string
	CLIProbeNames    []string
	SupportsSync     bool
}

var catalog = []bundleSpec{
	// AI & IDE
	{
		ID:             "antigravity",
		Name:           "Antigravity",
		Category:       "ai_ide",
		WinProcesses:   []string{"Antigravity.exe", "language_server.exe", "language_server_windows_x64.exe", "language_server_windows_arm64.exe", "agy.exe", "antigravity-cli.exe"},
		WinDirKeywords: []string{`\antigravity\`},
		WinRelHomeDirs: []string{
			`AppData\Local\Programs\Antigravity`,
			`.antigravity`,
			`.gemini\antigravity`,
		},
		LinuxProcesses:   []string{"antigravity", "language_server", "language_server_linux_x64", "language_server_linux_arm64", "agy", "antigravity-cli"},
		LinuxDesktopIDs:  []string{"antigravity"},
		LinuxDirKeywords: []string{`/antigravity/`},
		LinuxRelHomeDirs: []string{".antigravity", ".gemini/antigravity"},
	},
	{
		ID:               "cursor",
		Name:             "Cursor",
		Category:         "ai_ide",
		WinProcesses:     []string{"Cursor.exe", "cursor-tunnel.exe"},
		WinDirKeywords:   []string{`\cursor\`},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\cursor`},
		LinuxProcesses:   []string{"cursor", "cursor-tunnel"},
		LinuxDesktopIDs:  []string{"cursor"},
		LinuxDirKeywords: []string{"/cursor/"},
		LinuxRelHomeDirs: []string{".cursor"},
	},
	{
		ID:               "vscode",
		Name:             "VS Code",
		Category:         "ai_ide",
		WinProcesses:     []string{"Code.exe", "code-tunnel.exe", "cloudcode_cli.exe"},
		WinDirKeywords:   []string{`\microsoft vs code\`, `\microsoft vs code insiders\`, `\cloud-code\`},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\Microsoft VS Code`, `AppData\Local\cloud-code`},
		LinuxProcesses:   []string{"code", "code-insiders", "code-tunnel", "cloudcode_cli"},
		LinuxDesktopIDs:  []string{"code", "code-insiders", "com.visualstudio.code"},
		LinuxDirKeywords: []string{"/usr/share/code", "/vscode", "visual studio code"},
		LinuxRelHomeDirs: []string{".vscode", ".vscode-server"},
	},
	{
		ID:               "windsurf",
		Name:             "Windsurf",
		Category:         "ai_ide",
		WinProcesses:     []string{"Windsurf.exe"},
		WinDirKeywords:   []string{`\windsurf\`},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\Windsurf`, `.codeium`},
		LinuxProcesses:   []string{"windsurf"},
		LinuxDesktopIDs:  []string{"windsurf"},
		LinuxDirKeywords: []string{`/windsurf/`},
		LinuxRelHomeDirs: []string{".codeium", ".windsurf"},
	},
	{
		ID:               "trae",
		Name:             "Trae",
		Category:         "ai_ide",
		WinProcesses:     []string{"Trae.exe"},
		WinDirKeywords:   []string{`\trae\`},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\Trae`},
		LinuxProcesses:   []string{"trae"},
		LinuxDesktopIDs:  []string{"trae"},
		LinuxDirKeywords: []string{"/trae/"},
	},
	{
		ID:               "codex_claude",
		Name:             "Codex / Claude / Gemini CLI",
		Category:         "ai_ide",
		WinProcesses:     []string{"codex.exe", "claude.exe", "gemini.exe", "opencode.exe"},
		WinDirKeywords:   []string{`\claude\`, `\claude-desktop\`, `\anthropicclaude\`, `\codex\`},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\claude-desktop`, `AppData\Local\AnthropicClaude`},
		LinuxProcesses:   []string{"codex", "claude", "gemini", "opencode"},
		LinuxDesktopIDs:  []string{"claude-desktop", "opencode"},
		LinuxDirKeywords: []string{"/claude-desktop/", "/opencode/"},
		CLIProbeNames:    []string{"codex", "claude", "gemini", "opencode"},
	},
	{
		ID:               "jetbrains",
		Name:             "JetBrains IDE",
		Category:         "ai_ide",
		WinProcesses:     []string{"idea64.exe", "pycharm64.exe", "goland64.exe", "webstorm64.exe", "clion64.exe", "rider64.exe", "datagrip64.exe", "studio64.exe", "jetbrains-toolbox.exe"},
		WinDirKeywords:   []string{"jetbrains", "android studio"},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\IntelliJ IDEA Ultimate`, `AppData\Local\JetBrains`},
		LinuxProcesses:   []string{"idea", "pycharm", "goland", "webstorm", "clion", "rider", "datagrip", "studio", "jetbrains-toolbox"},
		LinuxDesktopIDs:  []string{"jetbrains-idea", "jetbrains-pycharm", "jetbrains-goland", "jetbrains-webstorm", "jetbrains-clion", "android-studio"},
		LinuxDirKeywords: []string{"jetbrains", "android-studio"},
		LinuxRelHomeDirs: []string{".local/share/JetBrains"},
	},

	// Dev Tools (with optional 1-click local proxy config sync)
	{
		ID:             "git",
		Name:           "Git",
		Category:       "dev_tools",
		WinProcesses:   []string{"git.exe", "git-remote-https.exe", "git-remote-http.exe", "ssh.exe"},
		WinDirKeywords: []string{`\git\`, "git-bash"},
		LinuxProcesses: []string{"git", "git-remote-https", "git-remote-http", "ssh"},
		CLIProbeNames:  []string{"git"},
		SupportsSync:   true,
	},
	{
		ID:             "npm_pnpm",
		Name:           "npm / pnpm / yarn",
		Category:       "dev_tools",
		WinProcesses:   []string{"pnpm.exe", "bun.exe", "corepack.exe"},
		LinuxProcesses: []string{"pnpm", "bun", "yarn", "corepack"},
		CLIProbeNames:  []string{"npm", "pnpm", "yarn", "bun"},
		SupportsSync:   true,
	},
	{
		ID:             "python_uv",
		Name:           "pip / uv",
		Category:       "dev_tools",
		WinProcesses:   []string{"uv.exe", "pip.exe", "pip3.exe"},
		LinuxProcesses: []string{"uv", "pip", "pip3"},
		CLIProbeNames:  []string{"uv", "pip", "pip3", "python3", "python"},
		SupportsSync:   true,
	},
	{
		ID:               "docker",
		Name:             "Docker Desktop",
		Category:         "dev_tools",
		WinProcesses:     []string{"Docker Desktop.exe", "com.docker.backend.exe", "com.docker.proxy.exe", "docker.exe"},
		WinDirKeywords:   []string{`\docker\`},
		LinuxProcesses:   []string{"docker", "dockerd", "containerd", "com.docker.backend"},
		LinuxDesktopIDs:  []string{"docker-desktop"},
		LinuxDirKeywords: []string{"/opt/docker-desktop"},
		CLIProbeNames:    []string{"docker"},
	},
	{
		ID:             "cargo_go",
		Name:           "Cargo / Go",
		Category:       "dev_tools",
		WinProcesses:   []string{"cargo.exe", "rustup.exe", "go.exe"},
		LinuxProcesses: []string{"cargo", "rustup", "go"},
		CLIProbeNames:  []string{"cargo", "go"},
		SupportsSync:   true,
	},

	// Chat & Productivity
	{
		ID:               "telegram",
		Name:             "Telegram",
		Category:         "chat_media",
		WinProcesses:     []string{"Telegram.exe"},
		WinDirKeywords:   []string{`\telegram desktop\`, `\telegram\`},
		WinRelHomeDirs:   []string{`AppData\Roaming\Telegram Desktop`},
		LinuxProcesses:   []string{"telegram-desktop", "Telegram"},
		LinuxDesktopIDs:  []string{"org.telegram.desktop", "telegramdesktop"},
		LinuxDirKeywords: []string{`/telegram/`, `/telegram-desktop/`},
	},
	{
		ID:               "discord",
		Name:             "Discord",
		Category:         "chat_media",
		WinProcesses:     []string{"Discord.exe", "DiscordPTB.exe", "DiscordCanary.exe"},
		WinDirKeywords:   []string{`\discord\`, `\discordptb\`, `\discordcanary\`},
		WinRelHomeDirs:   []string{`AppData\Local\Discord`},
		LinuxProcesses:   []string{"Discord", "DiscordPTB", "DiscordCanary", "discord"},
		LinuxDesktopIDs:  []string{"discord", "com.discordapp.Discord"},
		LinuxDirKeywords: []string{"/discord"},
	},
	{
		ID:               "slack",
		Name:             "Slack",
		Category:         "chat_media",
		WinProcesses:     []string{"slack.exe"},
		WinDirKeywords:   []string{`\slack\`},
		WinRelHomeDirs:   []string{`AppData\Local\slack`},
		LinuxProcesses:   []string{"slack"},
		LinuxDesktopIDs:  []string{"slack", "com.slack.Slack"},
		LinuxDirKeywords: []string{"/slack"},
	},
	{
		ID:               "notion",
		Name:             "Notion",
		Category:         "chat_media",
		WinProcesses:     []string{"Notion.exe"},
		WinDirKeywords:   []string{`\notion\`},
		WinRelHomeDirs:   []string{`AppData\Local\Programs\Notion`},
		LinuxProcesses:   []string{"notion-app", "notion-app-enhanced"},
		LinuxDesktopIDs:  []string{"notion-app", "notion-app-enhanced"},
		LinuxDirKeywords: []string{"/notion"},
	},

	// Browsers
	{
		ID:               "chrome",
		Name:             "Google Chrome",
		Category:         "browser",
		WinProcesses:     []string{"chrome.exe"},
		WinDirKeywords:   []string{`google\chrome`},
		LinuxProcesses:   []string{"chrome", "google-chrome", "google-chrome-stable"},
		LinuxDesktopIDs:  []string{"google-chrome", "com.google.Chrome"},
		LinuxDirKeywords: []string{"/opt/google/chrome", "google-chrome"},
	},
	{
		ID:               "edge",
		Name:             "Microsoft Edge",
		Category:         "browser",
		WinProcesses:     []string{"msedge.exe"},
		WinDirKeywords:   []string{`microsoft\edge`},
		LinuxProcesses:   []string{"msedge", "microsoft-edge", "microsoft-edge-stable"},
		LinuxDesktopIDs:  []string{"microsoft-edge", "com.microsoft.Edge"},
		LinuxDirKeywords: []string{"/opt/microsoft/msedge", "microsoft-edge"},
	},
	{
		ID:               "firefox",
		Name:             "Firefox",
		Category:         "browser",
		WinProcesses:     []string{"firefox.exe"},
		WinDirKeywords:   []string{"mozilla firefox"},
		LinuxProcesses:   []string{"firefox", "firefox-bin", "firefox-esr"},
		LinuxDesktopIDs:  []string{"firefox", "firefox-esr", "org.mozilla.firefox"},
		LinuxDirKeywords: []string{"/usr/lib/firefox", "/opt/firefox", "mozilla.firefox"},
	},
	{
		ID:               "brave_arc",
		Name:             "Brave / Arc",
		Category:         "browser",
		WinProcesses:     []string{"brave.exe", "Arc.exe"},
		WinDirKeywords:   []string{"bravesoftware", `\arc\`},
		LinuxProcesses:   []string{"brave", "brave-browser"},
		LinuxDesktopIDs:  []string{"brave-browser", "com.brave.Browser"},
		LinuxDirKeywords: []string{"/opt/brave.com", "brave-browser"},
	},

	// Gaming
	{
		ID:               "steam",
		Name:             "Steam",
		Category:         "gaming",
		WinProcesses:     []string{"steam.exe", "steamwebhelper.exe", "steamservice.exe"},
		WinDirKeywords:   []string{`\steam\`},
		LinuxProcesses:   []string{"steam", "steamwebhelper"},
		LinuxDesktopIDs:  []string{"steam", "com.valvesoftware.Steam"},
		LinuxDirKeywords: []string{"/steam"},
		LinuxRelHomeDirs: []string{".local/share/Steam"},
	},
	{
		ID:               "epic",
		Name:             "Epic Games",
		Category:         "gaming",
		WinProcesses:     []string{"EpicGamesLauncher.exe", "EpicWebHelper.exe"},
		WinDirKeywords:   []string{"epic games"},
		LinuxProcesses:   []string{"heroic", "legendary"},
		LinuxDesktopIDs:  []string{"com.heroicgameslauncher.hgl", "heroic"},
		LinuxDirKeywords: []string{"heroic"},
	},
	{
		ID:               "battlenet",
		Name:             "Battle.net",
		Category:         "gaming",
		WinProcesses:     []string{"Battle.net.exe", "Agent.exe"},
		WinDirKeywords:   []string{"battle.net"},
		LinuxProcesses:   []string{"lutris"},
		LinuxDesktopIDs:  []string{"net.lutris.Lutris", "lutris"},
		LinuxDirKeywords: []string{"lutris"},
	},
}

// ResolveUserHome derives the real logged-in user home directory from dataDir
// (%APPDATA%\HacBox on Windows or ~/.config/HacBox on Linux) so elevated system
// services still find the desktop user's apps, .gitconfig, .npmrc, and .gemini dirs.
func ResolveUserHome(dataDir string) string {
	if runtime.GOOS == "windows" && dataDir != "" {
		// dataDir is typically C:\Users\<user>\AppData\Roaming\HacBox
		clean := filepath.Clean(dataDir)
		lower := strings.ToLower(clean)
		if idx := strings.Index(lower, `\appdata\roaming`); idx > 0 {
			candidate := clean[:idx]
			if st, err := os.Stat(candidate); err == nil && st.IsDir() {
				return candidate
			}
		}
	}
	if runtime.GOOS == "linux" {
		if dataDir != "" {
			clean := filepath.Clean(dataDir)
			if idx := strings.Index(clean, "/.config/"); idx > 0 {
				candidate := clean[:idx]
				if st, err := os.Stat(candidate); err == nil && st.IsDir() {
					return candidate
				}
			}
			if filepath.Base(clean) == ".hacbox" {
				candidate := filepath.Dir(clean)
				if st, err := os.Stat(candidate); err == nil && st.IsDir() {
					return candidate
				}
			}
		}
		for _, envName := range []string{"PKEXEC_UID", "SUDO_UID"} {
			if raw := strings.TrimSpace(os.Getenv(envName)); raw != "" {
				if uid, err := strconv.Atoi(raw); err == nil && uid > 0 {
					if usr, err := user.LookupId(strconv.Itoa(uid)); err == nil && usr.HomeDir != "" {
						return usr.HomeDir
					}
				}
			}
		}
	}
	home, _ := os.UserHomeDir()
	return home
}

func ListBundles(dataDir string, enabledIDs []string, installed []model.InstalledAppInfo) []model.AppBundleInfo {
	userHome := ResolveUserHome(dataDir)
	enabledSet := make(map[string]bool, len(enabledIDs))
	for _, id := range enabledIDs {
		enabledSet[id] = true
	}

	out := make([]model.AppBundleInfo, 0, len(catalog))
	for _, spec := range catalog {
		detected, cliFound, icon := detectBundle(spec, userHome, installed)
		hints := spec.WinProcesses
		if runtime.GOOS == "linux" {
			hints = append([]string(nil), spec.LinuxProcesses...)
		}
		if len(hints) == 0 {
			hints = spec.WinProcesses
		}

		syncActive := false
		syncTarget := ""
		if spec.SupportsSync {
			syncActive, syncTarget = InspectLocalToolSync(spec.ID, dataDir)
		}

		out = append(out, model.AppBundleInfo{
			ID:            spec.ID,
			Name:          spec.Name,
			Category:      spec.Category,
			Installed:     len(detected) > 0 || cliFound,
			Enabled:       enabledSet[spec.ID],
			ProcessHints:  hints,
			DetectedPaths: detected,
			IconData:      icon,
			SupportsSync:  spec.SupportsSync,
			SyncActive:    syncActive,
			SyncTarget:    syncTarget,
		})
	}
	return out
}

// ExpandBundlesToEntries compiles enabled preset App Bundle IDs into concrete PerAppEntry rules
// usable identically by both sing-box TUN routing and Windows WinDivert transparent bridge.
func ExpandBundlesToEntries(dataDir string, bundleIDs []string, installed []model.InstalledAppInfo) []model.PerAppEntry {
	if len(bundleIDs) == 0 {
		return nil
	}
	want := make(map[string]bool, len(bundleIDs))
	for _, id := range bundleIDs {
		want[id] = true
	}

	userHome := ResolveUserHome(dataDir)
	seen := make(map[string]bool)
	var entries []model.PerAppEntry

	addEntry := func(name string, mode model.PerAppMatchMode, pattern string) {
		pat := strings.TrimSpace(pattern)
		if pat == "" {
			return
		}
		key := string(mode) + ":" + pat
		if runtime.GOOS == "windows" {
			key = strings.ToLower(key)
		}
		if seen[key] {
			return
		}
		seen[key] = true
		entries = append(entries, model.PerAppEntry{
			ID:        "bundle:" + key,
			Name:      name,
			ExecPath:  pat,
			MatchMode: mode,
			Pattern:   pat,
			Enabled:   true,
		})
	}

	for _, spec := range catalog {
		if !want[spec.ID] {
			continue
		}
		detected, _, _ := detectBundle(spec, userHome, installed)

		if runtime.GOOS == "windows" {
			for _, p := range spec.WinProcesses {
				addEntry(spec.Name, model.MatchModeProcessName, p)
			}
			for _, d := range detected {
				if st, err := os.Stat(d); err == nil && st.IsDir() {
					addEntry(spec.Name, model.MatchModeDirPrefix, d)
				}
			}
		} else if runtime.GOOS == "linux" {
			for _, p := range spec.LinuxProcesses {
				addEntry(spec.Name, model.MatchModeProcessName, p)
			}
			for _, d := range detected {
				if st, err := os.Stat(d); err == nil {
					if st.IsDir() && !isBroadSystemDir(d, userHome) {
						addEntry(spec.Name, model.MatchModeDirPrefix, d)
					} else if !st.IsDir() {
						addEntry(spec.Name, model.MatchModeExactPath, d)
					}
				}
			}
			if userHome != "" {
				for _, rel := range spec.LinuxRelHomeDirs {
					cand := filepath.Join(userHome, rel)
					if st, err := os.Stat(cand); err == nil && st.IsDir() && !isBroadSystemDir(cand, userHome) {
						addEntry(spec.Name, model.MatchModeDirPrefix, cand)
					}
				}
			}
		}
	}
	return entries
}

// CombineScopeEntries merges manual PerAppEntries + expanded preset App Bundles for a specific scope
// (either Windows WinDivert transparent proxy or TUN per-app routing).
func CombineScopeEntries(dataDir string, bundleIDs []string, manualEntries []model.PerAppEntry, installed []model.InstalledAppInfo) []model.PerAppEntry {
	bundleEntries := ExpandBundlesToEntries(dataDir, bundleIDs, installed)
	if len(bundleEntries) == 0 {
		return append([]model.PerAppEntry(nil), manualEntries...)
	}
	combined := make([]model.PerAppEntry, 0, len(manualEntries)+len(bundleEntries))
	combined = append(combined, manualEntries...)
	combined = append(combined, bundleEntries...)
	return combined
}

// Process names belong to the exact basename matcher. Directory keywords
// with separators describe path segments, never executable name fragments.
func winAppMatchesKeyword(app model.InstalledAppInfo, kw string) bool {
	kw = strings.ToLower(strings.TrimSpace(kw))
	if kw == "" {
		return false
	}
	if strings.Contains(kw, `\`) {
		dir := app.InstallDir
		if dir == "" {
			dir = path.Dir(strings.ReplaceAll(app.ExecPath, `\`, "/"))
		}
		segment := strings.Trim(strings.ReplaceAll(kw, `\`, "/"), "/")
		return strings.Contains("/"+bundlePathKey("windows", dir)+"/", "/"+segment+"/")
	}
	return strings.Contains(strings.ToLower(app.Name+" "+app.InstallDir+" "+app.ExecPath), kw)
}

var linuxVersionSuffix = regexp.MustCompile(`^-v?[0-9]+(\.[0-9]+)*$`)

func linuxAppMatchesKeyword(app model.InstalledAppInfo, kw string) bool {
	kw = strings.ToLower(strings.TrimSpace(kw))
	if kw == "" {
		return false
	}
	if strings.HasPrefix(kw, "/") {
		parent, name := path.Split(strings.TrimSuffix(kw, "/"))
		dir := app.InstallDir
		if dir == "" {
			dir = path.Dir(app.ExecPath)
		}
		dir = strings.ToLower(dir)
		// A full path hint such as /usr/share/code must not pick up /usr/share/codex.
		if parent != "/" {
			rest, ok := strings.CutPrefix(dir, parent)
			if !ok {
				return false
			}
			dir, _, _ = strings.Cut(rest, "/")
		}
		// Match Cursor or Cursor-2.0, but not CursorHelper or Cursor-2.0-tools.
		for part := range strings.SplitSeq(dir, "/") {
			if suffix, ok := strings.CutPrefix(part, name); ok && (suffix == "" || linuxVersionSuffix.MatchString(suffix)) {
				return true
			}
		}
		return false
	}
	return strings.Contains(strings.ToLower(app.ExecPath+" "+app.InstallDir+" "+app.Name+" "+app.BundleID), kw)
}

func winExecBase(execPath string) string {
	return path.Base(bundlePathKey("windows", strings.TrimSpace(execPath)))
}

// The comparison key follows the target OS even in cross-platform tests.
// Retain the original paths for display and for routing.
func bundlePathKey(goos, p string) string {
	if goos == "windows" {
		p = strings.ToLower(strings.ReplaceAll(p, `\`, "/"))
	}
	return path.Clean(p)
}

func detectBundle(spec bundleSpec, userHome string, installed []model.InstalledAppInfo) (paths []string, cliFound bool, icon string) {
	return detectBundleForOS(runtime.GOOS, spec, userHome, installed)
}

func detectBundleForOS(goos string, spec bundleSpec, userHome string, installed []model.InstalledAppInfo) (paths []string, cliFound bool, icon string) {
	seen := make(map[string]bool)
	addPath := func(p string) {
		p = strings.TrimSpace(p)
		if goos == "linux" {
			p = path.Clean(p)
		} else {
			p = filepath.Clean(p)
		}
		if p == "" || p == "." || isBroadSystemDir(p, userHome) {
			return
		}
		key := bundlePathKey(goos, p)
		if seen[key] {
			return
		}
		seen[key] = true
		paths = append(paths, p)
	}
	iconRank := 0
	considerIcon := func(rank int, candidate string) {
		if candidate == "" || rank <= iconRank {
			return
		}
		icon = candidate
		iconRank = rank
	}

	if goos == "windows" {
		primaryProc := ""
		procSet := make(map[string]bool, len(spec.WinProcesses))
		for i, p := range spec.WinProcesses {
			low := strings.ToLower(p)
			if i == 0 {
				primaryProc = low
			}
			procSet[low] = true
		}
		for _, app := range installed {
			base := winExecBase(app.ExecPath)
			matchRank := 0
			if base != "" && base == primaryProc {
				matchRank = 3
			} else if base != "" && procSet[base] {
				matchRank = 2
			} else {
				for _, kw := range spec.WinDirKeywords {
					if winAppMatchesKeyword(app, kw) {
						matchRank = 1
						break
					}
				}
			}
			if matchRank > 0 {
				addPath(app.InstallDir)
				considerIcon(matchRank, app.IconData)
			}
		}
		if userHome != "" {
			for _, rel := range spec.WinRelHomeDirs {
				cand := filepath.Join(userHome, rel)
				if st, err := os.Stat(cand); err == nil && st.IsDir() {
					addPath(cand)
				}
			}
		}
	} else if goos == "linux" {
		primaryProc := ""
		procSet := make(map[string]bool, len(spec.LinuxProcesses))
		for i, p := range spec.LinuxProcesses {
			low := strings.ToLower(p)
			if i == 0 {
				primaryProc = low
			}
			procSet[low] = true
		}
		primaryDesktop := ""
		desktopSet := make(map[string]bool, len(spec.LinuxDesktopIDs))
		for i, id := range spec.LinuxDesktopIDs {
			low := strings.ToLower(id)
			if i == 0 {
				primaryDesktop = low
			}
			desktopSet[low] = true
		}
		for _, app := range installed {
			base := strings.ToLower(path.Base(app.ExecPath))
			bundleLow := strings.ToLower(strings.TrimSuffix(app.BundleID, ".desktop"))
			matchRank := 0
			if (primaryProc != "" && base == primaryProc) || (primaryDesktop != "" && bundleLow == primaryDesktop) {
				matchRank = 3
			} else if procSet[base] || desktopSet[bundleLow] {
				matchRank = 2
			} else {
				for _, kw := range spec.LinuxDirKeywords {
					if linuxAppMatchesKeyword(app, kw) {
						matchRank = 1
						break
					}
				}
			}
			if matchRank > 0 {
				if app.InstallDir != "" && !isBroadSystemDir(app.InstallDir, userHome) {
					addPath(app.InstallDir)
				} else if app.ExecPath != "" {
					addPath(app.ExecPath)
				}
				considerIcon(matchRank, app.IconData)
			}
		}
		if userHome != "" {
			for _, rel := range spec.LinuxRelHomeDirs {
				cand := filepath.Join(userHome, rel)
				if st, err := os.Stat(cand); err == nil && st.IsDir() {
					addPath(cand)
				}
			}
		}
	}

	for _, bin := range spec.CLIProbeNames {
		if lp, err := exec.LookPath(bin); err == nil && lp != "" {
			cliFound = true
			break
		}
	}
	return pruneRedundantSubdirs(goos, paths), cliFound, icon
}

// pruneRedundantSubdirs drops subdirectories already covered by a parent entry in the same bundle
// (for example, individual Steam games inside C:\Program Files\Steam\steamapps\common\ when C:\Program Files\Steam is present).
func pruneRedundantSubdirs(goos string, paths []string) []string {
	if len(paths) <= 1 {
		return paths
	}
	keys := make([]string, len(paths))
	for i, p := range paths {
		keys[i] = bundlePathKey(goos, p)
	}
	out := make([]string, 0, len(paths))
	for i, p := range paths {
		covered := false
		for j, other := range keys {
			if i == j || len(other) >= len(keys[i]) {
				continue
			}
			if strings.HasPrefix(keys[i], other+"/") {
				covered = true
				break
			}
		}
		if !covered {
			out = append(out, p)
		}
	}
	return out
}

func isBroadSystemDir(dir, userHome string) bool {
	clean := filepath.Clean(strings.TrimSpace(dir))
	norm := strings.ToLower(clean)
	slashNorm := strings.ToLower(filepath.ToSlash(clean))
	if len(norm) <= 3 { // e.g. C:\ or /
		return true
	}
	if userHome != "" {
		uh := strings.ToLower(filepath.Clean(userHome))
		uhSlash := strings.ToLower(filepath.ToSlash(filepath.Clean(userHome)))
		if norm == uh ||
			slashNorm == uhSlash ||
			norm == filepath.Join(uh, "appdata") ||
			norm == filepath.Join(uh, "appdata", "roaming") ||
			norm == filepath.Join(uh, "appdata", "local") ||
			norm == filepath.Join(uh, "appdata", "local", "programs") ||
			norm == filepath.Join(uh, "appdata", "local", "microsoft", "windowsapps") ||
			norm == filepath.Join(uh, "appdata", "roaming", "npm") ||
			slashNorm == uhSlash+"/.local" ||
			slashNorm == uhSlash+"/.local/bin" ||
			slashNorm == uhSlash+"/.local/share" ||
			slashNorm == uhSlash+"/.config" {
			return true
		}
	}
	for _, blocked := range []string{
		`c:\windows`,
		`c:\windows\system32`,
		`c:\program files`,
		`c:\program files (x86)`,
		`c:\programdata`,
	} {
		if norm == blocked {
			return true
		}
	}
	for _, blockedUnix := range []string{
		`/bin`,
		`/sbin`,
		`/usr`,
		`/usr/bin`,
		`/usr/sbin`,
		`/usr/lib`,
		`/usr/lib64`,
		`/usr/share`,
		`/usr/local`,
		`/usr/local/bin`,
		`/usr/local/sbin`,
		`/opt`,
		`/snap`,
		`/snap/bin`,
		`/var`,
		`/var/lib/flatpak`,
		`/applications`,
	} {
		if slashNorm == blockedUnix {
			return true
		}
	}
	return false
}
