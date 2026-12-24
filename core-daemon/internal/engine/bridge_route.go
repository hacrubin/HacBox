package engine

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// RouteBridgeTCP hands an intercepted transparent-proxy TCP connection directly to
// sing-box's Router with the true originating process identity preserved in
// metadata.ProcessInfo, avoiding the loopback SOCKS5 hop that hides the real process
// behind hacbox-core.exe.
func (e *Engine) RouteBridgeTCP(
	ctx context.Context,
	conn net.Conn,
	src, dst netip.AddrPort,
	host string,
	peeked []byte,
	pid uint32,
	execPath string,
) error {
	e.mu.Lock()
	inst := e.box
	engCtx := e.ctx
	e.mu.Unlock()
	if inst == nil || engCtx == nil {
		return errors.New("engine is not running")
	}
	router := inst.Router()
	if router == nil {
		return errors.New("router is not available")
	}

	routeCtx, routeCancel := context.WithCancel(engCtx)
	stopBind := context.AfterFunc(ctx, routeCancel)
	defer stopBind()
	defer routeCancel()

	stopClose := context.AfterFunc(routeCtx, func() { _ = conn.Close() })
	defer stopClose()

	metadata := adapter.InboundContext{
		Inbound:     "mixed-in",
		InboundType: C.TypeMixed,
		Network:     N.NetworkTCP,
		Source:      M.SocksaddrFromNetIP(src),
	}
	if host != "" {
		// Match relayTCP's SOCKS5 domain-name behavior so GFW-poisoned client DNS
		// answers are overridden by the sniffed TLS SNI / HTTP Host.
		metadata.Destination = M.Socksaddr{Fqdn: host, Port: dst.Port()}
		metadata.OriginDestination = M.SocksaddrFromNetIP(dst)
	} else {
		metadata.Destination = M.SocksaddrFromNetIP(dst)
	}
	if pid != 0 || execPath != "" {
		metadata.ProcessInfo = &adapter.ConnectionOwner{
			ProcessID:   pid,
			UserId:      -1,
			ProcessPath: execPath,
		}
	}

	var routedConn net.Conn = conn
	if len(peeked) > 0 {
		routedConn = &bridgePrefixedConn{
			Conn:   conn,
			prefix: peeked,
		}
	}

	done := make(chan error, 1)
	router.RouteConnectionEx(routeCtx, routedConn, metadata, N.OnceClose(func(err error) {
		done <- err
	}))

	select {
	case err := <-done:
		return err
	case <-routeCtx.Done():
		_ = conn.Close()
		select {
		case err := <-done:
			return err
		case <-time.After(2 * time.Second):
			return routeCtx.Err()
		}
	}
}

// RouteBridgeUDP opens an in-memory packet pipe directly into sing-box's Router with
// the true originating process identity preserved in metadata.ProcessInfo.
// RoutePacketConnectionEx runs in a dedicated goroutine so sniffing the initial
// datagram never deadlocks while the caller publishes the returned net.PacketConn.
func (e *Engine) RouteBridgeUDP(
	ctx context.Context,
	src, dst netip.AddrPort,
	pid uint32,
	execPath string,
) (net.PacketConn, error) {
	e.mu.Lock()
	inst := e.box
	engCtx := e.ctx
	e.mu.Unlock()
	if inst == nil || engCtx == nil {
		return nil, errors.New("engine is not running")
	}
	router := inst.Router()
	if router == nil {
		return nil, errors.New("router is not available")
	}

	routeCtx, routeCancel := context.WithCancel(engCtx)
	stopBind := context.AfterFunc(ctx, routeCancel)

	pipe := newBridgePacketPipe(src, dst, func() {
		stopBind()
		routeCancel()
	})
	pipe.setStopOnCtx(context.AfterFunc(routeCtx, func() {
		_ = pipe.Close()
	}))

	metadata := adapter.InboundContext{
		Inbound:     "mixed-in",
		InboundType: C.TypeMixed,
		Network:     N.NetworkUDP,
		Source:      M.SocksaddrFromNetIP(src),
		Destination: M.SocksaddrFromNetIP(dst),
	}
	if pid != 0 || execPath != "" {
		metadata.ProcessInfo = &adapter.ConnectionOwner{
			ProcessID:   pid,
			UserId:      -1,
			ProcessPath: execPath,
		}
	}

	go func() {
		router.RoutePacketConnectionEx(routeCtx, pipe.routerSide(), metadata, N.OnceClose(func(err error) {
			_ = pipe.Close()
		}))
	}()

	return pipe, nil
}

