package agentmcp

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/miekg/dns"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type ClosedConnectionSummary struct {
	DestinationHostMasked string `json:"destinationHostMasked"`
	DestinationPort       uint16 `json:"destinationPort,omitempty"`
	ProcessName           string `json:"processName,omitempty"`
	RuleType              string `json:"ruleType"`
	ReasonCode            string `json:"reasonCode"`
	Network               string `json:"network"`
	Rule                  string `json:"rule"`
	Outbound              string `json:"outbound"`
	ClosedAtMs            int64  `json:"closedAtMs"`
	DurationMs            int64  `json:"durationMs"`
	Upload                int64  `json:"upload"`
	Download              int64  `json:"download"`
	Failed                bool   `json:"failed"`
	Error                 string `json:"error,omitempty"`
}

// Store variable labels inline. All strings in a slot are literals from
// fixed vocabularies, so neither a substring nor a connection stays pinned.
type closedEntry struct {
	network, rule, hostMask, reason          string
	outbound, process                        [64]byte
	closedAtMs, durationMs, upload, download int64
	port                                     uint16
}

type Ring struct {
	mu         sync.Mutex
	entries    [200]closedEntry
	head, size int
}

func RuleKind(rule string) string {
	for _, kind := range []string{"final", "domain_suffix", "domain_keyword", "domain_regex", "domain", "ip_cidr", "ip_is_private", "rule_set", "protocol", "process_path_regex", "process_path", "process_name", "package_name", "network", "port", "inbound", "logical"} {
		if strings.HasPrefix(rule, kind) {
			return kind
		}
	}
	return "other"
}

// ConnectionFailure only holds a fixed code. Never retain a handshake
// error, which may include the original target, credentials or socket.
type ConnectionFailure struct{ code string }

var resetFailure = ConnectionFailure{"connection_reset"}

func ResetFailure() *ConnectionFailure { return &resetFailure }

func HandshakeFailure(err error) *ConnectionFailure {
	if err != nil {
		msg := err.Error()
		code, _ := LogReason(msg[:min(len(msg), 512)])
		switch code {
		case "address_in_use", "permission_denied", "dns_not_found", "tls_certificate", "tls_handshake",
			"authentication", "connection_refused", "connection_reset", "unreachable", "timeout", "dns":
			return &ConnectionFailure{code}
		}
	}
	return &ConnectionFailure{"handshake_failed"}
}

type ConnectionDetails struct {
	Destination, Domain, Process string
	Failure                      *ConnectionFailure
}

// Keep the same destination granularity as the active Desktop view.
func closedDestination(destination, domain string) (string, uint16) {
	if len(destination) > 512 {
		return "***", 0
	}
	host, portText, err := net.SplitHostPort(destination)
	if err != nil {
		host = destination
	}
	if host == "" {
		host = domain
	}
	var port uint16
	if n, err := strconv.ParseUint(portText, 10, 16); err == nil {
		port = uint16(n)
	}
	if host == "" {
		return "", port
	}
	if len(host) <= 253 {
		if ip, err := netip.ParseAddr(host); err == nil {
			if ip.Unmap().Is4() {
				return "***.***.***.***", port
			}
			return "****:****::", port
		}
	}
	return "***", port
}

func saveLabel(dst *[64]byte, label string) {
	if len(label) > len(dst) || strings.ContainsAny(label, "\x00\r\n") {
		label = "[redacted]"
	}
	copy(dst[:], Label(label))
}

func loadLabel(src *[64]byte) string {
	if i := bytes.IndexByte(src[:], 0); i >= 0 {
		return string(src[:i])
	}
	return string(src[:])
}

func (r *Ring) Add(network, rule, outbound string, start time.Time, up, down int64, failed bool) {
	var details ConnectionDetails
	if failed {
		details.Failure = &ConnectionFailure{"connection_failed"}
	}
	r.Record(network, rule, outbound, start, up, down, details)
}

func (r *Ring) Record(network, rule, outbound string, start time.Time, up, down int64, details ConnectionDetails) {
	if r == nil {
		return
	}
	now := time.Now()
	e := closedEntry{rule: RuleKind(rule), closedAtMs: now.UnixMilli(), durationMs: max(0, now.Sub(start).Milliseconds()), upload: up, download: down}
	switch network {
	case "tcp":
		e.network = "tcp"
	case "udp":
		e.network = "udp"
	default:
		e.network = "other"
	}
	e.hostMask, e.port = closedDestination(details.Destination, details.Domain)
	saveLabel(&e.outbound, outbound)
	process := details.Process
	if len(process) > 4096 || strings.Contains(process, "://") {
		process = "[redacted]"
	} else {
		process = process[strings.LastIndexAny(process, "/\\")+1:]
	}
	saveLabel(&e.process, process)
	if details.Failure != nil {
		e.reason = details.Failure.code
		if e.reason == "" {
			e.reason = "connection_failed"
		}
	}
	r.mu.Lock()
	r.entries[r.head] = e
	r.head = (r.head + 1) % len(r.entries)
	r.size = min(len(r.entries), r.size+1)
	r.mu.Unlock()
}

