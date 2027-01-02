package protocol

import (
	"context"
	"errors"
	"net/netip"
	"strings"
	"unicode"

	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
)

// The helper derives the host (127.0.0.1), service IDs, original values and
// recovery path itself. None may be supplied by the unprivileged client.
type ProxyConfig struct {
	Port   int      `json:"port"`
	Bypass []string `json:"bypass"`
}

func (c ProxyConfig) Validate() error {
	if c.Port < 1024 || c.Port > 65535 || len(c.Bypass) > 128 {
		return errors.New("invalid local proxy port or too many exceptions")
	}
	for _, name := range c.Bypass {
		if name == "<local>" {
			continue
		}
		if !validException(name) {
			return errors.New("invalid proxy exception")
		}
	}
	return nil
}

func validException(name string) bool {
	if len(name) == 0 || len(name) > 255 || strings.Trim(name, "*.") == "" {
		return false
	}
	if strings.ContainsAny(name, ":/") {
		if ip, err := netip.ParseAddr(name); err == nil {
			return ip.Zone() == ""
		}
		subnet, err := netip.ParsePrefix(name)
		return err == nil && subnet.Bits() > 0
	}
	return !strings.ContainsFunc(name, func(r rune) bool {
		return !unicode.IsLetter(r) && !unicode.IsDigit(r) && !strings.ContainsRune(".*-_", r)
	})
}

// Proxy is backed by the same per-service restore policy as the ordinary core.
type Proxy interface {
	Enable(context.Context, int, []string) error
	Refresh(context.Context, int, []string) error
	Clear(context.Context, bool, int) error
}

func (s *Server) proxyRequest(peer uint64, pid, op int, raw []byte) error {
	if s.Proxy == nil || s.OwnsListener == nil || pid <= 0 || s.owner == peer {
		return errors.New("invalid network service peer")
	}
	if op == EnableProxy && s.proxyOwner != 0 {
		return proxyerr.Deferred
	}
	if op == RefreshProxy && s.proxyOwner != peer {
		return proxyerr.Changed
	}
	var cfg ProxyConfig
	if err := decodeRequest(raw, &cfg); err != nil {
		return err
	}
	if err := cfg.Validate(); err != nil {
		return err
	}
	if !s.OwnsListener(pid, cfg.Port) {
		return errors.New("the running HacBox core does not own this local proxy listener")
	}
	ctx := context.Background()
	if op == RefreshProxy {
		return s.Proxy.Refresh(ctx, cfg.Port, cfg.Bypass)
	}
	if s.proxyPending {
		if err := s.restoreProxy(); err != nil {
			return err
		}
	}
	if err := s.Proxy.Enable(ctx, cfg.Port, cfg.Bypass); err != nil {
		// A failed publication may leave committed preferences to recover.
		s.proxyPending = true
		return err
	}
	s.proxyOwner = peer
	return nil
}

func (s *Server) restoreProxy() error {
	s.proxyOwner = 0
	err := s.Proxy.Clear(context.Background(), false, 0)
	s.proxyPending = err != nil
	return err
}

// RecoverProxy runs before the listener starts and retries failed restoration
// after a disconnect. A different core's live session is never interrupted.
func (s *Server) RecoverProxy(startup bool) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.stopped || s.Proxy == nil || s.proxyOwner != 0 || (!startup && !s.proxyPending) {
		return nil
	}
	return s.restoreProxy()
}
