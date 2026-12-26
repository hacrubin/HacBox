//go:build linux

package winbridge

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"sync"
	"time"

	"github.com/cilium/ebpf"
	"github.com/cilium/ebpf/link"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"golang.org/x/sys/unix"
)

const cgroupRoot = "/sys/fs/cgroup"

// Bridge owns a single unpinned link set. Lock order is mu, then session.rules.
// Workers never wait on mu: the fatal finalizer runs outside their WaitGroup.
type Bridge struct {
	mu      sync.Mutex
	active  *linuxSession
	standby bool
}

type linuxSession struct {
	owner            *Bridge
	cfg              Config
	ctx              context.Context
	cancel           context.CancelFunc
	fatal            sync.Once
	workers          sync.WaitGroup
	obj              bridgeObjects
	links, listeners resources
	config           hookConfig

	rules              sync.Mutex
	matcher            *linuxMatcher
	ids                map[processID]uint32
	executables        map[executableID]struct{}
	nextExecutableScan time.Time
	warnedProc         bool
	warnedLimit        bool
	warnedFiles        bool

	udpMu    sync.Mutex
	udp      map[routeKey]*packetFlow
	tcpSlots chan struct{}
	failures relayFailures
}

// New defers privileged operations until a nonempty selection needs interception.
func New() *Bridge { return &Bridge{} }

// KernelSupported is a discovery hint for desktops that have not installed
// the service yet. Only the running daemon can verify its effective privileges.
func KernelSupported() bool { return kernelPrereqs() == nil }

// Available reports whether this daemon can use the native hooks.
func Available(string) bool {
	return probeLinux() == nil && hooks.ready(time.Now(), func() bool {
		var obj bridgeObjects
		if err := loadBridgeObjects(&obj, nil); err != nil {
			return false
		}
		return obj.Close() == nil
	})
}

var hooks hookProbe

type hookProbe struct {
	mu    sync.Mutex
	ok    bool
	retry time.Time
}

// Avoid allocating route maps on every status poll. A temporary load failure
// must not hide a healthy service until restart. Start always loads afresh.
func (p *hookProbe) ready(now time.Time, probe func() bool) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if !p.ok && !now.Before(p.retry) {
		p.ok = probe()
		p.retry = now.Add(5 * time.Second)
	}
	return p.ok
}

func kernelPrereqs() error {
	if _, err := os.Stat(cgroupRoot + "/cgroup.controllers"); err != nil {
		return fmt.Errorf("eBPF requires a unified cgroup v2 mount: %w", err)
	}
	if _, err := os.Stat("/sys/kernel/btf/vmlinux"); err != nil {
		return fmt.Errorf("eBPF requires kernel BTF (CONFIG_DEBUG_INFO_BTF): %w", err)
	}
	return nil
}

func probeLinux() error {
	if err := kernelPrereqs(); err != nil {
		return err
	}
	status, err := os.ReadFile("/proc/self/status")
	if err != nil {
		return err
	}
	if err := checkLinuxCaps(string(status)); err != nil {
		return err
	}
	dir, err := os.Open(cgroupRoot)
	if err != nil {
		return err
	}
	defer dir.Close()
	_, err = link.QueryPrograms(link.QueryOptions{Target: int(dir.Fd()), Attach: ebpf.AttachCgroupInet4GetPeername})
	if err != nil {
		return fmt.Errorf("eBPF cgroup socket hooks unavailable (check CONFIG_CGROUP_BPF and service permissions): %w", err)
	}
	return nil
}

// IsActive only reports a fully attached generation.
func (b *Bridge) IsActive() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.active != nil && b.active.ctx.Err() == nil
}

// IsStandby reports the empty allowlist without installing hooks.
func (b *Bridge) IsStandby() bool { b.mu.Lock(); defer b.mu.Unlock(); return b.standby }

// Start installs response translation before permitting any rewrites. Nothing
// is pinned to bpffs, so even process termination releases all cgroup links.
func (b *Bridge) Start(cfg Config) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.stop()
	matcher := newLinuxMatcher(cfg.BypassMode, cfg.Entries)
	if !cfg.BypassMode && matcher.isEmpty() {
		b.standby = true
		return nil
	}
	if err := probeLinux(); err != nil {
		return err
	}
	uid := os.Getuid()
	if desktop, _, ok := userfile.ParseOwnerSpec(cfg.OwnerSpec); ok {
		uid = desktop
	}
	if uid == 0 {
		return errors.New("eBPF requires the desktop user's UID; reinstall the HacBox service from the desktop")
	}
	ctx, cancel := context.WithCancel(context.Background())
	s := &linuxSession{owner: b, cfg: cfg, ctx: ctx, cancel: cancel, matcher: matcher,
		config: hookConfig{UID: uint32(uid), Self: uint32(os.Getpid()), Ready: 1},
		udp:    make(map[routeKey]*packetFlow), tcpSlots: make(chan struct{}, 1024)}
	if err := s.start(cgroupRoot, netip.IPv6Loopback()); err != nil {
		s.close()
		return fmt.Errorf("start eBPF transparent proxy: %w", err)
	}
	b.active = s
	return nil
}

