//go:build linux

package sysproxy

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/godbus/dbus/v5"
)

type linuxProxyState struct {
	Backend       string
	Mode          string // "none" | "manual" | "auto" | "other"
	HTTPHost      string
	HTTPPort      int
	HTTPSHost     string
	HTTPSPort     int
	SOCKSHost     string
	SOCKSPort     int
	IgnoreHosts   []string
	AutoConfigURL string
	// KDE accepts multiple endpoint syntaxes and distinguishes missing keys.
	KDE           map[string]string
	restoreManual bool
}

func (s linuxProxyState) primaryEndpoint() string {
	if s.Mode != "manual" {
		return ""
	}
	if s.HTTPHost != "" && s.HTTPPort > 0 {
		return net.JoinHostPort(s.HTTPHost, strconv.Itoa(s.HTTPPort))
	}
	if s.HTTPSHost != "" && s.HTTPSPort > 0 {
		return net.JoinHostPort(s.HTTPSHost, strconv.Itoa(s.HTTPSPort))
	}
	if s.SOCKSHost != "" && s.SOCKSPort > 0 {
		return net.JoinHostPort(s.SOCKSHost, strconv.Itoa(s.SOCKSPort))
	}
	return ""
}

func (s linuxProxyState) matches(target string, expectedBypass []string) bool {
	if s.Mode != "manual" {
		return false
	}
	host, rawPort, err := net.SplitHostPort(target)
	if err != nil {
		return false
	}
	port, err := strconv.Atoi(rawPort)
	if err != nil || port <= 0 {
		return false
	}
	if s.HTTPHost != host || s.HTTPPort != port ||
		s.HTTPSHost != host || s.HTTPSPort != port ||
		s.SOCKSHost != host || s.SOCKSPort != port {
		return false
	}
	if len(expectedBypass) == 0 {
		return true
	}
	return stringSlicesEqualCI(s.IgnoreHosts, expectedBypass)
}

func (s linuxProxyState) changedOwner(target string) bool {
	if s.Mode == "auto" || s.Mode == "other" {
		return true
	}
	if s.Mode != "manual" {
		return false
	}
	host, rawPort, err := net.SplitHostPort(target)
	if err != nil {
		return true
	}
	port, err := strconv.Atoi(rawPort)
	if err != nil || port <= 0 {
		return true
	}
	check := func(h string, p int) bool {
		if h == "" && p == 0 {
			return false
		}
		return h != host || p != port
	}
	return check(s.HTTPHost, s.HTTPPort) || check(s.HTTPSHost, s.HTTPSPort) || check(s.SOCKSHost, s.SOCKSPort)
}

type linuxProxyBackend interface {
	Name() string
	Read(ctx context.Context) (linuxProxyState, error)
	Apply(ctx context.Context, state linuxProxyState) error
}

var (
	mu           sync.Mutex
	activeServer string
)

func stringSlicesEqualCI(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if !strings.EqualFold(strings.TrimSpace(a[i]), strings.TrimSpace(b[i])) {
			return false
		}
	}
	return true
}

// normalizeLinuxBypass converts HacBox's shared bypass list into entries valid
// across GNOME GIO/gsettings and KDE kioslaverc (dropping WinINet's <local>
// and translating IPv4 wildcard ranges into CIDR blocks).
func normalizeLinuxBypass(bypass []string) []string {
	if len(bypass) == 0 {
		bypass = DefaultBypassDomains
	}
	seen := make(map[string]bool, len(bypass))
	out := make([]string, 0, len(bypass))
	add := func(v string) {
		clean := strings.TrimSpace(v)
		if clean == "" {
			return
		}
		key := strings.ToLower(clean)
		if seen[key] {
			return
		}
		seen[key] = true
		out = append(out, clean)
	}

	hasAll172 := true
	for octet := 16; octet <= 31; octet++ {
		want := fmt.Sprintf("172.%d.*", octet)
		found := false
		for _, entry := range bypass {
			if strings.EqualFold(strings.TrimSpace(entry), want) {
				found = true
				break
			}
		}
		if !found {
			hasAll172 = false
			break
		}
	}

	for _, raw := range bypass {
		entry := strings.TrimSpace(raw)
		if entry == "" || strings.EqualFold(entry, "<local>") {
			continue
		}
		switch strings.ToLower(entry) {
		case "127.*":
			add("127.0.0.0/8")
		case "10.*":
			add("10.0.0.0/8")
		case "169.254.*":
			add("169.254.0.0/16")
		case "192.168.*":
			add("192.168.0.0/16")
		default:
			if strings.HasPrefix(entry, "172.") && strings.HasSuffix(entry, ".*") {
				mid := strings.TrimSuffix(strings.TrimPrefix(entry, "172."), ".*")
				if oct, err := strconv.Atoi(mid); err == nil && oct >= 16 && oct <= 31 {
					if hasAll172 {
						add("172.16.0.0/12")
					} else {
						add(fmt.Sprintf("172.%d.0.0/16", oct))
					}
					continue
				}
			}
			if strings.HasPrefix(entry, "*") && !strings.HasPrefix(entry, "*.") && len(entry) > 1 {
				add("*." + strings.TrimPrefix(entry, "*"))
				continue
			}
			add(entry)
		}
	}
	return out
}

