package appbundle

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/pelletier/go-toml/v2"
)

type toolField struct {
	section, key string
	quoted       bool
}

type macTool struct {
	path, marker string
	fields       []toolField
}

func macToolConfig(id, dataDir, home string) (macTool, error) {
	var tool macTool
	if dataDir == "" || !filepath.IsAbs(home) {
		return tool, errors.New("missing desktop profile or home directory")
	}
	profile, err := filepath.Abs(dataDir)
	if err != nil {
		return tool, err
	}
	if real, err := filepath.EvalSymlinks(profile); err == nil {
		profile = real
	}
	// Use a stable profile identifier without putting paths into config files.
	digest := sha256.Sum256([]byte(profile + "\x00" + id))
	tool.marker = fmt.Sprintf("# HacBox proxy %x ", digest[:8])
	exists := func(p string) bool { _, err := os.Lstat(p); return !os.IsNotExist(err) }
	envPath := func(key, fallback string) string {
		if value := os.Getenv(key); value != "" {
			return value
		}
		return fallback
	}
	var file string
	switch id {
	case "git":
		file = filepath.Join(home, ".gitconfig")
		xdg := filepath.Join(envPath("XDG_CONFIG_HOME", filepath.Join(home, ".config")), "git", "config")
		if !exists(file) && exists(xdg) {
			file = xdg
		}
		file = envPath("GIT_CONFIG_GLOBAL", file)
		tool.fields = []toolField{{"http", "proxy", false}, {"https", "proxy", false}}
	case "npm_pnpm":
		file = envPath("npm_config_userconfig", envPath("NPM_CONFIG_USERCONFIG", filepath.Join(home, ".npmrc")))
		tool.fields = []toolField{{"", "proxy", false}, {"", "https-proxy", false}}
	case "python_uv":
		// pip uses Application Support on macOS only if the pip directory
		// already exists. Otherwise it reads ~/.config/pip and the legacy file.
		base := envPath("XDG_DATA_HOME", filepath.Join(home, "Library", "Application Support"))
		dir := filepath.Join(base, "pip")
		if info, err := os.Stat(dir); err != nil || !info.IsDir() {
			dir = filepath.Join(home, ".config", "pip")
		}
		file = filepath.Join(dir, "pip.conf")
		if legacy := filepath.Join(home, ".pip", "pip.conf"); !exists(file) && exists(legacy) {
			file = legacy
		}
		file = envPath("PIP_CONFIG_FILE", file)
		tool.fields = []toolField{{"global", "proxy", false}}
	case "cargo_go":
		dir := envPath("CARGO_HOME", filepath.Join(home, ".cargo"))
		file = filepath.Join(dir, "config")
		if !exists(file) {
			file += ".toml"
		}
		tool.fields = []toolField{{"http", "proxy", true}}
	default:
		return tool, fmt.Errorf("local config sync not supported for %s", id)
	}
	rel, err := filepath.Rel(home, file)
	if err != nil || !filepath.IsLocal(rel) || rel == "." {
		return tool, errors.New("tool configuration must be inside the desktop user's home")
	}
	tool.path = rel
	return tool, nil
}

type toolAction int

const (
	inspectTool toolAction = iota
	enableTool
	updateTool
	disableTool
)

// Only report the local URL we installed. Existing user proxy URLs may carry
// private information and must never be exposed to the dashboard or logs.
func InspectLocalToolSync(id, dataDir string) (bool, string) {
	port, err := syncMacTool(id, dataDir, inspectTool, 0)
	if err != nil || port == 0 {
		return false, ""
	}
	return true, toolURL(port)
}

func ApplyLocalToolSync(id, dataDir string, enable bool, port int) error {
	action := disableTool
	if enable {
		action = enableTool
	}
	_, err := syncMacTool(id, dataDir, action, port)
	return err
}

var macToolIDs = [...]string{"git", "npm_pnpm", "python_uv", "cargo_go"}

func ResyncActiveLocalTools(dataDir string, port int) {
	if port <= 0 || port > 65535 || os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return
	}
	for _, id := range macToolIDs {
		if active, _ := InspectLocalToolSync(id, dataDir); active {
			_, _ = syncMacTool(id, dataDir, updateTool, port)
		}
	}
}

// The four files are per user. Serialize migration, manual sync and port
// changes across profiles and processes using the same lock.
func lockMacTools(root *os.Root) (*os.File, error) {
	const cache = "Library/Caches/HacBox"
	if err := root.MkdirAll(cache, 0700); err != nil {
		return nil, err
	}
	return userfile.LockWait(filepath.Join(root.Name(), cache, "local-tools.lock"), true, 2*time.Second)
}