// Publish ports only once both the TCP listener and all UDP slots are bound.
func (s *linuxSession) bindFamily(i int, addr netip.Addr) error {
	endpoint := netip.AddrPortFrom(addr, 0)
	family := "4"
	if addr.Is6() {
		family = "6"
	}
	ln, err := net.ListenTCP("tcp"+family, net.TCPAddrFromAddrPort(endpoint))
	if err != nil {
		return fmt.Errorf("bind TCP relay %s: %w", addr, err)
	}
	bound := resources{ln}
	var sockets [udpSlots]*net.UDPConn
	for j := range sockets {
		sockets[j], err = net.ListenUDP("udp"+family, net.UDPAddrFromAddrPort(endpoint))
		if err != nil {
			s.cfg.warn(bound.close())
			return fmt.Errorf("bind UDP relay %s: %w", addr, err)
		}
		bound.add(sockets[j])
	}
	s.listeners = append(s.listeners, bound...)
	s.config.TCP[i] = uint32(ln.Addr().(*net.TCPAddr).Port)
	s.workers.Go(func() { s.accept(ln) })
	for j, sock := range sockets {
		s.config.UDP[i][j] = uint32(sock.LocalAddr().(*net.UDPAddr).Port)
		s.workers.Go(func() { s.receive(sock) })
	}
	return nil
}

func (s *linuxSession) start(path string, v6 netip.Addr) error {
	if err := loadBridgeObjects(&s.obj, nil); err != nil {
		return fmt.Errorf("load socket programs (check kernel BTF, BPF permissions and memlock limit): %w", err)
	}
	fd, err := unix.Socket(unix.AF_INET, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return err
	}
	s.config.Netns, err = unix.GetsockoptUint64(fd, unix.SOL_SOCKET, unix.SO_NETNS_COOKIE)
	unix.Close(fd)
	if err != nil {
		return fmt.Errorf("read SO_NETNS_COOKIE: %w", err)
	}
	s.config.UDPIdleMillis = uint32(udpIdle / time.Millisecond)
	if err := s.config.configureBtrfs(); err != nil {
		s.cfg.warn(fmt.Errorf("cannot identify Btrfs executables for eBPF: %w", err))
	}
	if err := s.bindFamily(0, netip.MustParseAddr("127.0.0.1")); err != nil {
		return err
	}
	if err := s.bindFamily(1, v6); err != nil {
		if !errors.Is(err, unix.EADDRNOTAVAIL) && !errors.Is(err, unix.EAFNOSUPPORT) && !errors.Is(err, unix.EPROTONOSUPPORT) {
			return err
		}
		s.cfg.warn(fmt.Errorf("IPv6 loopback unavailable, using IPv4 only: %w", err))
	}
	if err := s.refresh(s.matcher, s.config.Ready); err != nil {
		return err
	}
	group, err := os.Open(path)
	if err != nil {
		return err
	}
	defer group.Close()
	release, err := link.AttachRawLink(link.RawLinkOptions{
		Target: int(group.Fd()), Attach: ebpf.AttachCgroupInetSockRelease, Program: s.obj.ReleaseUdp,
	})
	if err != nil {
		return fmt.Errorf("attach UDP release: %w", err)
	}
	s.links.add(release)
	hooks := [][2]struct {
		kind ebpf.AttachType
		prog *ebpf.Program
	}{
		{{ebpf.AttachCgroupInet4GetPeername, s.obj.Getpeername4}, {ebpf.AttachCgroupInet6GetPeername, s.obj.Getpeername6}},
		{{ebpf.AttachCGroupUDP4Recvmsg, s.obj.Recvmsg4}, {ebpf.AttachCGroupUDP6Recvmsg, s.obj.Recvmsg6}},
		{{ebpf.AttachCGroupUDP4Sendmsg, s.obj.Sendmsg4}, {ebpf.AttachCGroupUDP6Sendmsg, s.obj.Sendmsg6}},
		{{ebpf.AttachCGroupInet4Connect, s.obj.Connect4}, {ebpf.AttachCGroupInet6Connect, s.obj.Connect6}},
	}
	for _, pair := range hooks {
		for i, hook := range pair {
			if s.config.TCP[i] == 0 {
				continue
			}
			// Require a kernel-owned bpf_link. Legacy persistent attaches can outlive a crash.
			l, err := link.AttachRawLink(link.RawLinkOptions{Target: int(group.Fd()), Attach: hook.kind, Program: hook.prog})
			if err != nil {
				return fmt.Errorf("attach %s: %w", hook.kind, err)
			}
			s.links.add(l)
		}
	}
	if err := s.obj.Config.Put(uint32(0), s.config); err != nil {
		return err
	}
	s.workers.Go(s.monitor)
	return nil
}

