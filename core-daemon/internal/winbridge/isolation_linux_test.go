//go:build linux

package winbridge

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	M "github.com/sagernet/sing/common/metadata"
)

// This suite must run under unshare --net with only loopback up. A fresh
// cgroup holds just the helper child. Neither the host nor its root cgroup
// receives a hook, even if setup fails partway through.
func TestIsolatedHooks(t *testing.T) {
	if os.Getenv("HACBOX_ISOLATED_BRIDGE") != "1" {
		t.Skip("requires an isolated Linux network namespace")
	}
	requireLoopbackNamespace(t)
	t.Run("dual-stack", func(t *testing.T) { runIsolatedHooks(t, false) })
	t.Run("ipv4-only", func(t *testing.T) { runIsolatedHooks(t, true) })
}

func requireLoopbackNamespace(t *testing.T) {
	t.Helper()
	self, e1 := os.Stat("/proc/self/ns/net")
	initNS, e2 := os.Stat("/proc/1/ns/net")
	ifaces, e3 := net.Interfaces()
	if e1 != nil || e2 != nil || e3 != nil || os.SameFile(self, initNS) || len(ifaces) != 1 || ifaces[0].Name != "lo" {
		t.Fatal("expected private loopback-only namespace")
	}
}

func testSubvolume(t *testing.T, path string, args ...string) {
	t.Helper()
	bin, err := exec.LookPath("btrfs")
	if err != nil {
		t.Fatal(err)
	}
	cmd := append([]string{"subvolume"}, args...)
	if out, err := exec.Command(bin, append(cmd, path)...).CombinedOutput(); err != nil {
		t.Fatalf("create test subvolume: %v: %s", err, out)
	}
	t.Cleanup(func() {
		if out, err := exec.Command(bin, "subvolume", "delete", path).CombinedOutput(); err != nil {
			t.Errorf("delete test subvolume: %v: %s", err, out)
		}
	})
}