type bridgePrefixedConn struct {
	net.Conn
	prefix []byte
}

func (c *bridgePrefixedConn) Read(p []byte) (int, error) {
	if len(c.prefix) > 0 {
		n := copy(p, c.prefix)
		c.prefix = c.prefix[n:]
		if len(c.prefix) == 0 {
			c.prefix = nil
		}
		return n, nil
	}
	return c.Conn.Read(p)
}

func (c *bridgePrefixedConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func (c *bridgePrefixedConn) Upstream() any {
	return c.Conn
}

type bridgeUDPPacket struct {
	data []byte
	addr M.Socksaddr
}

type pipeDeadline struct {
	mu     sync.Mutex
	timer  *time.Timer
	cancel chan struct{}
}

func newPipeDeadline() *pipeDeadline {
	return &pipeDeadline{cancel: make(chan struct{})}
}

func (d *pipeDeadline) set(t time.Time) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.timer != nil && !d.timer.Stop() {
		<-d.cancel
	}
	d.timer = nil

	closed := isChanClosed(d.cancel)
	if t.IsZero() {
		if closed {
			d.cancel = make(chan struct{})
		}
		return
	}
	if dur := time.Until(t); dur > 0 {
		if closed {
			d.cancel = make(chan struct{})
		}
		ch := d.cancel
		d.timer = time.AfterFunc(dur, func() {
			close(ch)
		})
		return
	}
	if !closed {
		close(d.cancel)
	}
}

func (d *pipeDeadline) wait() <-chan struct{} {
	d.mu.Lock()
	ch := d.cancel
	d.mu.Unlock()
	return ch
}

func (d *pipeDeadline) stop() {
	d.mu.Lock()
	if d.timer != nil {
		d.timer.Stop()
		d.timer = nil
	}
	d.mu.Unlock()
}

func isChanClosed(ch <-chan struct{}) bool {
	select {
	case <-ch:
		return true
	default:
		return false
	}
}

type bridgePacketPipe struct {
	src                netip.AddrPort
	dst                netip.AddrPort
	txCh               chan bridgeUDPPacket // client WriteTo -> router ReadPacket
	rxCh               chan bridgeUDPPacket // router WritePacket -> client ReadFrom
	closed             chan struct{}
	closeOnce          sync.Once
	onClose            func()
	stopMu             sync.Mutex
	stopOnCtx          func() bool
	stopped            bool
	readDeadline       *pipeDeadline
	writeDeadline      *pipeDeadline
	routerReadDeadline *pipeDeadline
}

func newBridgePacketPipe(src, dst netip.AddrPort, onClose func()) *bridgePacketPipe {
	return &bridgePacketPipe{
		src:                src,
		dst:                dst,
		txCh:               make(chan bridgeUDPPacket, 64),
		rxCh:               make(chan bridgeUDPPacket, 64),
		closed:             make(chan struct{}),
		onClose:            onClose,
		readDeadline:       newPipeDeadline(),
		writeDeadline:      newPipeDeadline(),
		routerReadDeadline: newPipeDeadline(),
	}
}

func (p *bridgePacketPipe) setStopOnCtx(fn func() bool) {
	p.stopMu.Lock()
	if p.stopped {
		p.stopMu.Unlock()
		if fn != nil {
			fn()
		}
		return
	}
	p.stopOnCtx = fn
	p.stopMu.Unlock()
}

func (p *bridgePacketPipe) routerSide() N.PacketConn {
	return &bridgeRouterPacketConn{pipe: p}
}

func (p *bridgePacketPipe) Close() error {
	p.closeOnce.Do(func() {
		close(p.closed)
		p.readDeadline.stop()
		p.writeDeadline.stop()
		p.routerReadDeadline.stop()
		p.stopMu.Lock()
		p.stopped = true
		stopFn := p.stopOnCtx
		p.stopOnCtx = nil
		p.stopMu.Unlock()
		if stopFn != nil {
			stopFn()
		}
		if p.onClose != nil {
			p.onClose()
		}
	})
	return nil
}

