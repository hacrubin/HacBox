package libcore

import (
	"context"
	"sort"
	"strconv"
	"strings"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
)

func lookupRemoteDNS(domain, server string) (any, error) {
	instanceMu.RLock()
	ctx, inst := mainCtx, mainBox
	instanceMu.RUnlock()
	var fallback adapter.DNSTransport
	if targetTag, ok := agentmcp.ResolveDNSServerAlias(server); ok && targetTag == "dns-physical" {
		if platform := getCurrentPlatform(); platform != nil {
			fallback = &physicalDNS{
				TransportAdapter: dns.NewTransportAdapter(physicalDNSType, "dns-physical", nil),
				platform:         platform,
			}
		}
	}
	return agentmcp.DNSLookupServer(ctx, inst, domain, server, fallback)
}

func testRemoteUDP(ctx context.Context, outbound string) (any, error) {
	instanceMu.RLock()
	inst := mainBox
	instanceMu.RUnlock()
	return agentmcp.UDPTest(ctx, inst, outbound)
}

func remoteConnections(limit int) []map[string]any {
	if limit <= 0 || limit > 200 {
		limit = 200
	}
	instanceMu.RLock()
	tracker := mainTracker
	instanceMu.RUnlock()
	if tracker == nil {
		return []map[string]any{}
	}
	// Snapshot only immutable fields and counters. Do not resolve application
	// owners, serialize addresses, or retain the entire active table.
	tracker.mu.RLock()
	conns := make([]ConnectionSnapshot, 0, min(limit, len(tracker.active)))
	for _, e := range tracker.active {
		conns = append(conns, ConnectionSnapshot{ID: e.id, Network: e.network, Outbound: e.outbound, Rule: e.rule, StartTimeMs: e.startTimeMs, Upload: e.upload.Load(), Download: e.download.Load()})
		if len(conns) == limit {
			break
		}
	}
	tracker.mu.RUnlock()
	sort.Slice(conns, func(i, j int) bool { return conns[i].StartTimeMs > conns[j].StartTimeMs })
	result := make([]map[string]any, 0, len(conns))
	for _, c := range conns {
		result = append(result, map[string]any{"id": c.ID, "network": c.Network, "outbound": agentmcp.Label(c.Outbound), "ruleType": agentmcp.RuleKind(c.Rule), "startTimeMs": c.StartTimeMs, "upload": c.Upload, "download": c.Download})
	}
	return result
}

func remoteLogs(level string, limit int) (any, error) {
	if limit <= 0 {
		limit = 100
	}
	parsed, err := log.ParseLevel(strings.ToLower(level))
	if level != "" && err != nil {
		n, e := strconv.Atoi(level)
		if e != nil || n < 0 || n > int(log.LevelTrace) {
			return nil, agentmcp.ErrInvalid
		}
		parsed = log.Level(n)
	}
	entries := make([]LogEntry, 0, min(limit, 200))
	globalLogHub.mu.RLock()

	for i := 0; i < globalLogHub.count && len(entries) < limit; i++ {
		e := globalLogHub.entries[(globalLogHub.head+globalLogHub.count+maxBufferedLogs-1-i)%maxBufferedLogs]
		if level != "" && int32(parsed) != e.Level {
			continue
		}
		entries = append(entries, e)
	}
	globalLogHub.mu.RUnlock()
	result := make([]map[string]any, 0, len(entries))
	for _, e := range entries {
		reason, summary := agentmcp.LogReason(e.Message)
		result = append(result, map[string]any{"level": e.Level, "timestampMs": e.TimestampMs, "reasonCode": reason, "message": summary})
	}
	return result, nil
}