func runIsolatedHooks(t *testing.T, v4only bool) {
	group, err := os.MkdirTemp(cgroupRoot, "hb-test-")
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if err := os.Remove(group); err != nil {
			t.Error(err)
		}
	}()
	fd, err := os.Open(group)
	if err != nil {
		t.Fatal(err)
	}
	defer fd.Close()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	child := exec.CommandContext(ctx, exe, "-test.run=^TestBridgeHelper$", "-test.v")
	child.SysProcAttr = &syscall.SysProcAttr{UseCgroupFD: true, CgroupFD: int(fd.Fd())}
	child.Env = append(os.Environ(), "HACBOX_BRIDGE_HELPER=1")
	if !v4only {
		child.Env = append(child.Env, "HACBOX_BRIDGE_UDP_CHURN=1")
	}
	v6 := netip.IPv6Loopback()
	if v4only {
		// An unassigned address triggers the same bind failure as disabled
		// IPv6 without changing sysctls, even in this private namespace.
		v6 = netip.MustParseAddr("2001:db8::1")
		child.Env = append(child.Env, "HACBOX_BRIDGE_V4_ONLY=1")
	}
	var output bytes.Buffer
	child.Stdout = &output
	child.Stderr = &output
	pipe, err := child.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		cancel()
		if child.ProcessState == nil {
			_ = child.Wait()
		}
	}()
	entries := []model.PerAppEntry{{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: filepath.Base(exe)}}
	m := newLinuxMatcher(false, entries)
	s := &linuxSession{
		owner: New(), ctx: ctx, cancel: cancel, matcher: m, udp: make(map[routeKey]*packetFlow), tcpSlots: make(chan struct{}, 2),
		config: hookConfig{Self: uint32(os.Getpid()), UID: uint32(os.Getuid()), Ready: 1},
		cfg: Config{
			MixedPort:   ln.Addr().(*net.TCPAddr).Port,
			ProxyDialer: echoDialer{},
			LogFunc: func(_ int, msg string) {
				if strings.Contains(msg, "relay failures:") {
					t.Error(msg)
				} else {
					t.Log(msg)
				}
			},
		},
	}
	if err := probeLinux(); err != nil {
		t.Fatal(err)
	}
	if err := s.start(group, v6); err != nil {
		s.close()
		t.Fatal(err)
	}
	owner := s.owner
	owner.mu.Lock()
	owner.active = s
	owner.mu.Unlock()
	defer owner.Stop()
	if v4only && (s.config.TCP[1] != 0 || s.config.UDP[1] != [udpSlots]uint32{} || len(s.links) != 5) {
		t.Fatal("missing IPv6 loopback should leave only IPv4 hooks")
	}
	if !owner.UpdateMatcher(false, []model.PerAppEntry{{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: "not-selected.invalid"}}) {
		t.Fatal("cannot exclude helper")
	}
	s.rules.Lock()
	count := len(s.ids)
	s.rules.Unlock()
	if count != 0 || !owner.UpdateMatcher(false, entries) {
		t.Fatal("hot replacement did not retire old owners")
	}
	s.rules.Lock()
	matched := false
	for _, pid := range s.ids {
		matched = matched || pid == uint32(child.Process.Pid)
	}
	s.rules.Unlock()
	if !matched {
		t.Fatal("child not matched")
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				var buf [300]byte
				if _, err := io.ReadFull(c, buf[:3]); err != nil {
					return
				}
				_, _ = c.Write([]byte{5, 0})
				if _, err := io.ReadFull(c, buf[:4]); err != nil {
					return
				}
				n := 6
				if buf[3] == 4 {
					n = 18
				}
				if _, err := io.ReadFull(c, buf[:n]); err != nil {
					return
				}
				_, _ = c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0})
				_, _ = c.Write(buf[:n])
			}()
		}
	}()
	// Pause the periodic sweep so that short-lived sockets also exercise
	// reclamation at capacity. Resume it to drain the final partial batch.
	s.rules.Lock()
	_ = pipe.Close()
	err = child.Wait()
	s.rules.Unlock()
	if err != nil {
		t.Fatalf("%v: %s", err, output.String())
	}
	t.Log(output.String())
	var key routeKey
	var target originalTarget
	active := s.obj.Datagrams.Iterate()
	if active.Next(&key, &target) || active.Err() != nil {
		t.Fatal("UDP reservation survived socket release", key, active.Err())
	}
	var cookie uint64
	var port uint32
	clients := s.obj.Clients.Iterate()
	if clients.Next(&cookie, &port) || clients.Err() != nil {
		t.Fatal("UDP client survived socket release", cookie, clients.Err())
	}
	// Released sockets should disappear on a heartbeat, not on the
	// upstream reader's 45-second deadline.
	deadline := time.Now().Add(3 * time.Second)
	for {
		s.udpMu.Lock()
		count := len(s.udp)
		s.udpMu.Unlock()
		if count == 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("%d UDP sessions survived socket release", count)
		}
		time.Sleep(20 * time.Millisecond)
	}
	// Launch after publication with procfs discovery paused. Reusing this
	// test binary's inode would (correctly) trip the daemon exclusion.
	dir := t.TempDir()
	// Opt in on a Btrfs test volume to exercise equal inode numbers across
	// subvolumes. The two executable copies must have opposite outcomes.
	var twin string
	if os.Getenv("HACBOX_TEST_BTRFS") == "1" {
		twin = filepath.Join(dir, "snapshot", "short-cli")
		dir = filepath.Join(dir, "selected")
		testSubvolume(t, dir, "create")
	}
	cli := filepath.Join(dir, "short-cli")
	src, err := os.Open(exe)
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	out, err := os.OpenFile(cli, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0700)
	if err != nil {
		t.Fatal(err)
	}
	_, copyErr := io.Copy(out, src)
	if err := errors.Join(copyErr, out.Close()); err != nil {
		t.Fatal(err)
	}
	if twin != "" {
		testSubvolume(t, filepath.Dir(twin), "snapshot", dir)
		var a, b syscall.Stat_t
		if syscall.Stat(cli, &a) != nil || syscall.Stat(twin, &b) != nil || a.Dev == b.Dev || a.Ino != b.Ino {
			t.Fatal("expected equal inode numbers on distinct Btrfs subvolumes")
		}
	}
	t.Setenv("PATH", filepath.Dir(cli))
	alias := filepath.Join(filepath.Dir(cli), "other-cli")
	for _, entry := range []model.PerAppEntry{
		{Enabled: true, MatchMode: model.MatchModeExactPath, Pattern: cli},
		{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: filepath.Base(cli)},
		{Enabled: true, MatchMode: model.MatchModeDirPrefix, Pattern: filepath.Dir(cli)},
	} {
		t.Run("cold-"+string(entry.MatchMode), func(t *testing.T) {
			if entry.MatchMode == model.MatchModeProcessName {
				if err := os.Link(cli, alias); err != nil {
					t.Fatal(err)
				}
				defer os.Remove(alias)
			}
			if !owner.UpdateMatcher(false, []model.PerAppEntry{entry}) {
				t.Fatal("could not publish executable")
			}
			s.rules.Lock()
			defer s.rules.Unlock()
			cold := exec.CommandContext(ctx, cli, "-test.run=^TestBridgeHelper$", "-test.v")
			cold.SysProcAttr = child.SysProcAttr
			cold.Env = append(child.Env, "HACBOX_BRIDGE_UDP_CHURN=0")
			if entry.MatchMode == model.MatchModeExactPath && !v4only {
				config := s.config
				config.UDPIdleMillis = 500
				if err := s.obj.Config.Put(uint32(0), config); err != nil {
					t.Fatal(err)
				}
				cold.Env = append(cold.Env, "HACBOX_BRIDGE_SLOTS=1")
			}
			if output, err := cold.CombinedOutput(); err != nil {
				t.Fatalf("first connection: %v: %s", err, output)
			}
			if entry.MatchMode == model.MatchModeExactPath && twin != "" {
				other := exec.CommandContext(ctx, twin, "-test.run=^TestBridgeHelper$")
				other.SysProcAttr = child.SysProcAttr
				other.Env = append(child.Env, "HACBOX_BRIDGE_EXCLUDED=1")
				if output, err := other.CombinedOutput(); err != nil {
					t.Fatalf("unselected snapshot: %v: %s", err, output)
				}
			}
			if entry.MatchMode == model.MatchModeProcessName {
				other := exec.CommandContext(ctx, alias, "-test.run=^TestBridgeHelper$")
				other.SysProcAttr = child.SysProcAttr
				other.Env = append(child.Env, "HACBOX_BRIDGE_EXCLUDED=1")
				if output, err := other.CombinedOutput(); err != nil {
					t.Fatalf("hard link: %v: %s", err, output)
				}
			}
		})
	}
	if !owner.UpdateMatcher(false, []model.PerAppEntry{{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: "not-selected.invalid"}}) {
		t.Fatal("failed to remove executable")
	}
	var id executableID
	var value uint32
	iter := s.obj.Executables.Iterate()
	if iter.Next(&id, &value) || iter.Err() != nil {
		t.Fatal("executable survived a rule change", iter.Err())
	}

	owner.Stop()
	if owner.IsActive() || len(s.links) != 0 || len(s.listeners) != 0 {
		t.Fatal("generation retained resources after stop")
	}
}

