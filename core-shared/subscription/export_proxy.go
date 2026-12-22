package subscription

import (
	"encoding/json"
	"strings"

	"github.com/hacrubin/hacbox/core-shared/topology"
	"github.com/sagernet/sing-box/transport/sip003"
)

type clashOptions map[string]any

func (m clashOptions) put(key string, value any) {
	switch v := value.(type) {
	case string:
		if v == "" {
			return
		}
	case bool:
		if !v {
			return
		}
	case int:
		if v == 0 {
			return
		}
	case []string:
		if len(v) == 0 {
			return
		}
	}
	m[key] = value
}

func exportProxy(p *topology.ProfileInput) clashOptions {
	c := &p.Config
	kind := strings.ToLower(firstNonEmpty(p.Protocol, c.Protocol))
	port := c.ServerPort
	if port == 0 {
		switch kind {
		case "mieru":
			port = parseFirstPort(c.MieruPortRange)
		case "hysteria", "hysteria2":
			port = parseFirstPort(strings.Join(c.ServerPorts, ","))
		}
	}
	if strings.TrimSpace(c.Server) == "" || port < 1 || port > 65535 || c.RealmUrl != "" || c.RealmId != "" || c.TlsCertificate != "" {
		return nil
	}
	// Losing Reality can also turn a TLS-enabled HTTP proxy into plain HTTP.
	if c.RealityEnabled && kind != "vless" && kind != "vmess" && kind != "trojan" {
		return nil
	}
	node := clashOptions{"type": kind, "server": c.Server, "port": port}
	switch kind {
	case "ss", "shadowsocks":
		node["type"], node["cipher"], node["password"] = "ss", topology.SSCipher(c.Method), c.Password
		if c.Plugin != "" && !exportSSPlugin(node, c) {
			return nil
		}
		if c.SsUotVersion > 0 {
			node["udp-over-tcp"], node["udp-over-tcp-version"] = true, c.SsUotVersion
		}
	case "ssr", "shadowsocksr":
		node["type"], node["cipher"], node["password"] = "ssr", firstNonEmpty(c.Method, "aes-256-cfb"), c.Password
		node["protocol"], node["obfs"] = firstNonEmpty(c.SsrProtocol, "origin"), firstNonEmpty(c.SsrObfs, "plain")
		node.put("protocol-param", c.SsrProtocolParam)
		node.put("obfs-param", c.SsrObfsParam)
	case "vless", "vmess", "trojan":
		if kind == "trojan" {
			node["password"] = c.Password
		} else {
			node["uuid"], node["tls"] = c.UUID, c.TlsEnabled || c.RealityEnabled
			node.put("packet-encoding", c.PacketEncoding)
			if kind == "vmess" {
				node["alterId"], node["cipher"] = c.AlterID, firstNonEmpty(c.Security, "auto")
			} else {
				node.put("flow", c.Flow)
				node.put("encryption", c.VlessEncryption)
			}
		}
		if c.RealityEnabled {
			node["reality-opts"] = clashOptions{"public-key": c.RealityPublicKey, "short-id": c.RealityShortId}
		}
		if !exportTransport(node, c) {
			return nil
		}
	case "hysteria2", "hysteria":
		if kind == "hysteria2" {
			node["password"] = c.Password
			node.put("obfs", c.ObfsType)
			node.put("obfs-password", c.ObfsPassword)
		} else {
			node["auth-str"] = c.Password
			node.put("obfs", c.ObfsPassword)
		}
		node.put("ports", strings.Join(c.ServerPorts, ","))
		node.put("hop-interval", c.HopInterval)
		node.put("up", c.UpMbps)
		node.put("down", c.DownMbps)
	case "tuic":
		node["uuid"], node["password"] = c.UUID, c.Password
		node.put("congestion-controller", c.CongestionControl)
		node.put("udp-relay-mode", c.UdpRelayMode)
		node.put("reduce-rtt", c.ZeroRttHandshake)
	case "anytls":
		node["password"] = c.Password
		node.put("idle-session-check-interval", c.IdleSessionCheckInterval)
		node.put("idle-session-timeout", c.IdleSessionTimeout)
		node.put("min-idle-session", c.MinIdleSession)
	case "wireguard":
		node["private-key"], node["public-key"] = c.WgPrivateKey, c.WgPeerPublicKey
		node.put("pre-shared-key", c.WgPreSharedKey)
		node.put("mtu", c.WgMtu)
		if len(c.WgReserved) != 0 {
			if len(c.WgReserved) != 3 {
				return nil
			}
			for _, n := range c.WgReserved {
				if n < 0 || n > 255 {
					return nil
				}
			}
			node["reserved"] = c.WgReserved
		}
		if len(c.WgAmnezia) > 0 {
			node["amnezia-wg-option"] = c.WgAmnezia
		}
		for _, address := range c.WgLocalAddresses {
			field := "ip"
			if strings.Contains(address, ":") {
				field = "ipv6"
			}
			if node[field] != nil {
				return nil
			}
			node[field] = address
		}
	case "socks5", "http":
		node.put("username", c.Username)
		node.put("password", c.Password)
		if kind == "socks5" {
			if c.SocksVersion == "4" || c.SocksVersion == "4a" {
				node["type"] = "socks" + c.SocksVersion
			}
		} else {
			node.put("tls", c.TlsEnabled)
		}
	case "snell":
		node["psk"] = c.Password
		node.put("version", c.ProtocolVersion)
		node.put("userkey", c.SnellUserKey)
		node.put("reuse", c.SnellReuse)
		node.put("mode", c.SnellMode)
		if c.ObfsType != "" {
			node["obfs-opts"] = clashOptions{"mode": c.ObfsType, "host": c.TransportHost}
		}
	case "mieru":
		node["username"], node["password"] = c.Username, c.Password
		if c.MieruPortRange != "" {
			delete(node, "port")
			node["port-range"] = c.MieruPortRange
		}
		node["transport"] = firstNonEmpty(c.MieruTransport, "TCP")
		node.put("multiplexing", c.MieruMultiplexing)
		node.put("handshake-mode", c.MieruHandshakeMode)
		node.put("traffic-pattern", c.MieruTrafficPattern)
		node.put("mtu", c.MieruMtu)
		if c.MieruDialerHost != "" || c.MieruDialerProtocol != "" || c.MieruDialerPort > 0 {
			d := clashOptions{"protocol": c.MieruDialerProtocol, "host": c.MieruDialerHost, "port": c.MieruDialerPort}
			d.put("socks5-udp-associate", c.MieruDialerUdpAssociate)
			d.put("username", c.MieruDialerUsername)
			d.put("password", c.MieruDialerPassword)
			node["dialer"] = d
		}
	case "ssh":
		node["username"] = c.Username
		node.put("password", c.Password)
		node.put("private-key", c.SshPrivateKey)
		node.put("private-key-passphrase", c.SshPrivateKeyPassphrase)
		node.put("host-key", c.SshHostKey)
		node.put("client-version", c.SshClientVersion)
	default:
		return nil
	}
	node["udp"] = !c.TCPOnly
	if kind == "vless" || kind == "vmess" {
		node.put("servername", c.Sni)
	} else {
		node.put("sni", c.Sni)
	}
	node.put("skip-cert-verify", c.AllowInsecure)
	node.put("client-fingerprint", c.UtlsFingerprint)
	node.put("alpn", c.Alpn)
	if c.MuxEnabled {
		mux := clashOptions{"enabled": true}
		mux.put("protocol", c.MuxProtocol)
		mux.put("max-connections", c.MuxMaxConnections)
		mux.put("min-streams", c.MuxMinStreams)
		mux.put("max-streams", c.MuxMaxStreams)
		mux.put("padding", c.MuxPadding)
		node["smux"] = mux
	}
	if c.EchEnabled {
		ech := clashOptions{"enable": true}
		ech.put("config", c.EchConfig)
		ech.put("query-server-name", c.EchQueryServerName)
		node["ech-opts"] = ech
	}
	return node
}