func (p *bridgePacketPipe) LocalAddr() net.Addr {
	return net.UDPAddrFromAddrPort(p.src)
}

func (p *bridgePacketPipe) SetDeadline(t time.Time) error {
	p.readDeadline.set(t)
	p.writeDeadline.set(t)
	return nil
}

func (p *bridgePacketPipe) SetReadDeadline(t time.Time) error {
	p.readDeadline.set(t)
	return nil
}

func (p *bridgePacketPipe) SetWriteDeadline(t time.Time) error {
	p.writeDeadline.set(t)
	return nil
}

func (p *bridgePacketPipe) ReadFrom(b []byte) (int, net.Addr, error) {
	if isChanClosed(p.closed) {
		return 0, nil, net.ErrClosed
	}
	if isChanClosed(p.readDeadline.wait()) {
		return 0, nil, os.ErrDeadlineExceeded
	}
	select {
	case pkt := <-p.rxCh:
		n := copy(b, pkt.data)
		var from net.Addr
		if pkt.addr.IsValid() && pkt.addr.Addr.IsValid() {
			from = pkt.addr.UDPAddr()
		} else {
			from = net.UDPAddrFromAddrPort(p.dst)
		}
		return n, from, nil
	case <-p.closed:
		return 0, nil, net.ErrClosed
	case <-p.readDeadline.wait():
		return 0, nil, os.ErrDeadlineExceeded
	}
}

func (p *bridgePacketPipe) WriteTo(b []byte, addr net.Addr) (int, error) {
	if isChanClosed(p.closed) {
		return 0, net.ErrClosed
	}
	if isChanClosed(p.writeDeadline.wait()) {
		return 0, os.ErrDeadlineExceeded
	}
	dest := M.SocksaddrFromNet(addr)
	if !dest.IsValid() {
		dest = M.SocksaddrFromNetIP(p.dst)
	}
	cp := make([]byte, len(b))
	copy(cp, b)
	select {
	case p.txCh <- bridgeUDPPacket{data: cp, addr: dest}:
		return len(b), nil
	case <-p.closed:
		return 0, net.ErrClosed
	case <-p.writeDeadline.wait():
		return 0, os.ErrDeadlineExceeded
	}
}

type bridgeRouterPacketConn struct {
	pipe *bridgePacketPipe
}

func (r *bridgeRouterPacketConn) ReadPacket(buffer *buf.Buffer) (M.Socksaddr, error) {
	if isChanClosed(r.pipe.closed) {
		return M.Socksaddr{}, net.ErrClosed
	}
	if isChanClosed(r.pipe.routerReadDeadline.wait()) {
		return M.Socksaddr{}, os.ErrDeadlineExceeded
	}
	select {
	case pkt := <-r.pipe.txCh:
		if _, err := buffer.Write(pkt.data); err != nil {
			return M.Socksaddr{}, err
		}
		return pkt.addr, nil
	case <-r.pipe.closed:
		return M.Socksaddr{}, net.ErrClosed
	case <-r.pipe.routerReadDeadline.wait():
		return M.Socksaddr{}, os.ErrDeadlineExceeded
	}
}

func (r *bridgeRouterPacketConn) WritePacket(buffer *buf.Buffer, destination M.Socksaddr) error {
	defer buffer.Release()
	if isChanClosed(r.pipe.closed) {
		return net.ErrClosed
	}
	cp := make([]byte, buffer.Len())
	copy(cp, buffer.Bytes())
	select {
	case r.pipe.rxCh <- bridgeUDPPacket{data: cp, addr: destination}:
		return nil
	case <-r.pipe.closed:
		return net.ErrClosed
	}
}

func (r *bridgeRouterPacketConn) Close() error {
	return r.pipe.Close()
}

func (r *bridgeRouterPacketConn) LocalAddr() net.Addr {
	return r.pipe.LocalAddr()
}

func (r *bridgeRouterPacketConn) SetDeadline(t time.Time) error {
	r.pipe.routerReadDeadline.set(t)
	return nil
}

func (r *bridgeRouterPacketConn) SetReadDeadline(t time.Time) error {
	r.pipe.routerReadDeadline.set(t)
	return nil
}

func (r *bridgeRouterPacketConn) SetWriteDeadline(t time.Time) error {
	return nil
}