func (e *closedEntry) summary() ClosedConnectionSummary {
	s := ClosedConnectionSummary{
		Network: e.network, Rule: e.rule, RuleType: e.rule, Outbound: loadLabel(&e.outbound),
		DestinationHostMasked: e.hostMask, DestinationPort: e.port, ProcessName: loadLabel(&e.process),
		ClosedAtMs: e.closedAtMs, DurationMs: e.durationMs, Upload: e.upload, Download: e.download,
		Failed: e.reason != "", ReasonCode: e.reason,
	}
	if s.Failed {
		s.Error = "connection failed"
	} else {
		s.ReasonCode = "closed"
	}
	return s
}

func (r *Ring) List(limit int, failures bool) []ClosedConnectionSummary {
	if r == nil {
		return []ClosedConnectionSummary{}
	}
	if limit <= 0 || limit > 200 {
		limit = 200
	}
	out := make([]ClosedConnectionSummary, 0, limit)
	r.mu.Lock()
	for i := 0; i < r.size && len(out) < limit; i++ {
		e := &r.entries[(r.head+len(r.entries)-1-i)%len(r.entries)]
		if !failures || e.reason != "" {
			out = append(out, e.summary())
		}
	}
	r.mu.Unlock()
	return out
}

var unavailable = errors.New("runtime unavailable")

type dnsAnswer struct {
	Masked   string `json:"masked"`
	Category string `json:"category"`
}

var defaultFakeRange = netip.MustParsePrefix("198.18.0.0/15")

func maskDNSAnswer(ip netip.Addr, store adapter.FakeIPStore) dnsAnswer {
	ip = ip.Unmap()
	var answer dnsAnswer
	switch {
	case store != nil && store.Contains(ip), store == nil && defaultFakeRange.Contains(ip):
		answer.Category = "fakeip"
	case ip.IsLoopback():
		answer.Category = "loopback"
	case ip.IsUnspecified():
		answer.Category = "unspecified"
	case ip.IsPrivate() || ip.IsLinkLocalUnicast() || !ip.IsGlobalUnicast():
		answer.Category = "private"
	default:
		answer.Category = "public"
	}
	if ip.Is4() {
		b := ip.As4()
		answer.Masked = fmt.Sprintf("%d.%d.*.*", b[0], b[1])
	} else {
		b := ip.As16()
		answer.Masked = fmt.Sprintf("%x:%x:*:*:*:*:*:*", b[:2], b[2:4])
	}
	return answer
}

func ResolveDNSServerAlias(raw string) (string, bool) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "", "auto":
		return "", true
	case "direct", "dns-direct":
		return "dns-direct", true
	case "remote", "dns-remote":
		return "dns-remote", true
	case "local", "dns-local":
		return "dns-local", true
	case "physical", "dns-physical":
		return "dns-physical", true
	case "tailscale", "dns-tailscale":
		return "dns-tailscale", true
	default:
		return "", false
	}
}

func DNSLookup(ctx context.Context, instance *box.Box, domain string) (any, error) {
	return DNSLookupServer(ctx, instance, domain, "", nil)
}

