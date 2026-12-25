package agentmcp

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

var blockedProbeRanges = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"), netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"), netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("240.0.0.0/4"), netip.MustParsePrefix("168.63.129.16/32"),
	netip.MustParsePrefix("2001::/32"), netip.MustParsePrefix("2002::/16"),
}

func publicProbeIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	if ip.Zone() != "" || !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Is6() && ip.As16()[0]>>5 != 1 {
		return false
	}
	for _, p := range blockedProbeRanges {
		if p.Contains(ip) {
			return false
		}
	}
	return true
}

type probeLookup func(context.Context, string) ([]netip.Addr, error)
type probeDial func(context.Context, string, M.Socksaddr) (net.Conn, error)

// Resolve once per connection and pass only a checked literal to the outbound.
// The original host remains in Host and TLS SNI. No second lookup on redirects.
func probeClient(request context.Context, lookup probeLookup, dial probeDial) *http.Client {
	tr := &http.Transport{DisableKeepAlives: true, DisableCompression: true, MaxResponseHeaderBytes: 32768}
	tr.DialContext = func(dialCtx context.Context, network, address string) (net.Conn, error) {
		// net/http may detach the dial context from the request deadline.
		ctx, cancel := context.WithCancel(request)
		defer cancel()
		stop := context.AfterFunc(dialCtx, cancel)
		defer stop()
		host, port, err := net.SplitHostPort(address)
		if err != nil {
			return nil, ErrInvalid
		}
		n, err := strconv.ParseUint(port, 10, 16)
		if err != nil || n == 0 {
			return nil, ErrInvalid
		}
		ip, err := netip.ParseAddr(host)
		ips := []netip.Addr{ip}
		if err != nil {
			ips, err = lookup(ctx, host)
			if err != nil {
				return nil, err
			}
			if len(ips) == 0 {
				return nil, unavailable
			}
		}
		for _, addr := range ips {
			if !publicProbeIP(addr) {
				return nil, ErrInvalid
			}
		}
		// Try the other address family second and reserve time for fallback.
		// Bound fan-out even when the resolver supplies a large RRset.
		targets := []netip.Addr{ips[0].Unmap()}
		for _, addr := range ips[1:] {
			if addr.Unmap().Is4() != targets[0].Is4() {
				targets = append(targets, addr.Unmap())
				break
			}
		}
		for _, addr := range ips[1:] {
			if len(targets) == 4 {
				break
			}
			if !slices.Contains(targets, addr.Unmap()) {
				targets = append(targets, addr.Unmap())
			}
		}
		for i, addr := range targets {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			attempt := ctx
			var finish context.CancelFunc
			if deadline, ok := ctx.Deadline(); ok && i+1 < len(targets) {
				rem := time.Until(deadline)
				slice := min(2*time.Second, max(rem/time.Duration(len(targets)-i), min(1500*time.Millisecond, rem/2)))
				attempt, finish = context.WithTimeout(ctx, slice)
			}
			var conn net.Conn
			conn, err = dial(attempt, "tcp", M.Socksaddr{Addr: addr, Port: uint16(n)})
			if finish != nil {
				finish()
			}
			if err == nil {
				return conn, nil
			}
		}
		return nil, err
	}
	return &http.Client{Transport: tr, Timeout: 8 * time.Second, CheckRedirect: func(req *http.Request, via []*http.Request) error {
		if len(via) > 3 || !probeURL(req.URL) {
			return ErrInvalid
		}
		req.Header.Del("Referer")
		return nil
	}}
}

func probeURL(u *url.URL) bool {
	return (u.Scheme == "http" || u.Scheme == "https") && u.User == nil && u.Hostname() != "" && !strings.Contains(u.Hostname(), "%")
}

func probeTag(tag string) string {
	if id, ok := strings.CutPrefix(tag, "node:"); ok {
		return "node_" + id
	}
	return strings.TrimPrefix(tag, "pg:")
}

func probeDNSOptions(mgr adapter.DNSTransportManager, direct bool) adapter.DNSQueryOptions {
	opts := adapter.DNSQueryOptions{Timeout: 5 * time.Second, DisableCache: true, DisableOptimisticCache: true}
	if mgr != nil {
		tag := "dns-remote"
		if direct {
			tag = "dns-direct"
		}
		opts.Transport, _ = mgr.Transport(tag)
	}
	return opts
}

