package parser

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

type ParsedProxy struct {
	Name   string
	Config model.ProxyConfig
}

func ParseShareLink(raw string) (*ParsedProxy, bool) {
	line := strings.TrimSpace(raw)
	if line == "" || strings.HasPrefix(line, "#") {
		return nil, false
	}
	lower := strings.ToLower(line)
	switch {
	case strings.HasPrefix(lower, "vless://"):
		return parseVless(line)
	case strings.HasPrefix(lower, "vmess://"):
		return parseVmess(line)
	case strings.HasPrefix(lower, "ss://"):
		return parseShadowsocks(line)
	case strings.HasPrefix(lower, "trojan://"):
		return parseTrojan(line)
	case strings.HasPrefix(lower, "hysteria2://"), strings.HasPrefix(lower, "hy2://"):
		return parseHysteria2(line)
	case strings.HasPrefix(lower, "hysteria://"), strings.HasPrefix(lower, "hy://"):
		return parseHysteria(line)
	case strings.HasPrefix(lower, "tuic://"):
		return parseTuic(line)
	case strings.HasPrefix(lower, "anytls://"):
		return parseAnyTLS(line)
	case strings.HasPrefix(lower, "shadowtls://"):
		return parseShadowTLS(line)
	case strings.HasPrefix(lower, "ssh://"):
		return parseSSH(line)
	case strings.HasPrefix(lower, "snell://"):
		return parseSnell(line)
	case strings.HasPrefix(lower, "wireguard://"), strings.HasPrefix(lower, "wg://"):
		return parseWireGuard(line)
	case strings.HasPrefix(lower, "naive+https://"), strings.HasPrefix(lower, "naive+quic://"), strings.HasPrefix(lower, "naive://"):
		return parseNaive(line)
	case strings.HasPrefix(lower, "ssr://"):
		return parseShadowsocksR(line)
	case strings.HasPrefix(lower, "juicity://"):
		return parseJuicity(line)
	case strings.HasPrefix(lower, "mierus://"), strings.HasPrefix(lower, "mieru://"):
		return parseMieru(line)
	case strings.HasPrefix(lower, "trusttunnel://"), strings.HasPrefix(lower, "tt://"):
		return parseTrustTunnel(line)
	case strings.HasPrefix(lower, "masque://"):
		return parseMasque(line)
	case strings.HasPrefix(lower, "openvpn://"), strings.HasPrefix(lower, "ovpn://"):
		return parseOpenVPNLink(line)
	case strings.HasPrefix(lower, "socks5://"), strings.HasPrefix(lower, "socks5h://"), strings.HasPrefix(lower, "socks4a://"), strings.HasPrefix(lower, "socks4://"), strings.HasPrefix(lower, "socks://"):
		return parseSocks(line)
	case strings.HasPrefix(lower, "http://"), strings.HasPrefix(lower, "https://"):
		// Only treat as proxy link if it has credentials or an explicit non-default port and no subscription path
		return parseHttpProxy(line)
	default:
		return nil, false
	}
}

