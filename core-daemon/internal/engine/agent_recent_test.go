package engine

import (
	"bytes"
	"encoding/json"
	"errors"
	"net"
	"testing"
	"unsafe"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/sagernet/sing-box/adapter"
	tun "github.com/sagernet/sing-tun"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func TestAgentRecentFlowBurst(t *testing.T) {
	e := new(Engine)
	tracker := NewTrafficTracker()
	tracker.recent = &e.recent
	for i := range 10000 {
		f := tracker.RoutedFlow(nil, adapter.InboundContext{Network: "udp", Domain: "hidden-value", Destination: M.Socksaddr{Fqdn: "hidden-value.test", Port: 443}}, nil, nil)
		f.AttachFlow(nil)
		f.CountForward(i)
		if i%2 == 0 {
			f.CloseFlow(tun.FlowCloseReset)
		} else {
			f.CloseFlow(tun.FlowCloseFinished)
		}
		f.CloseFlow(tun.FlowCloseReset)
	}
	recent := e.RecentConnections(0, false)
	failed := e.RecentConnections(0, true)
	if tracker.Count() != 0 || len(recent) != 200 || len(failed) != 100 || recent[0].Upload != 9999 || failed[0].Upload != 9998 || recent[199].Upload != 9800 {
		t.Fatal("ring lost order or retained closed connections")
	}
	data, _ := json.Marshal(recent)
	if bytes.Contains(data, []byte("hidden-value")) {
		t.Fatal("ring leaked metadata")
	}
	if recent[0].DestinationHostMasked != "***" || recent[0].DestinationPort != 443 || recent[0].RuleType != "final" || recent[0].ReasonCode != "closed" || failed[0].ReasonCode != "connection_reset" {
		t.Fatal("incomplete desktop failure details")
	}
	upper := unsafe.Sizeof(agentmcp.Ring{})
	if upper >= 64<<10 {
		t.Fatal("ring exceeds budget")
	}
	t.Logf("ring including all variable labels=%d bytes", upper)
}

type handshakeReporter struct {
	net.Conn
	reports int
}

func (c *handshakeReporter) HandshakeFailure(error) error { c.reports++; return nil }

func TestAgentRecentPreservesHandshakeFailure(t *testing.T) {
	left, right := net.Pipe()
	defer right.Close()
	f := &handshakeReporter{Conn: left}
	tracker := NewTrafficTracker()
	tracker.recent = new(agentmcp.Ring)
	c := tracker.RoutedConnection(nil, f, adapter.InboundContext{Network: "tcp"}, nil, nil)
	_ = N.CloseOnHandshakeFailure(c, nil, errors.New("hidden-value"))
	failures := tracker.recent.List(5, true)
	if f.reports != 1 || len(failures) != 1 || tracker.Count() != 0 || failures[0].Error != "connection failed" || failures[0].ReasonCode != "handshake_failed" {
		t.Fatal("unexpected failure forwarding or summary")
	}
}