func WebProbe(ctx context.Context, inst *box.Box, outbound, raw, method string, egress bool) (any, error) {
	if ctx == nil || inst == nil || inst.Outbound() == nil {
		return nil, unavailable
	}
	ob := inst.Outbound().Default()
	if outbound != "" {
		ob, _ = inst.Outbound().Outbound(probeTag(outbound))
	}
	if ob == nil {
		return nil, ErrInvalid
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	router := service.FromContext[adapter.DNSRouter](ctx)
	mgr := service.FromContext[adapter.DNSTransportManager](ctx)
	opts := probeDNSOptions(mgr, ob.Type() == "direct" || coreruntime.IsDirectOutbound(ob, "tcp"))
	lookup := func(ctx context.Context, host string) ([]netip.Addr, error) {
		if router == nil {
			return nil, unavailable
		}
		ips, err := router.Lookup(ctx, host, opts)
		if mgr != nil && mgr.FakeIP() != nil && mgr.FakeIP().Store() != nil {
			for _, ip := range ips {
				if mgr.FakeIP().Store().Contains(ip) {
					return nil, ErrInvalid
				}
			}
		}
		return ips, err
	}
	return runWebProbe(ctx, probeClient(ctx, lookup, ob.DialContext), ob.Tag(), raw, method, egress)
}

func runWebProbe(ctx context.Context, client *http.Client, tag, raw, method string, egress bool) (any, error) {
	if egress {
		raw = "https://api.ipquery.io/?format=json"
		method = "GET"
	}
	if method == "" {
		method = "HEAD"
	}
	if len(raw) > 4096 || method != "HEAD" && method != "GET" {
		return nil, ErrInvalid
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, raw, nil)
	if err != nil || !probeURL(req.URL) {
		return nil, ErrInvalid
	}
	start := time.Now()
	res, err := client.Do(req)
	out := map[string]any{"outbound": Label(tag), "latencyMs": time.Since(start).Milliseconds(), "success": false}
	if err != nil {
		if errors.Is(err, ErrInvalid) {
			return nil, ErrInvalid
		}
		out["error"] = "connection"
		if errors.Is(err, context.DeadlineExceeded) {
			out["error"] = "timeout"
		}
		return out, nil
	}
	defer res.Body.Close()
	if egress {
		if res.StatusCode != 200 || !egressView(res.Body, out) {
			out["error"] = "provider"
			return out, nil
		}
	} else {
		out["statusCode"] = res.StatusCode
		out["finalHost"] = Label(res.Request.URL.Hostname())
		if res.Request.URL.Hostname() != req.URL.Hostname() {
			out["location"] = out["finalHost"]
		}
		if loc, err := res.Location(); err == nil && probeURL(loc) {
			out["location"] = Label(loc.Hostname())
		}
		for header, field := range map[string]string{"Server": "server", "Cf-Mitigated": "cfMitigated"} {
			if v := res.Header.Get(header); v != "" && len(v) <= 96 && !strings.ContainsAny(v, "?&=:@\\") {
				out[field] = Label(v)
			}
		}
	}
	out["success"] = true
	return out, nil
}

func egressView(r io.Reader, out map[string]any) bool {
	var x struct {
		IP       string
		Location struct {
			Country string `json:"country_code"`
		}
		ISP struct {
			ASN      any
			Org, ISP string
		}
		Risk struct {
			Mobile *bool    `json:"is_mobile"`
			DC     *bool    `json:"is_datacenter"`
			Score  *float64 `json:"risk_score"`
			Proxy  bool     `json:"is_proxy"`
			VPN    bool     `json:"is_vpn"`
			Tor    bool     `json:"is_tor"`
		}
	}
	if json.NewDecoder(io.LimitReader(r, 32768)).Decode(&x) != nil {
		return false
	}
	ip, err := netip.ParseAddr(x.IP)
	if err != nil || !publicProbeIP(ip) {
		return false
	}
	out["ipMasked"] = maskDNSAnswer(ip, nil).Masked
	if len(x.Location.Country) == 2 {
		out["countryCode"] = strings.ToUpper(x.Location.Country)
	}
	org := x.ISP.Org
	if org == "" {
		org = x.ISP.ISP
	}
	out["org"] = Label(org)
	switch v := x.ISP.ASN.(type) {
	case string:
		out["asn"] = Label(v)
	case float64:
		out["asn"] = strconv.Itoa(int(v))
	}
	risk := x.Risk
	kind, quality := "UNKNOWN", "UNKNOWN"
	if risk.DC != nil && risk.Mobile != nil {
		kind = "RESIDENTIAL"
		if *risk.Mobile {
			kind = "MOBILE"
		} else if *risk.DC {
			kind = "DATACENTER"
		}
		out["isProxyOrVpn"] = risk.Proxy || risk.VPN || risk.Tor
	}
	if n := risk.Score; n != nil && *n >= 0 && *n <= 100 {
		switch {
		case *n <= 15:
			quality = "CLEAN"
		case *n <= 35:
			quality = "GOOD"
		case *n <= 65:
			quality = "MODERATE"
		default:
			quality = "RISKY"
		}
	}
	out["ipType"] = kind
	out["quality"] = quality
	return true
}