func syncMacTool(id, dataDir string, action toolAction, port int) (int, error) {
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return 0, errors.New("local tool sync is disabled in an isolated desktop")
	}
	if (action == enableTool || action == updateTool) && (port < 1 || port > 65535) {
		return 0, errors.New("invalid local proxy port")
	}
	home := ResolveUserHome(dataDir)
	root, err := os.OpenRoot(home)
	if err != nil {
		return 0, err
	}
	defer root.Close()
	if action != inspectTool {
		if err := os.MkdirAll(dataDir, 0700); err != nil {
			return 0, err
		}
		lock, err := lockMacTools(root)
		if err != nil {
			return 0, err
		}
		defer lock.Close()
	}
	tool, err := macToolConfig(id, dataDir, home)
	if err != nil {
		return 0, err
	}
	before, mode, err := readToolConfig(root, tool.path)
	if err != nil {
		return 0, err
	}
	after, active, remove, err := tool.edit(before, mode != 0, action, port)
	if err != nil || action == inspectTool || bytes.Equal(before, after) {
		return active, err
	}
	if id == "cargo_go" && !remove {
		// Validate the exact bytes we will publish. Dotted and quoted keys can
		// already define http, and a section-like line can be inside a string.
		var config map[string]any
		if toml.Unmarshal(after, &config) != nil {
			return 0, errors.New("cannot safely edit Cargo TOML, configuration left unchanged")
		}
		http, _ := config["http"].(map[string]any)
		if action != disableTool && http["proxy"] != toolURL(port) {
			return 0, errors.New("cannot locate Cargo http.proxy, configuration left unchanged")
		}
	}
	if mode == 0 {
		if err = root.MkdirAll(filepath.Dir(tool.path), 0700); err != nil {
			return 0, err
		}
	}
	return active, writeToolConfig(root, tool.path, mode, before, after, remove)
}

// MigrateLocalTools transfers only this profile's markers. A directory copied
// outside the desktop migration flow must never acquire another profile's tools.
func MigrateLocalTools(from, to string) error {
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return errors.New("local tool sync is disabled in an isolated desktop")
	}
	if info, err := os.Stat(to); !filepath.IsAbs(to) || err != nil || !info.IsDir() {
		return errors.New("invalid tool migration destination")
	}
	home := ResolveUserHome(from)
	root, err := os.OpenRoot(home)
	if err != nil {
		return err
	}
	defer root.Close()
	lock, err := lockMacTools(root)
	if err != nil {
		return err
	}
	defer lock.Close()

	type change struct {
		path          string
		mode          os.FileMode
		before, after []byte
	}
	var changes []change
	for _, id := range macToolIDs {
		src, err := macToolConfig(id, from, home)
		if err != nil {
			// An override outside the home is never eligible for tool sync.
			continue
		}
		before, mode, err := readToolConfig(root, src.path)
		if errors.Is(err, errUnsupportedToolFile) {
			continue
		}
		if err != nil {
			// Sync cannot own a tool in a directory that isn't accessible
			// within HOME, for example a symlink to an external Cargo home.
			if parent, err := root.Stat(filepath.Dir(src.path)); err != nil || !parent.IsDir() {
				continue
			}
			return fmt.Errorf("check %s proxy ownership: %w", id, err)
		}
		if !bytes.Contains(before, []byte(src.marker)) {
			continue
		}
		dst, err := macToolConfig(id, to, home)
		if err != nil {
			return err
		}
		lines := strings.Split(string(before), "\n")
		for i, line := range lines {
			body := strings.TrimLeft(line, " \t")
			if rest, ok := strings.CutPrefix(body, src.marker); ok {
				// Preserve indentation, replaced values, user edits and CRLF.
				lines[i] = line[:len(line)-len(body)] + dst.marker + rest
			}
		}
		after := []byte(strings.Join(lines, "\n"))
		if !bytes.Equal(before, after) {
			changes = append(changes, change{src.path, mode, before, after})
		}
	}
	for i, c := range changes {
		if err := writeToolConfig(root, c.path, c.mode, c.before, c.after, false); err != nil {
			// The same compare-before-replace guard protects concurrent edits
			// during rollback. Never force a stale backup over the user's work.
			for _, prev := range slices.Backward(changes[:i]) {
				err = errors.Join(err, writeToolConfig(root, prev.path, prev.mode, prev.after, prev.before, false))
			}
			return fmt.Errorf("migrate tool proxies: %w", err)
		}
	}
	return nil
}

var errUnsupportedToolFile = errors.New("expected a private regular tool configuration file owned by the desktop user")

