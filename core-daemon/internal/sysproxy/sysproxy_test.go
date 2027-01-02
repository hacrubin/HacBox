package sysproxy

import (
	"fmt"
	"slices"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
)

func TestNetworkServiceAcceptsCompleteBypassList(t *testing.T) {
	extra := make([]string, maxCustomBypassEntries)
	for i := range extra {
		extra[i] = fmt.Sprintf("*.office-%d.example.org", i)
	}
	req := protocol.ProxyConfig{Port: 2080, Bypass: MergeBypassDomains(extra)}
	if err := req.Validate(); err != nil {
		t.Fatal(err)
	}
}

func TestSystemProxyDefaultsAndExplicitExtras(t *testing.T) {
	got := MergeBypassDomains(nil)
	if !slices.Equal(got, DefaultBypassDomains) {
		t.Fatalf("defaults changed: %v", got)
	}
	for _, local := range []string{"localhost", "127.*", "10.*", "192.168.*", "*.local", "<local>"} {
		if !slices.Contains(got, local) {
			t.Fatalf("missing %s", local)
		}
	}
	extra := MergeBypassDomains(SplitBypassArg("localhost; office.example,OFFICE.example"))
	if !slices.Equal(extra, append(slices.Clone(got), "office.example")) {
		t.Fatalf("explicit exceptions: %v", extra)
	}
}