type echoDialer struct{}

func (echoDialer) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	return nil, errors.New("unexpected outbound TCP dial")
}
func (echoDialer) ListenPacket(_ context.Context, _ M.Socksaddr) (net.PacketConn, error) {
	c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return nil, err
	}
	return &echoPacket{UDPConn: c}, nil
}

type echoPacket struct{ *net.UDPConn }

func (c *echoPacket) WriteTo(data []byte, to net.Addr) (int, error) {
	return c.UDPConn.WriteTo([]byte(to.String()), c.LocalAddr())
}
func (c *echoPacket) ReadFrom(buf []byte) (int, net.Addr, error) {
	n, _, err := c.UDPConn.ReadFrom(buf)
	if err != nil {
		return 0, nil, err
	}
	addr, err := netip.ParseAddrPort(string(buf[:n]))
	if err != nil {
		return 0, nil, err
	}
	return n, net.UDPAddrFromAddrPort(addr), nil
}

func TestBridgeHelper(t *testing.T) {
	if os.Getenv("HACBOX_BRIDGE_HELPER") != "1" {
		t.Skip("isolated helper only")
	}
	requireLoopbackNamespace(t)
	_, _ = io.ReadAll(os.Stdin)
	if os.Getenv("HACBOX_BRIDGE_EXCLUDED") == "1" {
		// Only the relay can reach a non-loopback target in this namespace.
		for _, network := range []string{"tcp4", "udp4"} {
			c, err := net.DialTimeout(network, "192.0.2.15:443", time.Second)
			if err == nil {
				c.Close()
				t.Fatalf("unselected hard link intercepted: %s", network)
			}
			if !errors.Is(err, syscall.ENETUNREACH) {
				t.Fatal(err)
			}
		}
		return
	}
	t.Run("shared-port", testSharedUDPPort)
	if os.Getenv("HACBOX_BRIDGE_UDP_CHURN") == "1" {
		t.Run("dual-stack-socket", testDualStackUDP)
		t.Run("short-lived-sockets", testShortLivedUDP)
	}
	if os.Getenv("HACBOX_BRIDGE_SLOTS") == "1" {
		t.Run("idle-slots", testIdleSlots)
	}
	addrs := []string{"192.0.2.15:443", "[2001:db8::15]:443"}
	if os.Getenv("HACBOX_BRIDGE_V4_ONLY") == "1" {
		addrs = addrs[:1]
	}
	for _, addr := range addrs {
		dst := netip.MustParseAddrPort(addr)
		for _, proto := range []string{"tcp", "udp", "sendmsg"} {
			t.Run(fmt.Sprintf("%s_%d", proto, dst.Addr().BitLen()), func(t *testing.T) {
				var data [128]byte
				if proto == "sendmsg" {
					network := "udp4"
					if dst.Addr().Is6() {
						network = "udp6"
					}
					c, err := net.ListenUDP(network, nil)
					if err != nil {
						t.Fatal(err)
					}
					defer c.Close()
					_ = c.SetDeadline(time.Now().Add(2 * time.Second))
					for _, port := range []uint16{443, 8443} {
						target := netip.AddrPortFrom(dst.Addr(), port)
						if _, err := c.WriteToUDPAddrPort([]byte("test"), target); err != nil {
							t.Fatal(err)
						}
						n, from, err := c.ReadFromUDPAddrPort(data[:])
						if err != nil || from != target || string(data[:n]) != target.String() {
							t.Fatalf("sendmsg: %v %v %q", err, from, data[:n])
						}
					}
					return
				}
				c, err := net.DialTimeout(proto, addr, 2*time.Second)
				if err != nil {
					t.Fatal(err)
				}
				defer c.Close()
				_ = c.SetDeadline(time.Now().Add(2 * time.Second))
				if c.RemoteAddr().String() != addr {
					t.Errorf("getpeername: %v", c.RemoteAddr())
				}
				if _, err := c.Write([]byte("test")); err != nil {
					t.Fatal(err)
				}
				if proto == "tcp" {
					want := append(dst.Addr().AsSlice(), 1, 187)
					if _, err := io.ReadFull(c, data[:len(want)]); err != nil || !bytes.Equal(want, data[:len(want)]) {
						t.Fatalf("mixed: %v %x", err, data[:len(want)])
					}
				} else {
					n, err := c.Read(data[:])
					if err != nil || string(data[:n]) != addr {
						t.Fatalf("udp: %v %q", err, data[:n])
					}
				}
			})
		}
	}
}