func parseVless(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	uuid := ""
	if u.User != nil {
		uuid = u.User.Username()
	}
	if uuid == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	sec := strings.ToLower(q.Get("security"))
	isReality := sec == "reality"
	isTls := sec == "tls" || sec == "xtls" || isReality
	transport := normalizeTransport(firstNonEmpty(q.Get("type"), q.Get("net"), q.Get("network"), "tcp"))
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("VLESS %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolVLESS
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.UUID = uuid
	cfg.Flow = normalizeVlessFlow(q.Get("flow"))
	cfg.PacketEncoding = firstNonEmpty(q.Get("packetEncoding"), "xudp")
	cfg.Transport = transport
	cfg.TransportPath = q.Get("path")
	cfg.TransportHost = q.Get("host")
	cfg.GrpcServiceName = firstNonEmpty(q.Get("serviceName"), q.Get("service_name"))
	cfg.XhttpMode = q.Get("mode")
	cfg.XhttpExtra = q.Get("extra")
	cfg.TlsEnabled = isTls
	cfg.Sni = firstNonEmpty(q.Get("sni"), q.Get("peer"))
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	cfg.RealityEnabled = isReality
	cfg.RealityPublicKey = firstNonEmpty(q.Get("pbk"), q.Get("publicKey"))
	cfg.RealityShortId = firstNonEmpty(q.Get("sid"), q.Get("shortId"))
	if ech := strings.TrimSpace(q.Get("ech")); ech != "" {
		cfg.EchEnabled = true
		cfg.EchConfig = ech
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseVmess(line string) (*ParsedProxy, bool) {
	body := strings.TrimSpace(line[len("vmess://"):])
	if decoded, err := decodeBase64Flexible(body); err == nil && strings.HasPrefix(strings.TrimSpace(decoded), "{") {
		var obj map[string]any
		if err := json.Unmarshal([]byte(decoded), &obj); err != nil {
			return nil, false
		}
		server := strVal(obj["add"])
		uuid := strVal(obj["id"])
		port := intVal(obj["port"], 443)
		if server == "" || uuid == "" {
			return nil, false
		}
		tlsRaw := strings.ToLower(strVal(obj["tls"]))
		isReality := tlsRaw == "reality"
		isTls := isReality || tlsRaw == "tls" || tlsRaw == "1" || tlsRaw == "true"
		name := strVal(obj["ps"])
		if name == "" {
			name = fmt.Sprintf("VMess %s:%d", server, port)
		}
		cfg := model.DefaultProxyConfig()
		cfg.Protocol = model.ProtocolVMESS
		cfg.Server = server
		cfg.ServerPort = port
		cfg.UUID = uuid
		cfg.AlterID = intVal(obj["aid"], 0)
		cfg.Security = firstNonEmpty(strVal(obj["scy"]), strVal(obj["security"]), "auto")
		cfg.Transport = normalizeTransport(firstNonEmpty(strVal(obj["net"]), "tcp"))
		cfg.TransportPath = strVal(obj["path"])
		cfg.TransportHost = strVal(obj["host"])
		if cfg.Transport == "grpc" {
			cfg.GrpcServiceName = firstNonEmpty(strVal(obj["path"]), strVal(obj["serviceName"]))
		}
		cfg.XhttpMode = strVal(obj["mode"])
		cfg.XhttpExtra = jsonOrStringVal(obj["extra"])
		cfg.TlsEnabled = isTls
		cfg.Sni = firstNonEmpty(strVal(obj["sni"]), strVal(obj["host"]))
		cfg.Alpn = splitCSV(strVal(obj["alpn"]))
		cfg.UtlsFingerprint = strVal(obj["fp"])
		if isReality {
			cfg.RealityEnabled = true
			cfg.RealityPublicKey = strVal(obj["pbk"])
			cfg.RealityShortId = strVal(obj["sid"])
		}
		cfg.AllowInsecure = resolveAllowInsecure(strVal(obj["skip-cert-verify"]), strVal(obj["allowInsecure"]), strVal(obj["insecure"]), strVal(obj["allow_insecure"]))
		if ech := strings.TrimSpace(strVal(obj["ech"])); ech != "" {
			cfg.EchEnabled = true
			cfg.EchConfig = ech
		}
		return &ParsedProxy{Name: name, Config: cfg}, true
	}
	// Fallback URI-style vmess://uuid@host:port
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" || u.User == nil {
		return nil, false
	}
	q := u.Query()
	port := parsePortOrDefault(u.Port(), 443)
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("VMess %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolVMESS
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.UUID = u.User.Username()
	cfg.Security = firstNonEmpty(q.Get("encryption"), "auto")
	cfg.Transport = normalizeTransport(firstNonEmpty(q.Get("type"), q.Get("net"), q.Get("network"), "tcp"))
	cfg.TransportPath = q.Get("path")
	cfg.TransportHost = q.Get("host")
	cfg.GrpcServiceName = firstNonEmpty(q.Get("serviceName"), q.Get("service_name"))
	cfg.XhttpMode = q.Get("mode")
	cfg.XhttpExtra = q.Get("extra")
	isReality := strings.EqualFold(q.Get("security"), "reality") || strings.EqualFold(q.Get("tls"), "reality")
	cfg.TlsEnabled = isReality || strings.EqualFold(q.Get("tls"), "tls") || isTruthy(q.Get("tls")) || strings.EqualFold(q.Get("security"), "tls")
	cfg.Sni = q.Get("sni")
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	if isReality {
		cfg.RealityEnabled = true
		cfg.RealityPublicKey = q.Get("pbk")
		cfg.RealityShortId = q.Get("sid")
	}
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	if ech := strings.TrimSpace(q.Get("ech")); ech != "" {
		cfg.EchEnabled = true
		cfg.EchConfig = ech
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseShadowsocks(line string) (*ParsedProxy, bool) {
	rest := strings.TrimSpace(line[len("ss://"):])
	name := ""
	if idx := strings.IndexByte(rest, '#'); idx >= 0 {
		name = percentDecode(rest[idx+1:])
		rest = rest[:idx]
	}
	rawQuery := ""
	if idx := strings.IndexByte(rest, '?'); idx >= 0 {
		rawQuery = rest[idx+1:]
		rest = rest[:idx]
	}
	var method, password, host string
	var port int

	if at := strings.LastIndexByte(rest, '@'); at >= 0 {
		userPart := rest[:at]
		hostPort := rest[at+1:]
		if !strings.Contains(userPart, ":") {
			if dec, err := decodeBase64Flexible(userPart); err == nil {
				userPart = dec
			}
		} else {
			userPart = percentDecode(userPart)
		}
		m, p, ok := strings.Cut(userPart, ":")
		if !ok {
			return nil, false
		}
		method, password = m, p
		h, pStr, err := splitHostPort(hostPort)
		if err != nil {
			return nil, false
		}
		host = h
		port = parsePortOrDefault(pStr, 8388)
	} else {
		dec, err := decodeBase64Flexible(rest)
		if err != nil {
			return nil, false
		}
		at := strings.LastIndexByte(dec, '@')
		if at < 0 {
			return nil, false
		}
		m, p, ok := strings.Cut(dec[:at], ":")
		if !ok {
			return nil, false
		}
		method, password = m, p
		h, pStr, err := splitHostPort(dec[at+1:])
		if err != nil {
			return nil, false
		}
		host = h
		port = parsePortOrDefault(pStr, 8388)
	}
	if host == "" || method == "" {
		return nil, false
	}
	if name == "" {
		name = fmt.Sprintf("SS %s:%d", host, port)
	}
	q, _ := url.ParseQuery(rawQuery)
	pluginStr := q.Get("plugin")
	plugin, pluginOpts := "", ""
	if pluginStr != "" {
		plugin, pluginOpts, _ = strings.Cut(pluginStr, ";")
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolShadowsocks
	cfg.Server = host
	cfg.ServerPort = port
	cfg.Method = normalizeSsCipher(method)
	cfg.Password = password
	cfg.Plugin = plugin
	cfg.PluginOpts = pluginOpts
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseTrojan(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" || u.User == nil {
		return nil, false
	}
	pass := u.User.Username()
	if p, ok := u.User.Password(); ok && p != "" {
		pass = pass + ":" + p
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("Trojan %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolTrojan
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Password = pass
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), q.Get("peer"))
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	cfg.Transport = normalizeTransport(firstNonEmpty(q.Get("type"), q.Get("net"), q.Get("network"), "tcp"))
	cfg.TransportPath = q.Get("path")
	cfg.TransportHost = q.Get("host")
	cfg.GrpcServiceName = firstNonEmpty(q.Get("serviceName"), q.Get("service_name"))
	cfg.XhttpMode = q.Get("mode")
	cfg.XhttpExtra = q.Get("extra")
	if strings.EqualFold(q.Get("security"), "reality") {
		cfg.RealityEnabled = true
		cfg.RealityPublicKey = q.Get("pbk")
		cfg.RealityShortId = q.Get("sid")
	}
	if ech := strings.TrimSpace(q.Get("ech")); ech != "" {
		cfg.EchEnabled = true
		cfg.EchConfig = ech
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseHysteria2(line string) (*ParsedProxy, bool) {
	norm := line
	if strings.HasPrefix(strings.ToLower(norm), "hy2://") {
		norm = "hysteria2://" + norm[len("hy2://"):]
	}
	u, err := url.Parse(norm)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	pass := ""
	if u.User != nil {
		pass = u.User.Username()
		if p, ok := u.User.Password(); ok && p != "" {
			pass = pass + ":" + p
		}
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("HY2 %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolHysteria2
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Password = pass
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), q.Get("peer"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("insecure"), q.Get("allowInsecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.ObfsType = q.Get("obfs")
	cfg.ObfsPassword = q.Get("obfs-password")
	cfg.UpMbps = parseMbps(firstNonEmpty(q.Get("upmbps"), q.Get("up")))
	cfg.DownMbps = parseMbps(firstNonEmpty(q.Get("downmbps"), q.Get("down")))
	if mp := firstNonEmpty(q.Get("mport"), q.Get("ports")); mp != "" {
		cfg.ServerPorts = splitCSV(mp)
	}
	cfg.HopInterval = firstNonEmpty(q.Get("hop-interval"), q.Get("hop_interval"))
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseHysteria(line string) (*ParsedProxy, bool) {
	norm := line
	if strings.HasPrefix(strings.ToLower(norm), "hy://") {
		norm = "hysteria://" + norm[len("hy://"):]
	}
	u, err := url.Parse(norm)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	auth := firstNonEmpty(q.Get("auth"), q.Get("auth_str"), q.Get("password"))
	if auth == "" && u.User != nil {
		auth = u.User.Username()
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("HY1 %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolHysteria
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Password = auth
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("peer"), q.Get("sni"))
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("insecure"), q.Get("allowInsecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.ObfsType = q.Get("obfs")
	cfg.ObfsPassword = firstNonEmpty(q.Get("obfsParam"), q.Get("obfs-password"))
	cfg.UpMbps = parseMbps(firstNonEmpty(q.Get("upmbps"), q.Get("up")))
	cfg.DownMbps = parseMbps(firstNonEmpty(q.Get("downmbps"), q.Get("down")))
	if cfg.UpMbps <= 0 {
		cfg.UpMbps = 50
	}
	if cfg.DownMbps <= 0 {
		cfg.DownMbps = 100
	}
	if mp := firstNonEmpty(q.Get("mport"), q.Get("ports")); mp != "" {
		cfg.ServerPorts = splitCSV(mp)
	}
	cfg.HopInterval = firstNonEmpty(q.Get("hop-interval"), q.Get("hop_interval"))
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseAnyTLS(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	pass := ""
	if u.User != nil {
		pass = u.User.Username()
		if p, ok := u.User.Password(); ok && p != "" {
			pass = pass + ":" + p
		}
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("AnyTLS %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolAnyTLS
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Password = pass
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), q.Get("peer"))
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("insecure"), q.Get("allowInsecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	cfg.IdleSessionCheckInterval = firstNonEmpty(q.Get("idle_session_check_interval"), q.Get("idle-session-check-interval"))
	cfg.IdleSessionTimeout = firstNonEmpty(q.Get("idle_session_timeout"), q.Get("idle-session-timeout"))
	cfg.MinIdleSession = intVal(firstNonEmpty(q.Get("min_idle_session"), q.Get("min-idle-session")), 0)
	if pbk := q.Get("pbk"); pbk != "" {
		cfg.RealityEnabled = true
		cfg.RealityPublicKey = pbk
		cfg.RealityShortId = q.Get("sid")
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseShadowTLS(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	ver := intVal(firstNonEmpty(q.Get("version"), q.Get("v")), 3)
	pass := firstNonEmpty(q.Get("password"), q.Get("pass"))
	sni := firstNonEmpty(q.Get("sni"), q.Get("host"), q.Get("peer"))
	if u.User != nil {
		rawUser := u.User.Username()
		if p, ok := u.User.Password(); ok && p != "" {
			rawUser = rawUser + ":" + p
		}
		if decoded, decErr := decodeBase64Flexible(rawUser); decErr == nil && strings.HasPrefix(strings.TrimSpace(decoded), "{") {
			var obj map[string]any
			if json.Unmarshal([]byte(decoded), &obj) == nil {
				if v := intVal(obj["version"], 0); v >= 1 && v <= 3 {
					ver = v
				}
				if p := strVal(obj["password"]); p != "" {
					pass = p
				}
				if h := firstNonEmpty(strVal(obj["host"]), strVal(obj["sni"])); h != "" && sni == "" {
					sni = h
				}
			}
		} else if pass == "" {
			pass = rawUser
		}
	}
	if ver < 1 || ver > 3 {
		ver = 3
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("ShadowTLS %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolShadowTLS
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.ProtocolVersion = ver
	cfg.Password = pass
	cfg.TlsEnabled = true
	cfg.Sni = sni
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("insecure"), q.Get("allowInsecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseSSH(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 22)
	q := u.Query()
	user := "root"
	pass := ""
	if u.User != nil {
		if un := u.User.Username(); un != "" {
			user = un
		}
		pass, _ = u.User.Password()
	}
	if p := q.Get("password"); p != "" && pass == "" {
		pass = p
	}
	pk := firstNonEmpty(q.Get("pk"), q.Get("private_key"), q.Get("private-key"))
	if pk != "" && !strings.Contains(pk, "PRIVATE KEY") {
		if decoded, decErr := decodeBase64Flexible(pk); decErr == nil && strings.Contains(decoded, "PRIVATE KEY") {
			pk = decoded
		}
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("SSH %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolSSH
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Username = user
	cfg.Password = pass
	cfg.SshPrivateKey = pk
	cfg.SshPrivateKeyPassphrase = firstNonEmpty(q.Get("passphrase"), q.Get("private_key_passphrase"))
	cfg.SshHostKey = splitCSV(firstNonEmpty(q.Get("hk"), q.Get("host_key")))
	cfg.SshClientVersion = firstNonEmpty(q.Get("client_version"), q.Get("client-version"))
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseSnell(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	psk := firstNonEmpty(q.Get("psk"), q.Get("password"))
	if psk == "" && u.User != nil {
		psk = u.User.Username()
		if p, ok := u.User.Password(); ok && p != "" {
			psk = psk + ":" + p
		}
	}
	ver := 4
	if intVal(firstNonEmpty(q.Get("version"), q.Get("v")), 4) == 6 {
		ver = 6
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("Snell %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolSnell
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.ProtocolVersion = ver
	cfg.Password = psk
	cfg.SnellUserKey = firstNonEmpty(q.Get("userkey"), q.Get("user_key"))
	cfg.SnellReuse = isTruthy(q.Get("reuse"))
	cfg.ObfsType = firstNonEmpty(q.Get("obfs"), q.Get("obfs_mode"), q.Get("obfs-mode"))
	cfg.TransportHost = firstNonEmpty(q.Get("obfs-host"), q.Get("obfs_host"), q.Get("host"))
	cfg.SnellMode = q.Get("mode")
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseTuic(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" || u.User == nil {
		return nil, false
	}
	uuid := u.User.Username()
	pass, _ := u.User.Password()
	port := parsePortOrDefault(u.Port(), 443)
	q := u.Query()
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("TUIC %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolTUIC
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.UUID = uuid
	cfg.Password = pass
	cfg.TlsEnabled = true
	cfg.Sni = q.Get("sni")
	cfg.Alpn = splitCSV(q.Get("alpn"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allow_insecure"), q.Get("insecure"), q.Get("allowInsecure"), q.Get("skip-cert-verify"))
	cfg.CongestionControl = firstNonEmpty(q.Get("congestion_control"), "bbr")
	cfg.UdpRelayMode = firstNonEmpty(q.Get("udp_relay_mode"), "native")
	cfg.ZeroRttHandshake = isTruthy(q.Get("reduce_rtt"))
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseWireGuard(line string) (*ParsedProxy, bool) {
	norm := line
	if strings.HasPrefix(strings.ToLower(norm), "wg://") {
		norm = "wireguard://" + norm[len("wg://"):]
	}
	u, err := url.Parse(norm)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	priv := ""
	if u.User != nil {
		priv = u.User.Username()
	}
	port := parsePortOrDefault(u.Port(), 51820)
	q := u.Query()
	if priv == "" {
		priv = q.Get("privatekey")
	}
	pub := firstNonEmpty(q.Get("publickey"), q.Get("peer_public_key"))
	if priv == "" || pub == "" {
		return nil, false
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("WG %s:%d", u.Hostname(), port)
	}
	addrs := splitCSV(firstNonEmpty(q.Get("address"), q.Get("ip")))
	if len(addrs) == 0 {
		addrs = []string{"10.0.0.2/32"}
	}
	var reserved []int
	for _, tok := range splitCSV(q.Get("reserved")) {
		if n, err := strconv.Atoi(tok); err == nil {
			reserved = append(reserved, n)
		}
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolWireGuard
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.WgPrivateKey = priv
	cfg.WgPeerPublicKey = pub
	cfg.WgPreSharedKey = firstNonEmpty(q.Get("presharedkey"), q.Get("psk"))
	cfg.WgLocalAddresses = addrs
	cfg.WgReserved = reserved
	if mtu, err := strconv.Atoi(q.Get("mtu")); err == nil && mtu >= 1280 {
		cfg.WgMtu = mtu
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseNaive(line string) (*ParsedProxy, bool) {
	lower := strings.ToLower(line)
	isQuic := strings.HasPrefix(lower, "naive+quic://")
	normalized := line
	switch {
	case strings.HasPrefix(lower, "naive+https://"):
		normalized = "https://" + line[len("naive+https://"):]
	case strings.HasPrefix(lower, "naive+quic://"):
		normalized = "https://" + line[len("naive+quic://"):]
	case strings.HasPrefix(lower, "naive://"):
		normalized = "https://" + line[len("naive://"):]
	}
	u, err := url.Parse(normalized)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 443)
	user, pass := "", ""
	if u.User != nil {
		user = u.User.Username()
		pass, _ = u.User.Password()
	}
	q := u.Query()
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("Naive %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolNaive
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Username = user
	cfg.Password = pass
	cfg.NaiveQuic = isQuic || isTruthy(q.Get("quic"))
	cfg.NaiveUot = !strings.EqualFold(q.Get("uot"), "0") && !strings.EqualFold(q.Get("uot"), "false")
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), q.Get("peer"), u.Hostname())
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("insecure"), q.Get("allowInsecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	if ech := strings.TrimSpace(q.Get("ech")); ech != "" {
		cfg.EchEnabled = true
		cfg.EchConfig = ech
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseSocks(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	port := parsePortOrDefault(u.Port(), 1080)
	user, pass := "", ""
	if u.User != nil {
		user = u.User.Username()
		pass, _ = u.User.Password()
		if pass == "" && !strings.Contains(user, ":") {
			if dec, err := decodeBase64Flexible(user); err == nil && strings.Contains(dec, ":") {
				user, pass, _ = strings.Cut(dec, ":")
			}
		}
	}
	ver := "5"
	switch strings.ToLower(u.Scheme) {
	case "socks4":
		ver = "4"
	case "socks4a":
		ver = "4a"
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("SOCKS%s %s:%d", ver, u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolSOCKS5
	cfg.SocksVersion = ver
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Username = user
	cfg.Password = pass
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseHttpProxy(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	// Do not accidentally misclassify subscription URLs as HTTP proxies
	if (u.Path != "" && u.Path != "/") || u.RawQuery != "" {
		return nil, false
	}
	if u.User == nil && u.Port() == "" {
		return nil, false
	}
	isHttps := strings.EqualFold(u.Scheme, "https")
	port := parsePortOrDefault(u.Port(), map[bool]int{true: 443, false: 8080}[isHttps])
	user, pass := "", ""
	if u.User != nil {
		user = u.User.Username()
		pass, _ = u.User.Password()
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("HTTP %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolHTTP
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Username = user
	cfg.Password = pass
	cfg.TlsEnabled = isHttps
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseShadowsocksR(line string) (*ParsedProxy, bool) {
	rawBody := strings.TrimSpace(line[len("ssr://"):])
	decoded, err := decodeBase64Flexible(rawBody)
	if err != nil || decoded == "" {
		return nil, false
	}
	mainPart := decoded
	queryPart := ""
	if idx := strings.Index(decoded, "/?"); idx >= 0 {
		mainPart = decoded[:idx]
		queryPart = decoded[idx+2:]
	} else if idx := strings.Index(decoded, "?"); idx >= 0 {
		mainPart = decoded[:idx]
		queryPart = decoded[idx+1:]
	}
	// Format: server:port:protocol:method:obfs:base64(password)
	// Handle IPv6 addresses by splitting from the right (5 colons).
	parts := make([]string, 6)
	rem := mainPart
	for i := 5; i >= 1; i-- {
		idx := strings.LastIndex(rem, ":")
		if idx < 0 {
			return nil, false
		}
		parts[i] = rem[idx+1:]
		rem = rem[:idx]
	}
	parts[0] = strings.Trim(rem, "[]")
	server := strings.TrimSpace(parts[0])
	port := parsePortOrDefault(parts[1], 0)
	if server == "" || port <= 0 {
		return nil, false
	}
	pass, err := decodeBase64Flexible(parts[5])
	if err != nil {
		pass = parts[5]
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolShadowsocksR
	cfg.Server = server
	cfg.ServerPort = port
	cfg.SsrProtocol = firstNonEmpty(parts[2], "origin")
	cfg.Method = firstNonEmpty(parts[3], "aes-256-cfb")
	cfg.SsrObfs = firstNonEmpty(parts[4], "plain")
	cfg.Password = pass

	name := ""
	if queryPart != "" {
		if q, err := url.ParseQuery(queryPart); err == nil {
			if op := q.Get("obfsparam"); op != "" {
				if d, err := decodeBase64Flexible(op); err == nil {
					cfg.SsrObfsParam = d
				} else {
					cfg.SsrObfsParam = op
				}
			}
			if pp := q.Get("protoparam"); pp != "" {
				if d, err := decodeBase64Flexible(pp); err == nil {
					cfg.SsrProtocolParam = d
				} else {
					cfg.SsrProtocolParam = pp
				}
			}
			if remStr := q.Get("remarks"); remStr != "" {
				if d, err := decodeBase64Flexible(remStr); err == nil {
					name = strings.TrimSpace(d)
				} else {
					name = strings.TrimSpace(remStr)
				}
			}
		}
	}
	if name == "" {
		name = fmt.Sprintf("SSR %s:%d", server, port)
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseJuicity(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" || u.User == nil {
		return nil, false
	}
	uuid := percentDecode(u.User.Username())
	pass, _ := u.User.Password()
	pass = percentDecode(pass)
	if uuid == "" {
		return nil, false
	}
	q := u.Query()
	port := parsePortOrDefault(u.Port(), 443)
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("Juicity %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolJuicity
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.UUID = uuid
	cfg.Password = pass
	cfg.CongestionControl = firstNonEmpty(q.Get("congestion_control"), q.Get("cc"), "bbr")
	cfg.JuicityPinnedCertSha256 = firstNonEmpty(q.Get("pinned_certchain_sha256"), q.Get("pin"))
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), u.Hostname())
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	if alpn := splitCSV(q.Get("alpn")); len(alpn) > 0 {
		cfg.Alpn = alpn
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseMieru(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" || u.User == nil {
		return nil, false
	}
	user := percentDecode(u.User.Username())
	pass, _ := u.User.Password()
	pass = percentDecode(pass)
	if user == "" || pass == "" {
		return nil, false
	}
	q := u.Query()
	portStr := firstNonEmpty(q.Get("port"), u.Port())
	port := 0
	portRange := firstNonEmpty(q.Get("port-range"), q.Get("port_range"))
	if portRange == "" && strings.Contains(portStr, "-") {
		portRange = strings.TrimSpace(portStr)
	}
	if portRange != "" {
		port = parseFirstPortFromPortsSpec(portRange)
	} else {
		port = parsePortOrDefault(portStr, 0)
	}
	if port <= 0 {
		return nil, false
	}
	transport := strings.ToUpper(firstNonEmpty(q.Get("protocol"), q.Get("transport"), "TCP"))
	if transport != "UDP" {
		transport = "TCP"
	}
	name := firstNonEmpty(percentDecode(u.Fragment), q.Get("profile"), fmt.Sprintf("Mieru %s:%d", u.Hostname(), port))
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolMieru
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.MieruPortRange = portRange
	cfg.MieruTransport = transport
	cfg.Username = user
	cfg.Password = pass
	cfg.MieruMultiplexing = firstNonEmpty(q.Get("multiplexing"), q.Get("mux"))
	cfg.MieruHandshakeMode = firstNonEmpty(q.Get("handshake-mode"), q.Get("handshake_mode"))
	cfg.MieruTrafficPattern = firstNonEmpty(q.Get("traffic-pattern"), q.Get("traffic_pattern"))
	if mtu, err := strconv.Atoi(q.Get("mtu")); err == nil && mtu >= 576 {
		cfg.MieruMtu = mtu
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseTrustTunnel(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	user, pass := "", ""
	if u.User != nil {
		user = percentDecode(u.User.Username())
		pass, _ = u.User.Password()
		pass = percentDecode(pass)
	}
	q := u.Query()
	port := parsePortOrDefault(u.Port(), 443)
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("TrustTunnel %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolTrustTunnel
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Username = user
	cfg.Password = pass
	cfg.TrustTunnelQuic = isTruthy(q.Get("quic")) || strings.EqualFold(q.Get("protocol"), "http3") || strings.EqualFold(q.Get("protocol"), "h3")
	cfg.TrustTunnelHealthCheck = isTruthy(firstNonEmpty(q.Get("health_check"), q.Get("health-check")))
	cfg.CongestionControl = firstNonEmpty(q.Get("congestion_control"), q.Get("cc"), "bbr")
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), u.Hostname())
	cfg.UtlsFingerprint = firstNonEmpty(q.Get("fp"), q.Get("fingerprint"))
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	if alpn := splitCSV(q.Get("alpn")); len(alpn) > 0 {
		cfg.Alpn = alpn
	}
	if ech := strings.TrimSpace(q.Get("ech")); ech != "" {
		cfg.EchEnabled = true
		cfg.EchConfig = ech
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseMasque(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	q := u.Query()
	port := parsePortOrDefault(u.Port(), 2408)
	priv := firstNonEmpty(q.Get("private_key"), q.Get("private-key"))
	if priv == "" && u.User != nil {
		priv = percentDecode(u.User.Username())
	}
	pub := firstNonEmpty(q.Get("public_key"), q.Get("public-key"))
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("MASQUE %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolMasque
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.MasquePrivateKey = priv
	cfg.MasquePublicKey = pub
	if addrs := splitCSV(firstNonEmpty(q.Get("address"), q.Get("local_address"))); len(addrs) > 0 {
		cfg.MasqueLocalAddresses = addrs
	} else {
		cfg.MasqueLocalAddresses = []string{"172.16.0.2/32"}
	}
	cfg.MasqueUri = firstNonEmpty(q.Get("uri"), "https://cloudflareaccess.com")
	if mtu, err := strconv.Atoi(q.Get("mtu")); err == nil && mtu >= 1200 {
		cfg.MasqueMtu = mtu
	} else {
		cfg.MasqueMtu = 1280
	}
	cfg.CongestionControl = firstNonEmpty(q.Get("congestion_control"), q.Get("cc"), "bbr")
	cfg.TlsEnabled = true
	cfg.Sni = firstNonEmpty(q.Get("sni"), u.Hostname())
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func parseOpenVPNLink(line string) (*ParsedProxy, bool) {
	u, err := url.Parse(line)
	if err != nil || u.Hostname() == "" {
		return nil, false
	}
	q := u.Query()
	port := parsePortOrDefault(u.Port(), 1194)
	user, pass := "", ""
	if u.User != nil {
		user = percentDecode(u.User.Username())
		pass, _ = u.User.Password()
		pass = percentDecode(pass)
	}
	decodePEM := func(raw string) string {
		raw = strings.TrimSpace(raw)
		if raw == "" {
			return ""
		}
		if strings.Contains(raw, "-----BEGIN") {
			return raw
		}
		if dec, err := decodeBase64Flexible(raw); err == nil && strings.TrimSpace(dec) != "" {
			return dec
		}
		return raw
	}
	name := percentDecode(u.Fragment)
	if name == "" {
		name = fmt.Sprintf("OpenVPN %s:%d", u.Hostname(), port)
	}
	cfg := model.DefaultProxyConfig()
	cfg.Protocol = model.ProtocolOpenVPN
	cfg.Server = u.Hostname()
	cfg.ServerPort = port
	cfg.Username = user
	cfg.Password = pass
	cfg.OvpnMode = firstNonEmpty(q.Get("mode"), "tls")
	cfg.OvpnNetwork = firstNonEmpty(q.Get("network"), q.Get("proto"), "udp")
	cfg.Sni = q.Get("sni")
	cfg.AllowInsecure = resolveAllowInsecure(q.Get("allowInsecure"), q.Get("insecure"), q.Get("allow_insecure"), q.Get("skip-cert-verify"))
	cfg.OvpnCaCert = decodePEM(q.Get("ca"))
	cfg.OvpnClientCert = decodePEM(q.Get("cert"))
	cfg.OvpnClientKey = decodePEM(q.Get("key"))
	cfg.OvpnStaticKey = decodePEM(q.Get("static_key"))
	cfg.OvpnTlsCryptType = firstNonEmpty(q.Get("tls_crypt_type"), q.Get("wrap_type"))
	cfg.OvpnTlsCryptKey = decodePEM(firstNonEmpty(q.Get("tls_crypt"), q.Get("tls_auth")))
	if cfg.OvpnTlsCryptKey != "" && cfg.OvpnTlsCryptType == "" {
		if q.Get("tls_auth") != "" {
			cfg.OvpnTlsCryptType = "tls_auth"
		} else {
			cfg.OvpnTlsCryptType = "tls_crypt"
		}
	}
	cfg.OvpnKeyDirection = q.Get("key_direction")
	cfg.OvpnCipher = q.Get("cipher")
	if dcs := splitCSV(q.Get("data_ciphers")); len(dcs) > 0 {
		cfg.OvpnDataCiphers = dcs
	}
	cfg.OvpnAuth = q.Get("auth")
	if addrs := splitCSV(q.Get("address")); len(addrs) > 0 {
		cfg.OvpnLocalAddresses = addrs
	}
	if mtu, err := strconv.Atoi(q.Get("mtu")); err == nil && mtu >= 576 {
		cfg.OvpnMtu = mtu
	}
	return &ParsedProxy{Name: name, Config: cfg}, true
}

func ExportShareLink(name string, c model.ProxyConfig) string {
	frag := "#" + url.QueryEscape(name)
	hostPort := net.JoinHostPort(c.Server, strconv.Itoa(c.ServerPort))
	switch c.Protocol {
	case model.ProtocolVLESS:
		q := url.Values{}
		if c.Transport != "" && c.Transport != "tcp" {
			q.Set("type", c.Transport)
		}
		if c.RealityEnabled {
			q.Set("security", "reality")
			if c.RealityPublicKey != "" {
				q.Set("pbk", c.RealityPublicKey)
			}
			if c.RealityShortId != "" {
				q.Set("sid", c.RealityShortId)
			}
		} else if c.TlsEnabled {
			q.Set("security", "tls")
		}
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if c.Flow != "" {
			q.Set("flow", c.Flow)
		}
		if c.UtlsFingerprint != "" {
			q.Set("fp", c.UtlsFingerprint)
		}
		if c.TransportPath != "" {
			q.Set("path", c.TransportPath)
		}
		if c.TransportHost != "" {
			q.Set("host", c.TransportHost)
		}
		if c.GrpcServiceName != "" {
			q.Set("serviceName", c.GrpcServiceName)
		}
		if strings.EqualFold(c.Transport, "xhttp") || strings.EqualFold(c.Transport, "splithttp") {
			if c.XhttpMode != "" {
				q.Set("mode", c.XhttpMode)
			}
			if c.XhttpExtra != "" {
				q.Set("extra", c.XhttpExtra)
			}
		}
		if c.EchEnabled && c.EchConfig != "" {
			q.Set("ech", c.EchConfig)
		}
		if c.AllowInsecure {
			q.Set("allowInsecure", "1")
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("vless://%s@%s%s%s", url.PathEscape(c.UUID), hostPort, qs, frag)
	case model.ProtocolVMESS:
		tlsField := ""
		if c.RealityEnabled {
			tlsField = "reality"
		} else if c.TlsEnabled {
			tlsField = "tls"
		}
		exportedPath := c.TransportPath
		if strings.EqualFold(c.Transport, "grpc") && c.GrpcServiceName != "" {
			exportedPath = c.GrpcServiceName
		}
		obj := map[string]any{
			"v":    "2",
			"ps":   name,
			"add":  c.Server,
			"port": strconv.Itoa(c.ServerPort),
			"id":   c.UUID,
			"aid":  strconv.Itoa(c.AlterID),
			"scy":  firstNonEmpty(c.Security, "auto"),
			"net":  firstNonEmpty(c.Transport, "tcp"),
			"type": "none",
			"host": c.TransportHost,
			"path": exportedPath,
			"tls":  tlsField,
			"sni":  c.Sni,
			"fp":   c.UtlsFingerprint,
		}
		if c.RealityEnabled {
			if c.RealityPublicKey != "" {
				obj["pbk"] = c.RealityPublicKey
			}
			if c.RealityShortId != "" {
				obj["sid"] = c.RealityShortId
			}
		}
		if len(c.Alpn) > 0 {
			obj["alpn"] = strings.Join(c.Alpn, ",")
		}
		if strings.EqualFold(c.Transport, "xhttp") || strings.EqualFold(c.Transport, "splithttp") {
			if c.XhttpMode != "" {
				obj["mode"] = c.XhttpMode
			}
			if c.XhttpExtra != "" {
				obj["extra"] = c.XhttpExtra
			}
		}
		if c.EchEnabled && c.EchConfig != "" {
			obj["ech"] = c.EchConfig
		}
		if c.AllowInsecure {
			obj["allowInsecure"] = "1"
			obj["skip-cert-verify"] = "true"
		}
		raw, _ := json.Marshal(obj)
		return "vmess://" + base64.StdEncoding.EncodeToString(raw)
	case model.ProtocolShadowsocks:
		creds := base64.RawURLEncoding.EncodeToString([]byte(c.Method + ":" + c.Password))
		return fmt.Sprintf("ss://%s@%s%s", creds, hostPort, frag)
	case model.ProtocolTrojan:
		q := url.Values{}
		if c.RealityEnabled {
			q.Set("security", "reality")
			if c.RealityPublicKey != "" {
				q.Set("pbk", c.RealityPublicKey)
			}
			if c.RealityShortId != "" {
				q.Set("sid", c.RealityShortId)
			}
		}
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if c.UtlsFingerprint != "" {
			q.Set("fp", c.UtlsFingerprint)
		}
		if len(c.Alpn) > 0 {
			q.Set("alpn", strings.Join(c.Alpn, ","))
		}
		if c.Transport != "" && c.Transport != "tcp" {
			q.Set("type", c.Transport)
		}
		if c.TransportPath != "" {
			q.Set("path", c.TransportPath)
		}
		if c.TransportHost != "" {
			q.Set("host", c.TransportHost)
		}
		if c.GrpcServiceName != "" {
			q.Set("serviceName", c.GrpcServiceName)
		}
		if strings.EqualFold(c.Transport, "xhttp") || strings.EqualFold(c.Transport, "splithttp") {
			if c.XhttpMode != "" {
				q.Set("mode", c.XhttpMode)
			}
			if c.XhttpExtra != "" {
				q.Set("extra", c.XhttpExtra)
			}
		}
		if c.EchEnabled && c.EchConfig != "" {
			q.Set("ech", c.EchConfig)
		}
		if c.AllowInsecure {
			q.Set("allowInsecure", "1")
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("trojan://%s@%s%s%s", url.PathEscape(c.Password), hostPort, qs, frag)
	case model.ProtocolHysteria2:
		q := url.Values{}
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		if c.ObfsType != "" {
			q.Set("obfs", c.ObfsType)
			if c.ObfsPassword != "" {
				q.Set("obfs-password", c.ObfsPassword)
			}
		}
		if len(c.ServerPorts) > 0 {
			q.Set("mport", strings.Join(c.ServerPorts, ","))
		}
		if c.HopInterval != "" {
			q.Set("hop-interval", c.HopInterval)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("hysteria2://%s@%s%s%s", url.PathEscape(c.Password), hostPort, qs, frag)
	case model.ProtocolHysteria:
		q := url.Values{}
		q.Set("protocol", "udp")
		if c.Password != "" {
			q.Set("auth", c.Password)
		}
		if c.Sni != "" {
			q.Set("peer", c.Sni)
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		up := c.UpMbps
		if up <= 0 {
			up = 50
		}
		down := c.DownMbps
		if down <= 0 {
			down = 100
		}
		q.Set("upmbps", strconv.Itoa(up))
		q.Set("downmbps", strconv.Itoa(down))
		if len(c.Alpn) > 0 {
			q.Set("alpn", strings.Join(c.Alpn, ","))
		}
		if c.ObfsPassword != "" {
			q.Set("obfs", "xplus")
			q.Set("obfsParam", c.ObfsPassword)
		}
		if len(c.ServerPorts) > 0 {
			q.Set("mport", strings.Join(c.ServerPorts, ","))
		}
		if c.HopInterval != "" {
			q.Set("hop-interval", c.HopInterval)
		}
		return fmt.Sprintf("hysteria://%s?%s%s", hostPort, q.Encode(), frag)
	case model.ProtocolAnyTLS:
		q := url.Values{}
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if len(c.Alpn) > 0 {
			q.Set("alpn", strings.Join(c.Alpn, ","))
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		if c.UtlsFingerprint != "" {
			q.Set("fp", c.UtlsFingerprint)
		}
		if c.IdleSessionCheckInterval != "" {
			q.Set("idle_session_check_interval", c.IdleSessionCheckInterval)
		}
		if c.IdleSessionTimeout != "" {
			q.Set("idle_session_timeout", c.IdleSessionTimeout)
		}
		if c.MinIdleSession > 0 {
			q.Set("min_idle_session", strconv.Itoa(c.MinIdleSession))
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("anytls://%s@%s%s%s", url.PathEscape(c.Password), hostPort, qs, frag)
	case model.ProtocolShadowTLS:
		ver := c.ProtocolVersion
		if ver < 1 || ver > 3 {
			ver = 3
		}
		q := url.Values{}
		q.Set("version", strconv.Itoa(ver))
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if c.UtlsFingerprint != "" {
			q.Set("fp", c.UtlsFingerprint)
		}
		if len(c.Alpn) > 0 {
			q.Set("alpn", strings.Join(c.Alpn, ","))
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		auth := ""
		if c.Password != "" {
			auth = url.PathEscape(c.Password) + "@"
		}
		return fmt.Sprintf("shadowtls://%s%s?%s%s", auth, hostPort, q.Encode(), frag)
	case model.ProtocolSSH:
		q := url.Values{}
		if c.SshPrivateKey != "" {
			q.Set("pk", base64.StdEncoding.EncodeToString([]byte(c.SshPrivateKey)))
		}
		if c.SshPrivateKeyPassphrase != "" {
			q.Set("passphrase", c.SshPrivateKeyPassphrase)
		}
		if len(c.SshHostKey) > 0 {
			q.Set("hk", strings.Join(c.SshHostKey, ","))
		}
		if c.SshClientVersion != "" {
			q.Set("client_version", c.SshClientVersion)
		}
		user := c.Username
		if user == "" {
			user = "root"
		}
		auth := url.PathEscape(user)
		if c.Password != "" {
			auth += ":" + url.PathEscape(c.Password)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("ssh://%s@%s%s%s", auth, hostPort, qs, frag)
	case model.ProtocolSnell:
		ver := 4
		if c.ProtocolVersion == 6 {
			ver = 6
		}
		q := url.Values{}
		q.Set("version", strconv.Itoa(ver))
		if c.SnellUserKey != "" {
			q.Set("userkey", c.SnellUserKey)
		}
		if c.SnellReuse {
			q.Set("reuse", "1")
		}
		if ver == 4 {
			if c.ObfsType != "" {
				q.Set("obfs", c.ObfsType)
			}
			if c.TransportHost != "" {
				q.Set("obfs-host", c.TransportHost)
			}
		} else if c.SnellMode != "" {
			q.Set("mode", c.SnellMode)
		}
		return fmt.Sprintf("snell://%s@%s?%s%s", url.PathEscape(c.Password), hostPort, q.Encode(), frag)
	case model.ProtocolTUIC:
		q := url.Values{}
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if c.CongestionControl != "" {
			q.Set("congestion_control", c.CongestionControl)
		}
		if c.UdpRelayMode != "" {
			q.Set("udp_relay_mode", c.UdpRelayMode)
		}
		if c.AllowInsecure {
			q.Set("allow_insecure", "1")
		}
		return fmt.Sprintf("tuic://%s:%s@%s?%s%s", url.PathEscape(c.UUID), url.PathEscape(c.Password), hostPort, q.Encode(), frag)
	case model.ProtocolWireGuard:
		q := url.Values{}
		q.Set("publickey", c.WgPeerPublicKey)
		if len(c.WgLocalAddresses) > 0 {
			q.Set("address", strings.Join(c.WgLocalAddresses, ","))
		}
		if c.WgPreSharedKey != "" {
			q.Set("presharedkey", c.WgPreSharedKey)
		}
		if c.WgMtu > 0 {
			q.Set("mtu", strconv.Itoa(c.WgMtu))
		}
		return fmt.Sprintf("wireguard://%s@%s?%s%s", url.PathEscape(c.WgPrivateKey), hostPort, q.Encode(), frag)
	case model.ProtocolNaive:
		scheme := "naive+https"
		if c.NaiveQuic {
			scheme = "naive+quic"
		}
		auth := ""
		if c.Username != "" || c.Password != "" {
			auth = url.PathEscape(c.Username) + ":" + url.PathEscape(c.Password) + "@"
		}
		q := url.Values{}
		if c.Sni != "" && c.Sni != c.Server {
			q.Set("sni", c.Sni)
		}
		if c.UtlsFingerprint != "" {
			q.Set("fp", c.UtlsFingerprint)
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		if !c.NaiveUot {
			q.Set("uot", "0")
		}
		if c.NaiveInsecureConcurrency > 0 {
			q.Set("insecure-concurrency", strconv.Itoa(c.NaiveInsecureConcurrency))
		}
		if c.EchEnabled && c.EchConfig != "" {
			q.Set("ech", c.EchConfig)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("%s://%s%s%s%s", scheme, auth, hostPort, qs, frag)
	case model.ProtocolShadowsocksR:
		b64 := base64.RawURLEncoding.EncodeToString
		protoName := firstNonEmpty(c.SsrProtocol, "origin")
		method := firstNonEmpty(c.Method, "aes-256-cfb")
		obfs := firstNonEmpty(c.SsrObfs, "plain")
		core := fmt.Sprintf("%s:%d:%s:%s:%s:%s", c.Server, c.ServerPort, protoName, method, obfs, b64([]byte(c.Password)))
		var params []string
		if c.SsrObfsParam != "" {
			params = append(params, "obfsparam="+b64([]byte(c.SsrObfsParam)))
		}
		if c.SsrProtocolParam != "" {
			params = append(params, "protoparam="+b64([]byte(c.SsrProtocolParam)))
		}
		if name != "" {
			params = append(params, "remarks="+b64([]byte(name)))
		}
		if len(params) > 0 {
			core += "/?" + strings.Join(params, "&")
		}
		return "ssr://" + b64([]byte(core))
	case model.ProtocolJuicity:
		q := url.Values{}
		if c.CongestionControl != "" {
			q.Set("congestion_control", c.CongestionControl)
		}
		if c.Sni != "" && c.Sni != c.Server {
			q.Set("sni", c.Sni)
		}
		if c.AllowInsecure {
			q.Set("allow_insecure", "1")
		}
		if c.JuicityPinnedCertSha256 != "" {
			q.Set("pinned_certchain_sha256", c.JuicityPinnedCertSha256)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("juicity://%s:%s@%s%s%s", url.PathEscape(c.UUID), url.PathEscape(c.Password), hostPort, qs, frag)
	case model.ProtocolMieru:
		q := url.Values{}
		if c.MieruPortRange != "" {
			q.Set("port", c.MieruPortRange)
		} else {
			q.Set("port", strconv.Itoa(c.ServerPort))
		}
		q.Set("protocol", firstNonEmpty(strings.ToUpper(c.MieruTransport), "TCP"))
		if c.MieruMultiplexing != "" {
			q.Set("multiplexing", c.MieruMultiplexing)
		}
		if c.MieruHandshakeMode != "" {
			q.Set("handshake-mode", c.MieruHandshakeMode)
		}
		if c.MieruTrafficPattern != "" {
			q.Set("traffic-pattern", c.MieruTrafficPattern)
		}
		if c.MieruMtu > 0 {
			q.Set("mtu", strconv.Itoa(c.MieruMtu))
		}
		return fmt.Sprintf("mierus://%s:%s@%s?%s%s", url.PathEscape(c.Username), url.PathEscape(c.Password), c.Server, q.Encode(), frag)
	case model.ProtocolTrustTunnel:
		auth := ""
		if c.Username != "" || c.Password != "" {
			auth = url.PathEscape(c.Username) + ":" + url.PathEscape(c.Password) + "@"
		}
		q := url.Values{}
		if c.TrustTunnelQuic {
			q.Set("quic", "1")
			if c.CongestionControl != "" {
				q.Set("cc", c.CongestionControl)
			}
		}
		if c.TrustTunnelHealthCheck {
			q.Set("health_check", "1")
		}
		if c.Sni != "" && c.Sni != c.Server {
			q.Set("sni", c.Sni)
		}
		if c.UtlsFingerprint != "" {
			q.Set("fp", c.UtlsFingerprint)
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		if c.EchEnabled && c.EchConfig != "" {
			q.Set("ech", c.EchConfig)
		}
		qs := ""
		if len(q) > 0 {
			qs = "?" + q.Encode()
		}
		return fmt.Sprintf("trusttunnel://%s%s%s%s", auth, hostPort, qs, frag)
	case model.ProtocolMasque:
		q := url.Values{}
		if c.MasquePrivateKey != "" {
			q.Set("private_key", c.MasquePrivateKey)
		}
		if c.MasquePublicKey != "" {
			q.Set("public_key", c.MasquePublicKey)
		}
		if len(c.MasqueLocalAddresses) > 0 {
			q.Set("address", strings.Join(c.MasqueLocalAddresses, ","))
		}
		if c.MasqueUri != "" {
			q.Set("uri", c.MasqueUri)
		}
		if c.MasqueMtu > 0 {
			q.Set("mtu", strconv.Itoa(c.MasqueMtu))
		}
		if c.CongestionControl != "" {
			q.Set("cc", c.CongestionControl)
		}
		if c.Sni != "" && c.Sni != c.Server {
			q.Set("sni", c.Sni)
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		return fmt.Sprintf("masque://%s?%s%s", hostPort, q.Encode(), frag)
	case model.ProtocolOpenVPN:
		b64 := base64.RawURLEncoding.EncodeToString
		auth := ""
		if c.Username != "" || c.Password != "" {
			auth = url.PathEscape(c.Username) + ":" + url.PathEscape(c.Password) + "@"
		}
		q := url.Values{}
		if c.OvpnMode != "" {
			q.Set("mode", c.OvpnMode)
		}
		if c.OvpnNetwork != "" {
			q.Set("network", c.OvpnNetwork)
		}
		if c.Sni != "" {
			q.Set("sni", c.Sni)
		}
		if c.AllowInsecure {
			q.Set("insecure", "1")
		}
		if c.OvpnCaCert != "" {
			q.Set("ca", b64([]byte(c.OvpnCaCert)))
		}
		if c.OvpnClientCert != "" {
			q.Set("cert", b64([]byte(c.OvpnClientCert)))
		}
		if c.OvpnClientKey != "" {
			q.Set("key", b64([]byte(c.OvpnClientKey)))
		}
		if c.OvpnStaticKey != "" {
			q.Set("static_key", b64([]byte(c.OvpnStaticKey)))
		}
		if c.OvpnTlsCryptType != "" {
			q.Set("tls_crypt_type", c.OvpnTlsCryptType)
		}
		if c.OvpnTlsCryptKey != "" {
			q.Set("tls_crypt", b64([]byte(c.OvpnTlsCryptKey)))
		}
		if c.OvpnKeyDirection != "" {
			q.Set("key_direction", c.OvpnKeyDirection)
		}
		if c.OvpnCipher != "" {
			q.Set("cipher", c.OvpnCipher)
		}
		if len(c.OvpnDataCiphers) > 0 {
			q.Set("data_ciphers", strings.Join(c.OvpnDataCiphers, ","))
		}
		if c.OvpnAuth != "" {
			q.Set("auth", c.OvpnAuth)
		}
		if len(c.OvpnLocalAddresses) > 0 {
			q.Set("address", strings.Join(c.OvpnLocalAddresses, ","))
		}
		if c.OvpnMtu > 0 {
			q.Set("mtu", strconv.Itoa(c.OvpnMtu))
		}
		return fmt.Sprintf("openvpn://%s%s?%s%s", auth, hostPort, q.Encode(), frag)
	case model.ProtocolSOCKS5:
		ver := strings.ToLower(strings.TrimSpace(c.SocksVersion))
		if ver != "4" && ver != "4a" {
			ver = "5"
		}
		scheme := "socks" + ver
		if c.Username != "" {
			return fmt.Sprintf("%s://%s:%s@%s%s", scheme, url.PathEscape(c.Username), url.PathEscape(c.Password), hostPort, frag)
		}
		return fmt.Sprintf("%s://%s%s", scheme, hostPort, frag)
	case model.ProtocolHTTP:
		scheme := "http"
		if c.TlsEnabled {
			scheme = "https"
		}
		if c.Username != "" {
			return fmt.Sprintf("%s://%s:%s@%s%s", scheme, url.PathEscape(c.Username), url.PathEscape(c.Password), hostPort, frag)
		}
		return fmt.Sprintf("%s://%s%s", scheme, hostPort, frag)
	default:
		return c.RawSingBoxJson
	}
}

// ExtractSubscriptionURL resolves a single subscription URL from plain HTTP(S), base64 sub://,
// or common QR/client deep-link formats (clash://install-config?url=..., sing-box://import-remote-profile?url=..., etc.).
func ExtractSubscriptionURL(raw string) (string, bool) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || strings.ContainsAny(trimmed, "\r\n ") {
		return "", false
	}
	lower := strings.ToLower(trimmed)
	var candidate string
	switch {
	case strings.HasPrefix(lower, "sub://"):
		dec, err := decodeBase64Flexible(trimmed[len("sub://"):])
		if err != nil {
			return "", false
		}
		inner := strings.TrimSpace(dec)
		il := strings.ToLower(inner)
		if !strings.HasPrefix(il, "http://") && !strings.HasPrefix(il, "https://") {
			return "", false
		}
		candidate = inner
	case strings.HasPrefix(lower, "clash://"),
		strings.HasPrefix(lower, "clashmeta://"),
		strings.HasPrefix(lower, "mihomo://"),
		strings.HasPrefix(lower, "sing-box://"),
		strings.HasPrefix(lower, "hacbox://"):
		qIdx := strings.IndexByte(trimmed, '?')
		if qIdx < 0 {
			return "", false
		}
		rawQuery := trimmed[qIdx+1:]
		if hashIdx := strings.IndexByte(rawQuery, '#'); hashIdx >= 0 {
			rawQuery = rawQuery[:hashIdx]
		}
		q, err := url.ParseQuery(rawQuery)
		if err != nil {
			return "", false
		}
		u := strings.TrimSpace(q.Get("url"))
		ul := strings.ToLower(u)
		if !strings.HasPrefix(ul, "http://") && !strings.HasPrefix(ul, "https://") {
			return "", false
		}
		candidate = u
	case strings.HasPrefix(lower, "http://"), strings.HasPrefix(lower, "https://"):
		candidate = trimmed
	default:
		return "", false
	}

	u, err := url.Parse(candidate)
	if err != nil || u.Hostname() == "" {
		return "", false
	}
	hasUser := u.User != nil && u.User.Username() != ""
	hasPath := u.Path != "" && u.Path != "/"
	hasQuery := u.RawQuery != ""
	if hasUser && !hasPath && !hasQuery {
		return "", false
	}
	if ip := net.ParseIP(u.Hostname()); ip != nil && ip.To4() != nil {
		port := u.Port()
		if port != "" && port != "80" && port != "443" && !hasPath && !hasQuery {
			return "", false
		}
	}
	return candidate, true
}

func decodeBase64Flexible(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	s = strings.NewReplacer("\r", "", "\n", "", " ", "").Replace(s)
	if m := len(s) % 4; m != 0 {
		s += strings.Repeat("=", 4-m)
	}
	if b, err := base64.StdEncoding.DecodeString(s); err == nil {
		return string(b), nil
	}
	if b, err := base64.URLEncoding.DecodeString(s); err == nil {
		return string(b), nil
	}
	sNoPad := strings.TrimRight(s, "=")
	if b, err := base64.RawStdEncoding.DecodeString(sNoPad); err == nil {
		return string(b), nil
	}
	b, err := base64.RawURLEncoding.DecodeString(sNoPad)
	return string(b), err
}

func percentDecode(s string) string {
	if s == "" {
		return ""
	}
	if dec, err := url.QueryUnescape(s); err == nil {
		return strings.TrimSpace(dec)
	}
	if dec, err := url.PathUnescape(s); err == nil {
		return strings.TrimSpace(dec)
	}
	return strings.TrimSpace(s)
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if t := strings.TrimSpace(v); t != "" {
			return t
		}
	}
	return ""
}

func splitCSV(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	var out []string
	for _, part := range strings.Split(raw, ",") {
		if t := strings.TrimSpace(part); t != "" {
			out = append(out, t)
		}
	}
	return out
}

func isTruthy(v string) bool {
	switch strings.ToLower(strings.TrimSpace(v)) {
	case "1", "true", "yes", "on":
		return true
	default:
		return false
	}
}

// resolveAllowInsecure applies fail-closed precedence across insecure-TLS aliases
// (allowInsecure, insecure, allow_insecure, skip-cert-verify): if any present alias explicitly
// disables insecure mode ("0"/"false"/"no"/"off"), certificate verification is preserved.
func resolveAllowInsecure(values ...string) bool {
	sawTrue := false
	for _, raw := range values {
		switch strings.ToLower(strings.TrimSpace(raw)) {
		case "":
			continue
		case "0", "false", "no", "off":
			return false
		case "1", "true", "yes", "on":
			sawTrue = true
		}
	}
	return sawTrue
}

func parsePortOrDefault(raw string, def int) int {
	if n, err := strconv.Atoi(strings.TrimSpace(raw)); err == nil && n > 0 && n <= 65535 {
		return n
	}
	return def
}

func parseMbps(raw string) int {
	s := strings.TrimSpace(strings.ToLower(raw))
	s = strings.TrimSuffix(s, "mbps")
	s = strings.TrimSpace(s)
	n, _ := strconv.Atoi(s)
	if n < 0 {
		return 0
	}
	return n
}

func splitHostPort(hp string) (string, string, error) {
	if strings.HasPrefix(hp, "[") {
		return net.SplitHostPort(hp)
	}
	if idx := strings.LastIndexByte(hp, ':'); idx > 0 {
		return hp[:idx], hp[idx+1:], nil
	}
	return hp, "", nil
}

func normalizeTransport(t string) string {
	switch strings.ToLower(strings.TrimSpace(t)) {
	case "ws", "websocket":
		return "ws"
	case "grpc", "gun":
		return "grpc"
	case "h2", "http":
		return "http"
	case "httpupgrade":
		return "httpupgrade"
	case "xhttp", "splithttp":
		return "xhttp"
	case "quic":
		return "quic"
	default:
		return "tcp"
	}
}

func normalizeSsCipher(c string) string {
	switch strings.ToLower(strings.TrimSpace(c)) {
	case "chacha20-poly1305":
		return "chacha20-ietf-poly1305"
	case "aes-256-cfb", "aes-128-cfb":
		return strings.ToLower(strings.TrimSpace(c))
	default:
		return strings.TrimSpace(c)
	}
}

func normalizeVlessFlow(f string) string {
	f = strings.TrimSpace(f)
	if strings.HasPrefix(f, "xtls-rprx-vision") {
		return "xtls-rprx-vision"
	}
	return f
}

func strVal(v any) string {
	if v == nil {
		return ""
	}
	switch x := v.(type) {
	case string:
		return strings.TrimSpace(x)
	case float64:
		if x == float64(int64(x)) {
			return strconv.FormatInt(int64(x), 10)
		}
		return strconv.FormatFloat(x, 'f', -1, 64)
	case int:
		return strconv.Itoa(x)
	case int64:
		return strconv.FormatInt(x, 10)
	case bool:
		if x {
			return "true"
		}
		return "false"
	default:
		return strings.TrimSpace(fmt.Sprint(x))
	}
}

func intVal(v any, def int) int {
	if v == nil {
		return def
	}
	switch x := v.(type) {
	case int:
		return x
	case int64:
		return int(x)
	case float64:
		return int(x)
	case string:
		if n, err := strconv.Atoi(strings.TrimSpace(x)); err == nil {
			return n
		}
	}
	return def
}
