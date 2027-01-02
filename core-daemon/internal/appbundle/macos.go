package appbundle

import (
	"os"
	"path"
	"path/filepath"
	"runtime"
	"slices"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

// Native app paths cover the main executable and helpers inside Contents.
// Process names are reserved for standalone tools. Shared runtimes such as
// Electron, node, python and WebKit do not identify a particular application.
type macPreset struct {
	ids       []string
	apps      []string // filenames without the .app extension
	processes []string
}

var macPresets = map[string]macPreset{
	"antigravity": {
		ids: []string{"com.google.antigravity"}, apps: []string{"Antigravity"},
		processes: []string{"agy", "antigravity-cli"},
	},
	"cursor": {
		ids: []string{"com.todesktop.230313mzl4w4u92"}, apps: []string{"Cursor"},
		processes: []string{"cursor-tunnel"},
	},
	"vscode": {
		ids:       []string{"com.microsoft.VSCode", "com.microsoft.VSCodeInsiders", "com.visualstudio.code.oss"},
		apps:      []string{"Visual Studio Code", "Visual Studio Code - Insiders", "Code - OSS"},
		processes: []string{"code-tunnel", "cloudcode_cli"},
	},
	"windsurf": {ids: []string{"com.exafunction.windsurf"}, apps: []string{"Windsurf"}},
	"trae":     {ids: []string{"com.trae.app", "com.trae.app.cn"}, apps: []string{"Trae", "Trae CN"}},
	"codex_claude": {
		ids:       []string{"com.openai.codex", "com.anthropic.claudefordesktop", "ai.opencode.desktop"},
		apps:      []string{"Codex", "Claude", "OpenCode"},
		processes: []string{"codex", "claude", "gemini", "opencode"},
	},
	"jetbrains": {
		ids: []string{
			"com.jetbrains.intellij", "com.jetbrains.intellij.ce", "com.jetbrains.pycharm", "com.jetbrains.pycharm.ce",
			"com.jetbrains.goland", "com.jetbrains.WebStorm", "com.jetbrains.CLion", "com.jetbrains.rider",
			"com.jetbrains.datagrip", "com.jetbrains.PhpStorm", "com.jetbrains.rubymine",
			"com.jetbrains.toolbox", "com.google.android.studio",
		},
		apps: []string{
			"IntelliJ IDEA", "IntelliJ IDEA CE", "PyCharm", "PyCharm CE", "GoLand", "WebStorm", "CLion",
			"Rider", "DataGrip", "PhpStorm", "RubyMine", "JetBrains Toolbox", "Android Studio",
		},
	},
	"git":       {processes: []string{"git", "git-remote-https", "git-remote-http"}},
	"npm_pnpm":  {processes: []string{"npm", "pnpm", "yarn", "bun", "corepack"}},
	"python_uv": {processes: []string{"uv", "pip", "pip3"}},
	"docker": {
		ids: []string{"com.docker.docker", "com.electron.dockerdesktop"}, apps: []string{"Docker", "Docker Desktop"},
		processes: []string{"docker", "com.docker.backend", "com.docker.proxy"},
	},
	"cargo_go": {processes: []string{"cargo", "rustup", "go"}},
	"telegram": {ids: []string{"ru.keepcoder.Telegram", "com.tdesktop.Telegram"}, apps: []string{"Telegram", "Telegram Desktop"}},
	"discord":  {ids: []string{"com.hnc.Discord", "com.hnc.DiscordPTB", "com.hnc.DiscordCanary"}, apps: []string{"Discord", "Discord PTB", "Discord Canary"}},
	"slack":    {ids: []string{"com.tinyspeck.slackmacgap"}, apps: []string{"Slack"}},
	"notion":   {ids: []string{"notion.id"}, apps: []string{"Notion"}},
	"chrome": {
		ids:  []string{"com.google.Chrome", "com.google.Chrome.beta", "com.google.Chrome.dev", "com.google.Chrome.canary"},
		apps: []string{"Google Chrome", "Google Chrome Beta", "Google Chrome Dev", "Google Chrome Canary"},
	},
	"edge": {
		ids:  []string{"com.microsoft.edgemac", "com.microsoft.edgemac.Beta", "com.microsoft.edgemac.Dev", "com.microsoft.edgemac.Canary"},
		apps: []string{"Microsoft Edge", "Microsoft Edge Beta", "Microsoft Edge Dev", "Microsoft Edge Canary"},
	},
	"firefox": {
		ids:  []string{"org.mozilla.firefox", "org.mozilla.firefoxdeveloperedition", "org.mozilla.nightly"},
		apps: []string{"Firefox", "Firefox Developer Edition", "Firefox Nightly"},
	},
	"brave_arc": {ids: []string{"com.brave.Browser", "company.thebrowser.Browser"}, apps: []string{"Brave Browser", "Arc"}},
	"safari":    {ids: []string{"com.apple.Safari", "com.apple.SafariTechnologyPreview"}, apps: []string{"Safari", "Safari Technology Preview"}},
	"steam":     {ids: []string{"com.valvesoftware.steam"}, apps: []string{"Steam"}, processes: []string{"steam_osx", "steamwebhelper"}},
	"epic":      {ids: []string{"com.epicgames.EpicGamesLauncher", "com.epicgames.launcher"}, apps: []string{"Epic Games Launcher"}},
	"battlenet": {ids: []string{"net.battle.net.app", "net.battle.app"}, apps: []string{"Battle.net"}},
}

func platformCatalog() []bundleSpec {
	if runtime.GOOS == "darwin" {
		return slices.Concat(catalog, []bundleSpec{{ID: "safari", Name: "Safari", Category: "browser"}})
	}
	return catalog
}

// MacBundleRoot returns the outermost .app component, including when an
// executable is inside a nested helper. Never promote an arbitrary directory
// such as /Applications or a component ending in ".application" to a bundle.
func MacBundleRoot(p string) string {
	if !path.IsAbs(p) || strings.ContainsRune(p, 0) {
		return ""
	}
	p = path.Clean(p)
	offset := 0
	for component := range strings.SplitSeq(p[1:], "/") {
		offset += 1 + len(component)
		if len(component) > len(".app") && strings.EqualFold(path.Ext(component), ".app") {
			return p[:offset]
		}
	}
	return ""
}

func (p macPreset) match(app model.InstalledAppInfo) (root string, rank int) {
	if app.Platform != "" && app.Platform != "darwin" {
		return "", 0
	}
	root = MacBundleRoot(app.InstallDir)
	if root == "" {
		root = MacBundleRoot(app.ExecPath)
	}
	if root == "" || (app.ExecPath != "" && MacBundleRoot(app.ExecPath) != root) {
		return "", 0
	}
	if id := strings.TrimSpace(app.BundleID); id != "" {
		for i, candidate := range p.ids {
			if strings.EqualFold(id, candidate) {
				if i == 0 {
					return root, 3
				}
				return root, 2
			}
		}
		return "", 0
	}
	for _, name := range p.apps {
		if strings.EqualFold(path.Base(root), name+".app") {
			return root, 1
		}
	}
	return "", 0
}

// Finder-launched apps typically do not inherit the user's shell PATH.
// Check common install locations without executing any tool or shell.
func macCLIInstalled(home, bin string) bool {
	dirs := []string{"/opt/homebrew/bin", "/usr/local/bin", "/usr/local/go/bin", "/opt/local/bin"}
	if home != "" {
		for _, rel := range []string{".cargo/bin", ".local/bin", ".bun/bin", "go/bin"} {
			dirs = append(dirs, filepath.Join(home, rel))
		}
	}
	for _, dir := range dirs {
		if file, err := os.Stat(filepath.Join(dir, bin)); err == nil && file.Mode().IsRegular() && file.Mode()&0111 != 0 {
			return true
		}
	}
	return false
}