func testSharedUDPPort(t *testing.T) {
	connect := func(port int, target string) net.Conn {
		t.Helper()
		d := net.Dialer{
			LocalAddr: &net.UDPAddr{Port: port},
			Control: func(_, _ string, c syscall.RawConn) error {
				var err error
				if e := c.Control(func(fd uintptr) {
					err = syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
				}); e != nil {
					return e
				}
				return err
			},
		}
		c, err := d.Dial("udp4", target)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	check := func(c net.Conn, want string) {
		t.Helper()
		_ = c.SetDeadline(time.Now().Add(2 * time.Second))
		if _, err := c.Write([]byte("test")); err != nil {
			t.Fatal(err)
		}
		var reply [128]byte
		n, err := c.Read(reply[:])
		if err != nil || string(reply[:n]) != want {
			t.Fatalf("expected %s, got %q: %v", want, reply[:n], err)
		}
	}
	const first, second = "192.0.2.15:1101", "192.0.2.15:1102"
	a := connect(0, first)
	check(a, first)
	b := connect(a.LocalAddr().(*net.UDPAddr).Port, second)
	check(b, second)
	check(a, first)
}

func testDualStackUDP(t *testing.T) {
	c, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv6unspecified})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(3 * time.Second))
	// Keep both address families live on the same socket and cookie.
	for _, addr := range []string{"192.0.2.15:1400", "[2001:db8::15]:1401", "192.0.2.15:1400"} {
		dst := netip.MustParseAddrPort(addr)
		if _, err := c.WriteToUDPAddrPort([]byte("test"), dst); err != nil {
			t.Fatal(err)
		}
		var buf [128]byte
		n, from, err := c.ReadFromUDPAddrPort(buf[:])
		if err != nil || from.Addr().Unmap() != dst.Addr() || from.Port() != dst.Port() || string(buf[:n]) != addr {
			t.Fatalf("expected %s, got %q from %v: %v", addr, buf[:n], from, err)
		}
	}
}