// UpdateMatcher leaves established relays intact. A rule change invalidates
// stale owner records by epoch before the caller can observe success.
func (b *Bridge) UpdateMatcher(bypass bool, entries []model.PerAppEntry) bool {
	next := newLinuxMatcher(bypass, entries)
	b.mu.Lock()
	defer b.mu.Unlock()
	s := b.active
	if s == nil || s.ctx.Err() != nil || (!bypass && next.isEmpty()) {
		return false
	}
	s.rules.Lock()
	defer s.rules.Unlock()
	if err := s.refresh(next, s.config.Ready+1); err != nil {
		// The caller already owns the synchronous rebuild on false.
		s.cfg.warn(fmt.Errorf("update eBPF applications: %w", err))
		return false
	}
	s.matcher = next
	return true
}

// Stop detaches all hooks before releasing their listeners or backing maps.
func (b *Bridge) Stop() { b.mu.Lock(); defer b.mu.Unlock(); b.stop() }
func (b *Bridge) stop() {
	b.standby = false
	if b.active != nil {
		b.active.close()
		b.active = nil
	}
}
func (s *linuxSession) close() {
	s.cancel()
	s.cfg.warn(s.links.close())
	s.cfg.warn(s.listeners.close())
	s.workers.Wait()
	s.failures.flush(s.cfg)
	if s.obj.Config != nil {
		s.cfg.warn(s.obj.Close())
	}
}
func (s *linuxSession) fail(err error) {
	if s.ctx.Err() != nil {
		return
	}
	s.fatal.Do(func() {
		s.cfg.warn(err)
		s.cancel()
		go func() {
			b := s.owner
			b.mu.Lock()
			current := b.active == s
			if current {
				b.stop()
			}
			b.mu.Unlock()
			if current {
				s.cfg.reportFailure(err.Error())
			}
		}()
	})
}

func (s *linuxSession) destination(key routeKey) (originalTarget, netip.AddrPort, error) {
	var t originalTarget
	if key.Proto == unix.IPPROTO_UDP {
		if err := s.obj.Datagrams.Lookup(key, &t); err == nil {
			dst, err := t.destination(key.Family)
			return t, dst, err
		} else if !errors.Is(err, ebpf.ErrKeyNotExist) {
			return t, netip.AddrPort{}, err
		}
	}
	if err := s.obj.Routes.Lookup(key, &t); err != nil {
		return t, netip.AddrPort{}, err
	}
	// Only queued UDP sends can use the one-second release grace in bridge.c.
	// A TCP accept similarly needs a recent kernel-issued destination.
	ageLimit := 10 * time.Second
	if key.Proto == unix.IPPROTO_UDP {
		ageLimit = time.Second
	}
	var ts unix.Timespec
	if err := unix.ClockGettime(unix.CLOCK_MONOTONIC, &ts); err != nil {
		return t, netip.AddrPort{}, err
	}
	if time.Duration(ts.Nano()-int64(t.Since)) > ageLimit {
		return t, netip.AddrPort{}, ebpf.ErrKeyNotExist
	}
	dst, err := t.destination(key.Family)
	return t, dst, err
}

func keyFor(peer netip.AddrPort, proto uint32, port int) routeKey {
	family := uint32(unix.AF_INET)
	if peer.Addr().Is6() {
		family = unix.AF_INET6
	}
	return routeKey{family, proto, uint32(peer.Port()), uint32(port)}
}

// Resource pressure and per-peer errors do not invalidate a listening socket.
func (s *linuxSession) retryListener(err error, delay *time.Duration) bool {
	if s.ctx.Err() != nil {
		return false
	}
	for _, cause := range []error{
		unix.EMFILE, unix.ENFILE, unix.ENOBUFS, unix.ENOMEM, unix.EAGAIN, unix.EINTR,
		unix.ECONNABORTED, unix.ECONNREFUSED, unix.ENETUNREACH, unix.EHOSTUNREACH,
	} {
		if !errors.Is(err, cause) {
			continue
		}
		if *delay == 0 {
			s.cfg.warn(fmt.Errorf("retry eBPF relay listener: %w", err))
			*delay = 5 * time.Millisecond
		} else {
			*delay = min(2**delay, time.Second)
		}
		select {
		case <-s.ctx.Done():
			return false
		case <-time.After(*delay):
			return true
		}
	}
	s.fail(err)
	return false
}

func (s *linuxSession) accept(ln net.Listener) {
	var delay time.Duration
	port := ln.Addr().(*net.TCPAddr).Port
	for {
		c, err := ln.Accept()
		if err != nil {
			if s.retryListener(err, &delay) {
				continue
			}
			return
		}
		delay = 0
		peer := c.RemoteAddr().(*net.TCPAddr).AddrPort()
		_, dst, err := s.destination(keyFor(peer, unix.IPPROTO_TCP, port))
		if err != nil || !peer.Addr().IsLoopback() {
			c.Close()
			continue
		}
		select {
		case s.tcpSlots <- struct{}{}:
			s.workers.Go(func() {
				defer func() { <-s.tcpSlots }()
				defer c.Close()
				if err := relayTCP(s.ctx, c, dst, s.cfg.MixedPort); err != nil && s.ctx.Err() == nil && !errors.Is(err, net.ErrClosed) {
					s.failures.tcp.Add(1)
				}
			})
		default:
			c.Close()
			s.failures.busy.Add(1)
		}
	}
}