func readToolConfig(root *os.Root, name string) ([]byte, os.FileMode, error) {
	info, err := root.Lstat(name)
	if os.IsNotExist(err) {
		return nil, 0, nil
	}
	if err != nil {
		return nil, 0, err
	}
	if !info.Mode().IsRegular() || info.Mode().Perm() == 0 || info.Size() > 4<<20 {
		return nil, 0, errUnsupportedToolFile
	}
	if stat, ok := info.Sys().(*syscall.Stat_t); !ok || int(stat.Uid) != os.Geteuid() || stat.Nlink != 1 {
		return nil, 0, errUnsupportedToolFile
	}
	data, err := root.ReadFile(name)
	return data, info.Mode().Perm(), err
}

// Publish one complete file for all keys. Rooted operations also reject
// intermediate symlinks that would direct writes outside the user's home.
func writeToolConfig(root *os.Root, path string, mode os.FileMode, before, after []byte, remove bool) error {
	if mode != 0 && mode.Perm()&0200 == 0 {
		return errors.New("tool configuration file is read-only")
	}
	checkUnchanged := func() error {
		current, currentMode, err := readToolConfig(root, path)
		if err != nil {
			return err
		}
		if !bytes.Equal(before, current) || mode != currentMode {
			return errors.New("tool configuration changed during sync")
		}
		return nil
	}
	if remove {
		if err := checkUnchanged(); err != nil {
			return err
		}
		return root.Remove(path)
	}
	temp := path + ".hacbox-" + rand.Text()
	file, err := root.OpenFile(temp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	defer root.Remove(temp)
	if _, err = file.Write(after); err == nil && mode != 0 {
		err = file.Chmod(mode)
	}
	if err == nil {
		err = file.Sync()
	}
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	if err := checkUnchanged(); err != nil {
		return err
	}
	return root.Rename(temp, path)
}

func toolURL(port int) string {
	return "http://127.0.0.1:" + strconv.Itoa(port)
}

func (f toolField) line(port int) string {
	value := toolURL(port)
	if f.quoted {
		value = strconv.Quote(value)
	}
	if f.section == "" {
		return f.key + "=" + value
	}
	return f.key + " = " + value
}

func toolSection(line string) (string, bool) {
	line = strings.TrimSpace(line)
	if !strings.HasPrefix(line, "[") {
		return "", false
	}
	name, _, found := strings.Cut(line[1:], "]")
	return strings.Trim(strings.TrimSpace(name), "\"'"), found
}

func (f toolField) matches(line string) bool {
	i := strings.IndexByte(line, '=')
	if f.section == "global" {
		i = strings.IndexAny(line, "=:")
	}
	if i <= 0 {
		return false
	}
	key := strings.Trim(strings.TrimSpace(line[:i]), "\"'")
	if f.quoted { // TOML keys are case-sensitive.
		return key == f.key
	}
	return strings.EqualFold(key, f.key)
}

func (f toolField) inSection(name string) bool {
	if f.quoted {
		return name == f.section
	}
	return strings.EqualFold(name, f.section)
}

// pip reads options with ConfigParser. A deeper indent continues the previous
// value, so keep the marker and assignment at the option's original indent.
func pipIndent(line string) string {
	return line[:len(line)-len(strings.TrimLeft(line, " \t"))]
}

// The marker immediately precedes the generated line (or its new section).
// A user-edited line, absent line or renamed section is no longer ours.
func (f toolField) reconcile(lines []string, prefix string, action toolAction, port int) ([]string, int, bool, error) {
	section := ""
	for i, line := range lines {
		if name, ok := toolSection(line); ok {
			section = name
		}
		indent := ""
		if f.section == "global" {
			indent = pipIndent(line)
		}
		rest, ok := strings.CutPrefix(line, indent+prefix)
		if !ok {
			continue
		}
		number, tail, _ := strings.Cut(rest, " ")
		oldPort, err := strconv.Atoi(number)
		kind, previous, _ := strings.Cut(tail, " ")
		if err != nil || oldPort < 1 || oldPort > 65535 ||
			!slices.Contains([]string{"create", "section", "add", "replace"}, kind) ||
			(kind == "replace" && !f.matches(previous)) {
			return nil, 0, false, errors.New("invalid HacBox tool configuration marker")
		}
		header := f.section != "" && (kind == "section" || kind == "create")
		idx := i + 1
		inSection := f.inSection(section)
		if header {
			inSection = idx < len(lines) && lines[idx] == "["+f.section+"]"
			idx++
		}
		owned := inSection && idx < len(lines) && lines[idx] == indent+f.line(oldPort)
		if !owned {
			oldPort = 0
		}
		switch action {
		case updateTool:
			if owned {
				lines[i] = indent + prefix + strconv.Itoa(port) + " " + tail
				lines[idx] = indent + f.line(port)
			}
		case disableTool, enableTool:
			switch {
			case !owned:
				lines = slices.Delete(lines, i, i+1)
			case kind == "replace":
				lines = slices.Replace(lines, i, idx+1, previous)
			case header && idx+1 < len(lines) && !strings.HasPrefix(strings.TrimSpace(lines[idx+1]), "["):
				// Retain a section when the user added settings to it.
				lines = slices.Replace(lines, i, idx+1, lines[idx-1])
			default:
				lines = slices.Delete(lines, i, idx+1)
			}
		}
		return lines, oldPort, kind == "create", nil
	}
	return lines, 0, false, nil
}

func (f toolField) install(lines []string, prefix string, created bool, port int) ([]string, error) {
	section, header, key := "", -1, -1
	indent := ""
	previousOption, previousIndent := -1, 0
	for i, line := range lines {
		if name, ok := toolSection(line); ok {
			section = name
			if f.inSection(name) {
				header = i
			}
			continue
		}
		if f.section == "global" && f.inSection(section) {
			text := strings.TrimSpace(line)
			if text == "" || strings.HasPrefix(text, "#") || strings.HasPrefix(text, ";") {
				continue
			}
			next := pipIndent(line)
			if previousOption >= 0 && len(next) > previousIndent {
				if previousOption == key {
					return nil, errors.New("multiline pip proxy setting")
				}
				continue
			}
			if previousOption < 0 || f.matches(line) {
				indent = next
			}
			previousOption, previousIndent = i, len(next)
		}
		if f.inSection(section) && f.matches(line) {
			if key != -1 || strings.HasSuffix(strings.TrimSpace(line), "\\") ||
				(f.quoted && (strings.Contains(line, "\"\"\"") || strings.Contains(line, "'''"))) {
				return nil, errors.New("duplicate or multiline proxy setting")
			}
			key = i
		}
	}
	marker := indent + prefix + strconv.Itoa(port) + " "
	kind := "add"
	if len(lines) == 0 && created {
		kind = "create"
	}
	switch {
	case key >= 0:
		return slices.Replace(lines, key, key+1, marker+"replace "+lines[key], indent+f.line(port)), nil
	case header == -1 && f.section != "":
		if kind != "create" {
			kind = "section"
		}
		return append(lines, marker+kind, "["+f.section+"]", f.line(port)), nil
	default:
		return slices.Insert(lines, header+1, marker+kind, indent+f.line(port)), nil
	}
}

// Keep a replaced line as a comment in its original file, never in a separate
// profile backup. Markers and proxy keys change in the same atomic rename.
func (t macTool) edit(raw []byte, exists bool, action toolAction, port int) ([]byte, int, bool, error) {
	if action != enableTool && !bytes.Contains(raw, []byte(t.marker)) {
		return raw, 0, false, nil
	}
	if !utf8.Valid(raw) || bytes.IndexByte(raw, 0) >= 0 {
		return nil, 0, false, errors.New("unsupported tool configuration encoding")
	}
	eol := "\n"
	if bytes.Contains(raw, []byte("\r\n")) {
		eol = "\r\n"
	}
	body := strings.TrimSuffix(string(raw), eol)
	var lines []string
	if len(raw) > 0 {
		lines = strings.Split(body, eol)
	}
	for _, line := range lines {
		if strings.ContainsAny(line, "\r\n") {
			return nil, 0, false, errors.New("mixed line endings in tool configuration")
		}
		line = strings.TrimLeft(line, " \t")
		if action == enableTool && strings.HasPrefix(line, "# HacBox proxy ") && !strings.HasPrefix(line, t.marker) {
			return nil, 0, false, errors.New("another HacBox profile manages this tool")
		}
	}
	prefix := func(f toolField) string { return t.marker + f.section + "." + f.key + " " }
	active, created := 0, !exists
	for _, f := range slices.Backward(t.fields) {
		next, ownedPort, newFile, err := f.reconcile(lines, prefix(f), action, port)
		if err != nil {
			return nil, 0, false, err
		}
		lines = next
		created = created || newFile
		if ownedPort != 0 {
			active = ownedPort
		}
	}
	if action == enableTool {
		for _, f := range t.fields {
			next, err := f.install(lines, prefix(f), created, port)
			if err != nil {
				return nil, 0, false, err
			}
			lines = next
		}
	}
	after := strings.Join(lines, eol)
	if len(lines) > 0 && (len(raw) == 0 || strings.HasSuffix(string(raw), eol)) {
		after += eol
	}
	return []byte(after), active, created && len(lines) == 0, nil
}