func formatGSettingsIgnoreHosts(entries []string) string {
	if len(entries) == 0 {
		return "[]"
	}
	quoted := make([]string, 0, len(entries))
	for _, entry := range entries {
		escaped := strings.ReplaceAll(entry, `\`, `\\`)
		escaped = strings.ReplaceAll(escaped, `'`, `\'`)
		quoted = append(quoted, "'"+escaped+"'")
	}
	return "[" + strings.Join(quoted, ", ") + "]"
}

func parseGSettingsStringArray(raw string) []string {
	s := strings.TrimSpace(raw)
	if s == "" || s == "@as []" || s == "[]" {
		return nil
	}
	if strings.HasPrefix(s, "[") && strings.HasSuffix(s, "]") {
		s = s[1 : len(s)-1]
	}
	var out []string
	var cur strings.Builder
	inQuote := byte(0)
	escaped := false
	for i := 0; i < len(s); i++ {
		ch := s[i]
		if escaped {
			cur.WriteByte(ch)
			escaped = false
			continue
		}
		if inQuote != 0 {
			if ch == '\\' {
				escaped = true
				continue
			}
			if ch == inQuote {
				out = append(out, cur.String())
				cur.Reset()
				inQuote = 0
				continue
			}
			cur.WriteByte(ch)
			continue
		}
		if ch == '\'' || ch == '"' {
			inQuote = ch
		}
	}
	return out
}

func unquoteGSettingsString(raw string) string {
	s := strings.TrimSpace(raw)
	if len(s) >= 2 && ((s[0] == '\'' && s[len(s)-1] == '\'') || (s[0] == '"' && s[len(s)-1] == '"')) {
		s = s[1 : len(s)-1]
		s = strings.ReplaceAll(s, `\'`, `'`)
		s = strings.ReplaceAll(s, `\"`, `"`)
		s = strings.ReplaceAll(s, `\\`, `\`)
	}
	return s
}

type gnomeProxyBackend struct {
	bin string
}

func (b *gnomeProxyBackend) Name() string { return "gnome" }

func (b *gnomeProxyBackend) get(ctx context.Context, schema, key string) (string, error) {
	out, err := exec.CommandContext(ctx, b.bin, "get", schema, key).CombinedOutput()
	if err != nil {
		return "", fmt.Errorf("gsettings get %s %s: %w (%s)", schema, key, err, strings.TrimSpace(string(out)))
	}
	return strings.TrimSpace(string(out)), nil
}

func (b *gnomeProxyBackend) set(ctx context.Context, schema, key, value string) error {
	if key == "host" && value == "" {
		value = "''" // GVariant empty string
	}
	out, err := exec.CommandContext(ctx, b.bin, "set", schema, key, value).CombinedOutput()
	if err != nil {
		return fmt.Errorf("gsettings set %s %s: %w (%s)", schema, key, err, strings.TrimSpace(string(out)))
	}
	return nil
}

func (b *gnomeProxyBackend) Read(ctx context.Context) (linuxProxyState, error) {
	modeRaw, err := b.get(ctx, "org.gnome.system.proxy", "mode")
	if err != nil {
		return linuxProxyState{}, err
	}
	mode := strings.ToLower(unquoteGSettingsString(modeRaw))
	switch mode {
	case "none", "manual", "auto":
	default:
		mode = "other"
	}
	readProto := func(sub string) (string, int, error) {
		schema := "org.gnome.system.proxy." + sub
		hostRaw, err := b.get(ctx, schema, "host")
		if err != nil {
			return "", 0, err
		}
		portRaw, err := b.get(ctx, schema, "port")
		if err != nil {
			return "", 0, err
		}
		port, _ := strconv.Atoi(strings.TrimSpace(portRaw))
		return strings.TrimSpace(unquoteGSettingsString(hostRaw)), port, nil
	}
	httpHost, httpPort, err := readProto("http")
	if err != nil {
		return linuxProxyState{}, err
	}
	httpsHost, httpsPort, err := readProto("https")
	if err != nil {
		return linuxProxyState{}, err
	}
	socksHost, socksPort, err := readProto("socks")
	if err != nil {
		return linuxProxyState{}, err
	}
	ignoreRaw, err := b.get(ctx, "org.gnome.system.proxy", "ignore-hosts")
	if err != nil {
		return linuxProxyState{}, err
	}
	pacRaw, _ := b.get(ctx, "org.gnome.system.proxy", "autoconfig-url")
	return linuxProxyState{
		Backend:       "gnome",
		Mode:          mode,
		HTTPHost:      httpHost,
		HTTPPort:      httpPort,
		HTTPSHost:     httpsHost,
		HTTPSPort:     httpsPort,
		SOCKSHost:     socksHost,
		SOCKSPort:     socksPort,
		IgnoreHosts:   parseGSettingsStringArray(ignoreRaw),
		AutoConfigURL: strings.TrimSpace(unquoteGSettingsString(pacRaw)),
	}, nil
}

func (b *gnomeProxyBackend) Apply(ctx context.Context, state linuxProxyState) error {
	mode := state.Mode
	if mode == "" {
		mode = "none"
	}
	// Switch off the managed endpoint before restoring inactive fields.
	if state.restoreManual && mode != "manual" {
		if err := b.set(ctx, "org.gnome.system.proxy", "mode", mode); err != nil {
			return err
		}
	}
	if mode == "manual" || state.restoreManual {
		if err := b.set(ctx, "org.gnome.system.proxy.http", "host", state.HTTPHost); err != nil {
			return err
		}
		if err := b.set(ctx, "org.gnome.system.proxy.http", "port", strconv.Itoa(state.HTTPPort)); err != nil {
			return err
		}
		if err := b.set(ctx, "org.gnome.system.proxy.https", "host", state.HTTPSHost); err != nil {
			return err
		}
		if err := b.set(ctx, "org.gnome.system.proxy.https", "port", strconv.Itoa(state.HTTPSPort)); err != nil {
			return err
		}
		if err := b.set(ctx, "org.gnome.system.proxy.socks", "host", state.SOCKSHost); err != nil {
			return err
		}
		if err := b.set(ctx, "org.gnome.system.proxy.socks", "port", strconv.Itoa(state.SOCKSPort)); err != nil {
			return err
		}
		if err := b.set(ctx, "org.gnome.system.proxy", "ignore-hosts", formatGSettingsIgnoreHosts(state.IgnoreHosts)); err != nil {
			return err
		}
		if mode != "manual" {
			return nil
		}
	} else if mode == "auto" && state.AutoConfigURL != "" {
		if err := b.set(ctx, "org.gnome.system.proxy", "autoconfig-url", state.AutoConfigURL); err != nil {
			return err
		}
	}
	return b.set(ctx, "org.gnome.system.proxy", "mode", mode)
}

type kdeProxyBackend struct {
	name     string
	readBin  string
	writeBin string
}

func (b *kdeProxyBackend) Name() string { return b.name }

const missingKDEKey = "__hacbox_unset__"

var kdeProxyKeys = []string{"httpProxy", "httpsProxy", "socksProxy", "NoProxyFor", "ReversedException", "ProxyType"}

func (b *kdeProxyBackend) readKey(ctx context.Context, key string) (string, error) {
	if b.readBin == "" {
		return readKDEConfigFileKey(key), nil
	}
	out, err := exec.CommandContext(ctx, b.readBin, "--file", "kioslaverc", "--group", "Proxy Settings", "--key", key, "--default", missingKDEKey).CombinedOutput()
	if err != nil {
		return "", fmt.Errorf("%s %s: %w (%s)", b.readBin, key, err, strings.TrimSpace(string(out)))
	}
	return strings.TrimSpace(string(out)), nil
}

func (b *kdeProxyBackend) writeKey(ctx context.Context, key, val string) error {
	return b.runWrite(ctx, key, "--", val)
}

func (b *kdeProxyBackend) runWrite(ctx context.Context, key string, args ...string) error {
	opts := []string{"--file", "kioslaverc", "--group", "Proxy Settings", "--key", key}
	out, err := exec.CommandContext(ctx, b.writeBin, append(opts, args...)...).CombinedOutput()
	if err != nil {
		return fmt.Errorf("%s %s: %w (%s)", b.writeBin, key, err, strings.TrimSpace(string(out)))
	}
	return nil
}

func readKDEConfigFileKey(key string) string {
	cfgDir, err := os.UserConfigDir()
	if err != nil || cfgDir == "" {
		return missingKDEKey
	}
	raw, err := os.ReadFile(filepath.Join(cfgDir, "kioslaverc"))
	if err != nil {
		return missingKDEKey
	}
	inGroup := false
	for _, line := range strings.Split(string(raw), "\n") {
		trim := strings.TrimSpace(line)
		if strings.HasPrefix(trim, "[") && strings.HasSuffix(trim, "]") {
			inGroup = trim == "[Proxy Settings]"
			continue
		}
		if !inGroup {
			continue
		}
		if k, v, ok := strings.Cut(trim, "="); ok && strings.TrimSpace(k) == key {
			return strings.TrimSpace(v)
		}
	}
	return missingKDEKey
}

func parseKDEProxyEndpoint(raw string) (string, int) {
	val := strings.TrimSpace(raw)
	if val == "" {
		return "", 0
	}
	// KDE accepts both "http://127.0.0.1:2080" and legacy "http://127.0.0.1 2080".
	if strings.Contains(val, " ") && !strings.Contains(val, "://") {
		fields := strings.Fields(val)
		if len(fields) == 2 {
			p, _ := strconv.Atoi(fields[1])
			return fields[0], p
		}
	}
	if fields := strings.Fields(val); len(fields) == 2 {
		if u, err := url.Parse(fields[0]); err == nil && u.Hostname() != "" {
			if p, err := strconv.Atoi(fields[1]); err == nil && p > 0 {
				return u.Hostname(), p
			}
		}
	}
	if !strings.Contains(val, "://") {
		if h, pStr, err := net.SplitHostPort(val); err == nil {
			p, _ := strconv.Atoi(pStr)
			return h, p
		}
		return "", 0
	}
	u, err := url.Parse(val)
	if err != nil || u.Hostname() == "" {
		return "", 0
	}
	p, _ := strconv.Atoi(u.Port())
	return u.Hostname(), p
}

func (b *kdeProxyBackend) Read(ctx context.Context) (linuxProxyState, error) {
	raw := make(map[string]string)
	for _, key := range kdeProxyKeys {
		value, err := b.readKey(ctx, key)
		if err != nil {
			return linuxProxyState{}, err
		}
		if value != missingKDEKey {
			raw[key] = value
		}
	}
	typeRaw := raw["ProxyType"]
	mode := "none"
	switch strings.TrimSpace(typeRaw) {
	case "", "0":
		mode = "none"
	case "1":
		mode = "manual"
	case "2", "3":
		mode = "auto"
	default:
		mode = "other"
	}
	httpRaw, httpsRaw, socksRaw := raw["httpProxy"], raw["httpsProxy"], raw["socksProxy"]
	noProxyRaw := raw["NoProxyFor"]
	pacRaw, _ := b.readKey(ctx, "Proxy Config Script")
	if pacRaw == missingKDEKey {
		pacRaw = ""
	}

	httpHost, httpPort := parseKDEProxyEndpoint(httpRaw)
	httpsHost, httpsPort := parseKDEProxyEndpoint(httpsRaw)
	socksHost, socksPort := parseKDEProxyEndpoint(socksRaw)

	var ignore []string
	if strings.TrimSpace(noProxyRaw) != "" {
		for _, part := range strings.Split(noProxyRaw, ",") {
			if t := strings.TrimSpace(part); t != "" {
				ignore = append(ignore, t)
			}
		}
	}
	return linuxProxyState{
		Backend:       b.name,
		KDE:           raw,
		Mode:          mode,
		HTTPHost:      httpHost,
		HTTPPort:      httpPort,
		HTTPSHost:     httpsHost,
		HTTPSPort:     httpsPort,
		SOCKSHost:     socksHost,
		SOCKSPort:     socksPort,
		IgnoreHosts:   ignore,
		AutoConfigURL: strings.TrimSpace(pacRaw),
	}, nil
}

func (b *kdeProxyBackend) Apply(ctx context.Context, state linuxProxyState) error {
	if state.restoreManual {
		for _, key := range kdeProxyKeys {
			value, exists := state.KDE[key]
			if !exists {
				if err := b.runWrite(ctx, key, "--delete"); err != nil {
					return err
				}
				continue
			}
			if err := b.writeKey(ctx, key, value); err != nil {
				return err
			}
		}
		notifyKDEProxyChanged()
		return nil
	}
	switch state.Mode {
	case "manual":
		httpVal := fmt.Sprintf("http://%s", net.JoinHostPort(state.HTTPHost, strconv.Itoa(state.HTTPPort)))
		httpsVal := fmt.Sprintf("http://%s", net.JoinHostPort(state.HTTPSHost, strconv.Itoa(state.HTTPSPort)))
		socksVal := fmt.Sprintf("socks://%s", net.JoinHostPort(state.SOCKSHost, strconv.Itoa(state.SOCKSPort)))
		if err := b.writeKey(ctx, "httpProxy", httpVal); err != nil {
			return err
		}
		if err := b.writeKey(ctx, "httpsProxy", httpsVal); err != nil {
			return err
		}
		if err := b.writeKey(ctx, "socksProxy", socksVal); err != nil {
			return err
		}
		if err := b.writeKey(ctx, "NoProxyFor", strings.Join(state.IgnoreHosts, ",")); err != nil {
			return err
		}
		if err := b.writeKey(ctx, "ReversedException", "false"); err != nil {
			return err
		}
		if err := b.writeKey(ctx, "ProxyType", "1"); err != nil {
			return err
		}
	case "auto":
		if state.AutoConfigURL != "" {
			if err := b.writeKey(ctx, "Proxy Config Script", state.AutoConfigURL); err != nil {
				return err
			}
		}
		if err := b.writeKey(ctx, "ProxyType", "2"); err != nil {
			return err
		}
	default:
		if err := b.writeKey(ctx, "ProxyType", "0"); err != nil {
			return err
		}
	}
	notifyKDEProxyChanged()
	return nil
}

func notifyKDEProxyChanged() {
	conn, err := dbus.SessionBusPrivate()
	if err != nil {
		return
	}
	defer conn.Close()
	if err := conn.Auth(nil); err != nil {
		return
	}
	if err := conn.Hello(); err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	_ = conn.Object("org.kde.KIO.Scheduler", "/KIO/Scheduler").CallWithContext(
		ctx,
		"org.kde.KIO.Scheduler.reparseSlaveConfiguration",
		0,
		"",
	).Err
}

func detectLinuxProxyBackend(ctx context.Context) (linuxProxyBackend, error) {
	desktop := strings.ToUpper(os.Getenv("XDG_CURRENT_DESKTOP"))
	isKDE := strings.Contains(desktop, "KDE") || strings.EqualFold(os.Getenv("KDE_FULL_SESSION"), "true")

	tryKDE := func() linuxProxyBackend {
		if w6, err := exec.LookPath("kwriteconfig6"); err == nil {
			r6, _ := exec.LookPath("kreadconfig6")
			return &kdeProxyBackend{name: "kde6", readBin: r6, writeBin: w6}
		}
		if w5, err := exec.LookPath("kwriteconfig5"); err == nil {
			r5, _ := exec.LookPath("kreadconfig5")
			return &kdeProxyBackend{name: "kde5", readBin: r5, writeBin: w5}
		}
		return nil
	}
	tryGNOME := func() linuxProxyBackend {
		bin, err := exec.LookPath("gsettings")
		if err != nil {
			return nil
		}
		probeCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
		defer cancel()
		out, err := exec.CommandContext(probeCtx, bin, "writable", "org.gnome.system.proxy", "mode").CombinedOutput()
		if err != nil || strings.TrimSpace(string(out)) != "true" {
			return nil
		}
		return &gnomeProxyBackend{bin: bin}
	}

	if isKDE {
		if b := tryKDE(); b != nil {
			return b, nil
		}
		if b := tryGNOME(); b != nil {
			return b, nil
		}
	} else {
		if b := tryGNOME(); b != nil {
			return b, nil
		}
		if b := tryKDE(); b != nil {
			return b, nil
		}
	}
	return nil, errors.New("no supported Linux desktop proxy backend detected (requires GNOME gsettings or KDE kwriteconfig5/6)")
}

func writeManagedProxyEnvFile(dataDir, target string, bypass []string) {
	dir := strings.TrimSpace(dataDir)
	if dir == "" {
		return
	}
	envPath := filepath.Join(dir, "proxy.env")
	if strings.TrimSpace(target) == "" {
		_ = os.Remove(envPath)
		return
	}
	httpURL := "http://" + target
	noProxy := strings.Join(normalizeLinuxBypass(bypass), ",")
	content := fmt.Sprintf(
		"# Managed by HacBox — source this file in shells that need explicit proxy env vars.\n"+
			"export http_proxy=%q\nexport https_proxy=%q\nexport all_proxy=%q\nexport no_proxy=%q\n"+
			"export HTTP_PROXY=%q\nexport HTTPS_PROXY=%q\nexport ALL_PROXY=%q\nexport NO_PROXY=%q\n",
		httpURL, httpURL, httpURL, noProxy,
		httpURL, httpURL, httpURL, noProxy,
	)
	_ = writeAtomicPrivateFile(envPath, []byte(content))
}

func Enable(host string, port int, bypass []string, _ string) error {
	ctx := context.Background()
	unlock, err := activeOwnDriver.lockCrossProc(ctx)
	if err != nil {
		return err
	}
	defer unlock()

	mu.Lock()
	defer mu.Unlock()

	if strings.TrimSpace(host) == "" {
		host = "127.0.0.1"
	}
	normBypass := normalizeLinuxBypass(bypass)
	serverStr := net.JoinHostPort(host, strconv.Itoa(port))

	prior, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return fmt.Errorf("read Linux desktop proxy before enable: %w", err)
	}
	commit, rollback, err := prepareOwnershipWriteAheadLocked(prior, serverStr, normBypass, false)
	if err != nil {
		return err
	}
	desired := linuxProxyState{
		Backend:     prior.Backend,
		Mode:        "manual",
		HTTPHost:    host,
		HTTPPort:    port,
		HTTPSHost:   host,
		HTTPSPort:   port,
		SOCKSHost:   host,
		SOCKSPort:   port,
		IgnoreHosts: normBypass,
	}
	if err := activeOwnDriver.applyState(ctx, desired); err != nil {
		rollback()
		return err
	}
	commit()
	activeServer = serverStr
	writeManagedProxyEnvFile(currentDataDir(), serverStr, normBypass)
	return nil
}

func Disable(_ string) error {
	ctx := context.Background()
	unlock, err := activeOwnDriver.lockCrossProc(ctx)
	if err != nil {
		return err
	}
	defer unlock()

	mu.Lock()
	defer mu.Unlock()
	return clearLocked(ctx, activeServer)
}

func Clear(_ string) error {
	ctx := context.Background()
	unlock, err := activeOwnDriver.lockCrossProc(ctx)
	if err != nil {
		return err
	}
	defer unlock()

	mu.Lock()
	defer mu.Unlock()
	return clearLocked(ctx, "")
}

func clearLocked(ctx context.Context, owner string) error {
	if err := restoreOrClearProxyLocked(ctx, owner); err != nil {
		return err
	}
	if owner == "" || activeServer == owner {
		activeServer = ""
	}
	writeManagedProxyEnvFile(currentDataDir(), "", nil)
	return nil
}

func IsActive() bool {
	mu.Lock()
	defer mu.Unlock()
	return activeServer != ""
}
