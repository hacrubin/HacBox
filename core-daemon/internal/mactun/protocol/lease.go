package protocol

import (
	"errors"
	"fmt"
	"net/netip"
	"sync"
	"time"
)

// Device owns the helper's copy of the utun descriptor. Routes belong to
// that interface and DNS to a temporary SystemConfiguration session.
type Device interface {
	Descriptor() int
	AddRoutes([]netip.Prefix) error
	PublishDNS() error
	Check() error
	Close() error
}

// Each type of lease has one owner on a separate connection. The listener
// assigns IDs so a late disconnect cannot release a new lease.
type Server struct {
	Open         func(Config) (Device, error)
	Proxy        Proxy
	OwnsListener func(pid, port int) bool

	mu           sync.Mutex
	proxyOwner   uint64
	proxyPending bool
	owner        uint64
	dev          Device
	routes       []netip.Prefix
	active       bool
	stopped      bool
	lastUse      time.Time
}

// peer and pid come from the authenticated XPC connection, never the request.
func (s *Server) Handle(peer uint64, pid, op int, raw []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.stopped || peer == 0 || (op != Prepare && op != EnableProxy && op != RefreshProxy && len(raw) != 0) {
		return -1, errors.New("invalid network session")
	}
	s.lastUse = time.Now()
	switch op {
	case Ping:
		return -1, nil
	case EnableProxy, RefreshProxy:
		return -1, s.proxyRequest(peer, pid, op, raw)
	case Prepare:
		if s.dev != nil || s.proxyOwner == peer {
			return -1, errors.New("another HacBox TUN session is in use")
		}
		cfg, err := Decode(raw)
		if err != nil {
			return -1, err
		}
		routes, err := cfg.Routes()
		if err != nil {
			return -1, err
		}
		dev, err := s.Open(cfg)
		if err != nil {
			return -1, fmt.Errorf("create utun: %w", err)
		}
		s.dev, s.owner, s.routes = dev, peer, routes
		return dev.Descriptor(), nil
	case Activate:
		if s.owner != peer || s.active {
			return -1, errors.New("no prepared TUN lease for this connection")
		}
		if err := s.dev.AddRoutes(s.routes); err != nil {
			return -1, errors.Join(fmt.Errorf("apply tunnel routes: %w", err), s.closeLocked())
		}
		if err := s.dev.PublishDNS(); err != nil {
			return -1, errors.Join(fmt.Errorf("publish tunnel DNS: %w", err), s.closeLocked())
		}
		s.active = true
		s.routes = nil
		return -1, nil
	case Check:
		if s.owner != peer || !s.active {
			return -1, errors.New("no active TUN lease for this connection")
		}
		if err := s.dev.Check(); err != nil {
			return -1, errors.Join(err, s.closeLocked())
		}
		return -1, nil
	case Release:
		if s.proxyOwner == peer {
			err := s.restoreProxy()
			// pid == 0 denotes XPC invalidation. Only an explicit release
			// from a live peer can be retried by that peer.
			if err != nil && pid > 0 {
				s.proxyOwner = peer
			}
			return -1, err
		}
		if s.owner == peer {
			return -1, s.closeLocked()
		}
		return -1, nil
	default:
		return -1, errors.New("unknown network operation")
	}
}

func (s *Server) closeLocked() error {
	if s.dev == nil {
		return nil
	}
	err := s.dev.Close()
	s.owner, s.dev, s.active, s.routes = 0, nil, false, nil
	return err
}

func (s *Server) Shutdown() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.stopped = true
	err := s.closeLocked()
	if s.proxyOwner != 0 || s.proxyPending {
		err = errors.Join(err, s.restoreProxy())
	}
	return err
}

// StopIfIdle makes the inactivity decision and prevents new leases under the
// same lock. launchd can start a fresh helper on the next authorized request.
func (s *Server) StopIfIdle(before time.Time) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.dev != nil || s.proxyOwner != 0 || s.proxyPending || !s.lastUse.Before(before) {
		return false
	}
	s.stopped = true
	return true
}
