//go:build cgo

package mactun

import (
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
)

func TestIsolationBlocksXPCBeforeBundleProbe(t *testing.T) {
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	previous := validBundle
	defer func() { validBundle = previous }()
	validBundle = func() bool { t.Fatal("bundle probe in isolated mode"); return true }
	if Supported() || Ping() == nil {
		t.Fatal("isolated service probe")
	}
	if session, err := AcquireProxy(2080, nil); session != nil || err != nil {
		t.Fatal("isolated proxy request contacted the service")
	}
	client, fd, err := Prepare(protocol.Config{MTU: 1500})
	if client != nil || fd != -1 || err == nil {
		t.Fatal("isolated device request")
	}
}
