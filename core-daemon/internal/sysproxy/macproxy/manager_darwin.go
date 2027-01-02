package macproxy

import (
	"context"
	"net"
	"strconv"
	"time"
)

func New(dir string) *Manager {
	return &Manager{dir: dir, services: macReadServices, apply: macApplyChanges, reachable: ListenerReachable}
}

func ListenerReachable(ctx context.Context, port int) bool {
	d := net.Dialer{Timeout: time.Second}
	conn, err := d.DialContext(ctx, "tcp4", "127.0.0.1:"+strconv.Itoa(port))
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func Check(port int) error {
	cfg, err := macReadEffective()
	if err != nil {
		return err
	}
	return cfg.check(port)
}