func DNSLookupServer(ctx context.Context, instance *box.Box, domain, server string, fallback adapter.DNSTransport) (any, error) {
	if instance == nil || ctx == nil {
		return nil, unavailable
	}
	if len(domain) > 253 || domain == "" || strings.ContainsAny(domain, " /:@?\\#\r\n\t") {
		return nil, ErrInvalid
	}
	if _, ok := dns.IsDomainName(domain); !ok {
		return nil, ErrInvalid
	}
	targetTag, ok := ResolveDNSServerAlias(server)
	if !ok {
		return nil, ErrInvalid
	}
	router := service.FromContext[adapter.DNSRouter](ctx)
	if router == nil {
		return nil, unavailable
	}
	mgr := service.FromContext[adapter.DNSTransportManager](ctx)
	opts := adapter.DNSQueryOptions{DisableCache: true, DisableOptimisticCache: true, Timeout: 5 * time.Second}
	resolvedServer := ""
	if targetTag != "" {
		var transport adapter.DNSTransport
		if mgr != nil {
			transport, _ = mgr.Transport(targetTag)
		}
		if transport == nil && fallback != nil && fallback.Tag() == targetTag {
			transport = fallback
		}
		if transport == nil && targetTag == "dns-physical" && fallback == nil && mgr != nil {
			transport, _ = mgr.Transport("dns-local")
		}
		if transport == nil {
			return object{"success": false, "available": false, "addresses": []string{}, "answers": []dnsAnswer{}, "server": targetTag, "durationMs": int64(0)}, nil
		}
		opts.Transport = transport
		resolvedServer = Label(transport.Tag())
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	start := time.Now()
	probe := &dnsProbe{domain: dns.Fqdn(domain), answers: make(map[netip.Addr]string)}
	ctx = context.WithValue(ctx, dnsProbeKey{}, probe)
	ips, err := router.Lookup(ctx, domain, opts)
	var store adapter.FakeIPStore
	if mgr != nil {
		if fake := mgr.FakeIP(); fake != nil {
			store = fake.Store()
		}
	}
	// Preserve addresses for existing clients and pair each mask with its class.
	masked := make([]string, 0, len(ips))
	answers := make([]dnsAnswer, 0, len(ips))
	for _, ip := range ips {
		if ip.IsValid() {
			answer := maskDNSAnswer(ip, store)
			answers = append(answers, answer)
			masked = append(masked, answer.Masked)
		}
	}
	serverName := resolvedServer
	if serverName == "" {
		serverName = strings.Join(probe.servers(ips), ",")
	}
	if serverName == "" {
		serverName = "auto"
		if mgr != nil {
			if all := mgr.Transports(); len(all) == 1 {
				serverName = Label(all[0].Tag())
			}
		}
	}
	return object{"success": err == nil && len(ips) > 0, "addresses": masked, "answers": answers, "server": serverName, "durationMs": time.Since(start).Milliseconds()}, nil
}

func UDPTest(ctx context.Context, instance *box.Box, outbound string) (any, error) {
	if instance == nil || instance.Outbound() == nil {
		return nil, unavailable
	}
	ob := instance.Outbound().Default()
	if outbound != "" {
		ob, _ = instance.Outbound().Outbound(outbound)
	}
	if ob == nil {
		return nil, ErrInvalid
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	start := time.Now()
	// A fixed DNS root query never transmits a host, package or user input.
	ok := probeUDP(ctx, ob)
	return object{"success": ok, "outbound": Label(ob.Tag()), "durationMs": time.Since(start).Milliseconds()}, nil
}

func probeUDP(ctx context.Context, ob adapter.Outbound) bool {
	dest := M.Socksaddr{Addr: netip.AddrFrom4([4]byte{1, 1, 1, 1}), Port: 53}
	conn, err := ob.DialContext(ctx, "udp", dest)
	if err != nil {
		return false
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	deadline, _ := ctx.Deadline()
	if conn.SetDeadline(deadline) != nil {
		return false
	}
	req := new(dns.Msg).SetQuestion(".", dns.TypeNS)
	packet, _ := req.Pack()
	if _, err = conn.Write(packet); err != nil {
		return false
	}
	var buf [4096]byte
	n, err := conn.Read(buf[:])
	var reply dns.Msg
	return err == nil && reply.Unpack(buf[:n]) == nil && reply.Response && reply.Id == req.Id && len(reply.Question) == 1 && reply.Question[0] == req.Question[0]
}

func LogReason(raw string) (string, string) {
	message := strings.ToLower(raw)
	for _, reason := range []struct{ text, code string }{
		{"address already in use", "address_in_use"}, {"permission denied", "permission_denied"},
		{"no such host", "dns_not_found"}, {"nxdomain", "dns_not_found"},
		{"certificate", "tls_certificate"}, {"tls handshake", "tls_handshake"},
		{"authentication", "authentication"}, {"connection refused", "connection_refused"},
		{"connection reset", "connection_reset"}, {"unreachable", "unreachable"},
		{"timeout", "timeout"}, {"deadline exceeded", "timeout"},
		{"dns", "dns"}, {"inbound", "inbound"}, {"outbound", "outbound"},
		{"connection", "connection"}, {"proxy", "proxy"},
	} {
		if strings.Contains(message, reason.text) {
			return reason.code, reason.text
		}
	}
	return "core_event", "core event"
}