func testShortLivedUDP(t *testing.T) {
	const target = "192.0.2.15:1400"
	// Cross the session limit with only one outstanding request.
	for i := 0; i < maxUDPSessions+24; i++ {
		c, err := net.DialTimeout("udp4", target, time.Second)
		if err != nil {
			t.Fatal(err)
		}
		_ = c.SetDeadline(time.Now().Add(time.Second))
		if _, err := c.Write([]byte("test")); err != nil {
			c.Close()
			t.Fatal(err)
		}
		var buf [128]byte
		n, err := c.Read(buf[:])
		c.Close()
		if err != nil || string(buf[:n]) != target {
			t.Fatalf("request %d: %q %v", i+1, buf[:n], err)
		}
	}
}

func testIdleSlots(t *testing.T) {
	c, err := net.ListenUDP("udp4", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(3 * time.Second))
	send := func(port int) error {
		target := netip.AddrPortFrom(netip.MustParseAddr("192.0.2.15"), uint16(port))
		if _, err := c.WriteToUDPAddrPort([]byte("test"), target); err != nil {
			return err
		}
		var data [128]byte
		n, from, err := c.ReadFromUDPAddrPort(data[:])
		if err != nil || from != target || string(data[:n]) != target.String() {
			t.Fatalf("wrong UDP slot: %v %v %q", err, from, data[:n])
		}
		return nil
	}
	for i := range udpSlots {
		if err := send(1100 + i); err != nil {
			t.Fatal(err)
		}
	}
	if err := send(1200); !errors.Is(err, syscall.EPERM) {
		t.Fatal("an active slot was overwritten", err)
	}
	time.Sleep(650 * time.Millisecond)
	if err := send(1200); err != nil {
		t.Fatal("idle slots were not reclaimed", err)
	}
}