func exportSSPlugin(node clashOptions, c *topology.ProxyConfig) bool {
	plugin := topology.SSPlugin(c.Plugin)
	switch plugin {
	case "obfs-local", "v2ray-plugin", "shadow-tls", "gost-plugin", "restls":
	default:
		return false
	}
	args, err := sip003.ParsePluginOptions(topology.SSPluginOptions(plugin, c.PluginOpts))
	if err != nil {
		return false
	}
	opts := map[string]any{}
	for key, values := range args {
		if len(values) != 1 {
			return false
		}
		value := values[0]
		switch key {
		case "obfs":
			opts["mode"] = value
		case "obfs-host":
			opts["host"] = value
		case "tls", "skip-cert-verify", "force-tls12":
			opts[key] = value == "" || boolVal(value)
		case "headers":
			var headers map[string]any
			if json.Unmarshal([]byte(value), &headers) != nil {
				return false
			}
			opts[key] = headers
		case "alpn":
			opts[key] = splitCSV(value)
		default:
			opts[key] = value
		}
	}
	if plugin == "obfs-local" {
		plugin = "obfs"
	}
	node["plugin"] = plugin
	node["plugin-opts"] = opts
	// Never serialize unsupported fields such as local certificate paths.
	_, encoded := ClashPlugin(node)
	recovered, err := sip003.ParsePluginOptions(encoded)
	if err != nil {
		return false
	}
	for key := range args {
		if _, ok := recovered[key]; !ok {
			return false
		}
	}
	return true
}

func exportTransport(node clashOptions, c *topology.ProxyConfig) bool {
	network := NormalizeTransport(c.Transport)
	node["network"] = network
	opts := clashOptions{}
	switch network {
	case "tcp", "quic":
		return true
	case "ws", "httpupgrade", "http":
		headers := clashOptions{}
		for key, values := range c.TransportHeaders {
			if len(values) == 1 && network != "http" {
				headers[key] = values[0]
			} else {
				headers[key] = values
			}
		}
		if network == "http" {
			if c.TransportHost != "" {
				headers["Host"] = []string{c.TransportHost}
			}
			if c.TransportPath != "" {
				opts["path"] = []string{c.TransportPath}
			}
			opts.put("method", c.HttpMethod)
			node["http-opts"] = opts
		} else {
			headers.put("Host", c.TransportHost)
			opts.put("path", c.TransportPath)
			opts.put("max-early-data", c.WsEarlyData)
			opts.put("early-data-header-name", c.WsEarlyDataHeader)
			opts.put("v2ray-http-upgrade", network == "httpupgrade")
			node["network"], node["ws-opts"] = "ws", opts
		}
		if len(headers) > 0 {
			opts["headers"] = headers
		}
	case "grpc":
		node["grpc-opts"] = clashOptions{"grpc-service-name": firstNonEmpty(c.GrpcServiceName, c.TransportPath)}
	case "xhttp":
		opts.put("host", c.TransportHost)
		opts.put("path", c.TransportPath)
		opts.put("mode", c.XhttpMode)
		if c.XhttpExtra != "" {
			var extra map[string]any
			if json.Unmarshal([]byte(c.XhttpExtra), &extra) != nil {
				return false
			}
			opts["extra"] = extra
		}
		node["xhttp-opts"] = opts
	default:
		return false
	}
	return true
}
