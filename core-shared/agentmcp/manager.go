package agentmcp

import (
	"context"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	box "github.com/sagernet/sing-box"
)

type Status struct {
	Local            string   `json:"local"`
	Tailnet          string   `json:"tailnet"`
	Funnel           string   `json:"funnel"`
	Domain           string   `json:"domain"`
	Active           int64    `json:"active"`
	Requests         int64    `json:"requests"`
	CertDomains      []string `json:"certDomains"`
	FunnelAllowed    bool     `json:"funnelAllowed"`
	TailscaleRunning bool     `json:"tailscaleRunning,omitempty"`
}

type authorization struct {
	epoch uint64
	cfg   Config
	keys  Secrets
}

type Manager struct {
	mu               sync.Mutex
	handler          func(*Call) (any, error)
	logf             atomic.Pointer[func(int, string)]
	auth             atomic.Pointer[authorization]
	epoch            uint64
	recent           atomic.Pointer[Ring]
	active, requests atomic.Int64
	statusMu         sync.Mutex
	status           Status
	instance         *box.Box
	loop             *listener
	stopRemote       func()
}

func New(handler func(*Call) (any, error)) *Manager { return &Manager{handler: handler} }

func (m *Manager) SetLogFunc(fn func(level int, message string)) {
	if fn == nil {
		m.logf.Store(nil)
		return
	}
	m.logf.Store(&fn)
}

func (m *Manager) emitLog(level int, msg string) {
	if p := m.logf.Load(); p != nil && *p != nil {
		(*p)(level, msg)
	}
}

func (m *Manager) Status() Status {
	m.statusMu.Lock()
	s := m.status
	m.statusMu.Unlock()
	if s.Local == "" {
		s.Local = "off"
	}
	if s.Tailnet == "" {
		s.Tailnet = "off"
	}
	if s.Funnel == "" {
		s.Funnel = "off"
	}
	if s.CertDomains == nil {
		s.CertDomains = []string{}
	}
	s.Requests = m.requests.Load()
	s.Active = m.active.Load()
	return s
}

func (m *Manager) Recent() *Ring { return m.recent.Load() }

func (m *Manager) Close() { _ = m.Configure(Config{}, Secrets{}, nil) }

func (m *Manager) Configure(cfg Config, keys Secrets, instance *box.Box, parents ...context.Context) error {
	cfg.defaults()
	if cfg.Enabled() && (!keys.Valid() || cfg.Validate(0, 0) != nil) {
		return ErrInvalid
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	var prev Config
	old := m.auth.Load()
	if old != nil {
		prev = old.cfg
	}
	var ln net.Listener
	if cfg.Local && (m.loop == nil || prev.LocalPort != cfg.LocalPort) {
		var err error
		ln, err = net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(cfg.LocalPort)))
		if err != nil {
			return err
		}
	}
	change := cfg.Tailnet != prev.Tailnet || cfg.Funnel != prev.Funnel || cfg.TailnetPort != prev.TailnetPort || cfg.FunnelPort != prev.FunnelPort || m.instance != instance
	if old == nil || cfg != prev || keys != old.keys || change {
		m.epoch++
	}
	if cfg.Enabled() {
		if cfg.Android && m.recent.Load() == nil {
			m.recent.Store(new(Ring))
		}
		m.auth.Store(&authorization{m.epoch, cfg, keys})
	} else {
		m.auth.Store(nil)
		m.recent.Store(nil)
	}
	if m.loop != nil && (!cfg.Local || ln != nil) {
		m.loop.close()
		m.loop = nil
	}
	if ln != nil {
		m.loop = m.serve(context.Background(), ln, "local", nil)
	}
	if change && m.stopRemote != nil {
		m.stopRemote()
		m.stopRemote = nil
	}
	m.statusMu.Lock()
	m.status.Local = "off"
	if cfg.Local {
		m.status.Local = "ready"
	}
	if change {
		m.status.Tailnet, m.status.Funnel = "off", "off"
		m.status.Domain, m.status.CertDomains, m.status.FunnelAllowed, m.status.TailscaleRunning = "", nil, false, false
		if cfg.Tailnet {
			m.status.Tailnet = "waiting"
		}
		if cfg.Funnel {
			m.status.Funnel = "waiting"
		}
	}
	m.statusMu.Unlock()
	m.instance = nil
	if cfg.Enabled() {
		m.instance = instance
	}
	if cfg.Tailnet || cfg.Funnel {
		if instance != nil && change {
			parent := context.Background()
			if len(parents) > 0 && parents[0] != nil {
				parent = parents[0]
			}
			m.stopRemote = m.watch(parent, instance, cfg)
		}
	}
	return nil
}

type listener struct {
	server *http.Server
	cancel context.CancelFunc
	done   chan struct{}
}

func (m *Manager) serve(ctx context.Context, ln net.Listener, kind string, verify func(context.Context, string) bool) *listener {
	ctx, cancel := context.WithCancel(ctx)
	ep := &endpoint{manager: m, kind: kind, verify: verify}
	if kind == "funnel" {
		ep.limit = &limiter{sources: make(map[netip.Addr]bucket)}
	}
	errLogger := log.New(io.Discard, "", 0)
	if m.logf.Load() != nil {
		errLogger = log.New(&redactedLogWriter{kind: kind, emit: m.emitLog}, "", 0)
	}
	readHeaderTimeout := 15 * time.Second
	readTimeout := 30 * time.Second
	if kind == "tailnet" || kind == "funnel" {
		// net/http computes tlsHandshakeTimeout from min(ReadHeaderTimeout, ReadTimeout, WriteTimeout);
		// keep TLS handshake headroom above the 45s cold ACME issuance budget.
		readHeaderTimeout = 50 * time.Second
		readTimeout = 60 * time.Second
	}
	srv := &http.Server{
		Handler:           ep,
		ErrorLog:          errLogger,
		BaseContext:       func(net.Listener) context.Context { return ctx },
		ReadHeaderTimeout: readHeaderTimeout,
		ReadTimeout:       readTimeout,
		WriteTimeout:      2 * time.Minute,
		IdleTimeout:       45 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	if kind == "funnel" {
		srv.ConnContext = funnelContext
	}
	l := &listener{server: srv, cancel: cancel, done: make(chan struct{})}
	go func() { defer close(l.done); _ = srv.Serve(ln) }()
	return l
}

func (l *listener) close() {
	if l == nil {
		return
	}
	l.cancel()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if l.server.Shutdown(ctx) != nil {
		_ = l.server.Close()
	}
	// Serve closes its listener even when Shutdown wins the startup race.
	<-l.done
}
