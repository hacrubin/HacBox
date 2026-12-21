package winbridge

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"runtime"
	"strconv"
	"sync"
	"time"
	"unsafe"
)

// Every pooled allocation reserves a slot until GC actually drops its last
// reference. Overflow stays usable but cannot re-enter the pool. This caps
// retained memory across both active and victim lists of sync.Pool.
type bufferPool struct {
	size  int
	free  sync.Pool
	slots chan struct{}
}

func newBufferPool(size, count int) *bufferPool {
	return &bufferPool{size: size, slots: make(chan struct{}, count)}
}

func (p *bufferPool) take(n int) []byte {
	if v := p.free.Get(); v != nil {
		// Only an unsliced base pointer of a p.size byte allocation can
		// enter this tier. Pooling the pointer avoids boxing slice headers.
		return unsafe.Slice(v.(*byte), p.size)[:n]
	}
	select {
	case p.slots <- struct{}{}:
		buf := make([]byte, n, p.size)
		runtime.AddCleanup(unsafe.SliceData(buf), func(slots chan struct{}) { <-slots }, p.slots)
		return buf
	default:
		// None of the size classes differ by one, so this capacity marks
		// a one-shot allocation without a wrapper on the datagram path.
		return make([]byte, n, p.size+1)
	}
}

func (p *bufferPool) put(b []byte) {
	if cap(b) == p.size {
		p.free.Put(unsafe.SliceData(b))
	}
}

// 128 KiB amortizes scheduling on fast loopback transfers. The retained
// working set is limited to 16 MiB even after a burst of short connections.
var relayBuffers = newBufferPool(128<<10, 128)

// Hide TCPConn's ReaderFrom/WriterTo on Windows: otherwise io.CopyBuffer
// ignores the borrowed buffer and falls back to a fresh small allocation.
func copyStream(dst io.Writer, src io.Reader) (int64, error) {
	buf := relayBuffers.take(relayBuffers.size)
	defer relayBuffers.put(buf)
	return io.CopyBuffer(struct{ io.Writer }{dst}, struct{ io.Reader }{src}, buf)
}

func tuneRelay(c net.Conn, upstream bool) {
	if tcp, ok := c.(*net.TCPConn); ok {
		_ = tcp.SetKeepAlive(true)
		_ = tcp.SetKeepAlivePeriod(30 * time.Second)
		_ = tcp.SetNoDelay(true)
		if runtime.GOOS == "windows" {
			// Only grow the bulk download direction. Avoid reserving two large
			// socket buffers per idle endpoint on hosts with many small connections.
			if upstream {
				_ = tcp.SetReadBuffer(512 << 10)
			} else {
				_ = tcp.SetWriteBuffer(512 << 10)
			}
		}
	}
}

// relayTCP keeps mixed-in's sniffing, route actions and trackers in the data path.
// The UDP-only outbound dialer cannot reconstruct that inbound metadata.
func relayTCP(ctx context.Context, client net.Conn, dst netip.AddrPort, mixed int) error {
	tuneRelay(client, false)
	stopClient := context.AfterFunc(ctx, func() { _ = client.Close() })
	defer stopClient()
	host, data := peekClientDomain(client, 500*time.Millisecond)
	if host == "" {
		host = dst.Addr().String()
	}
	upstream, err := dialSOCKS5(ctx, net.JoinHostPort("127.0.0.1", strconv.Itoa(mixed)), net.JoinHostPort(host, strconv.Itoa(int(dst.Port()))))
	if err != nil {
		return err
	}
	defer upstream.Close()
	tuneRelay(upstream, true)
	stopServer := context.AfterFunc(ctx, func() { _ = upstream.Close() })
	defer stopServer()
	if len(data) > 0 {
		if _, err := upstream.Write(data); err != nil {
			return err
		}
	}
	pump := func(out, in net.Conn) error {
		var err error
		if runtime.GOOS == "linux" {
			// Preserve the kernel splice fast path for TCP-to-TCP on Linux.
			_, err = io.Copy(out, in)
		} else {
			_, err = copyStream(out, in)
		}
		if err != nil {
			_ = in.Close()
			_ = out.Close()
		} else if tcp, ok := out.(*net.TCPConn); ok {
			_ = tcp.CloseWrite()
		}
		return err
	}
	done := make(chan error, 1)
	go func() { done <- pump(upstream, client) }()
	err = pump(client, upstream)
	return errors.Join(err, <-done)
}

// RFC 1928 minimal SOCKS5 TCP CONNECT client to sing-box local mixed inbound.
func dialSOCKS5(ctx context.Context, socksAddr, targetAddr string) (net.Conn, error) {
	dialer := &net.Dialer{Timeout: 8 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", socksAddr)
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	_ = conn.SetDeadline(time.Now().Add(10 * time.Second))

	// Method negotiation: VER=5, NMETHODS=1, NO AUTH(0)
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		_ = conn.Close()
		return nil, err
	}
	var mResp [2]byte
	if _, err := io.ReadFull(conn, mResp[:]); err != nil || mResp[0] != 0x05 || mResp[1] != 0x00 {
		_ = conn.Close()
		return nil, fmt.Errorf("socks5 auth failed")
	}

	host, portStr, err := net.SplitHostPort(targetAddr)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	portNum, err := strconv.Atoi(portStr)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}

	req := make([]byte, 0, 22)
	req = append(req, 0x05, 0x01, 0x00) // VER, CMD=CONNECT, RSV
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		if ip.Is4() {
			a4 := ip.As4()
			req = append(req, 0x01)
			req = append(req, a4[:]...)
		} else {
			a16 := ip.As16()
			req = append(req, 0x04)
			req = append(req, a16[:]...)
		}
	} else {
		req = append(req, 0x03, byte(len(host)))
		req = append(req, host...)
	}
	req = append(req, byte(portNum>>8), byte(portNum&0xff))

	if _, err := conn.Write(req); err != nil {
		_ = conn.Close()
		return nil, err
	}

	var hdr [4]byte
	if _, err := io.ReadFull(conn, hdr[:]); err != nil || hdr[1] != 0x00 {
		_ = conn.Close()
		return nil, fmt.Errorf("socks5 connect rejected (rep=%d)", hdr[1])
	}
	var skipLen int
	switch hdr[3] {
	case 0x01:
		skipLen = 4 + 2
	case 0x04:
		skipLen = 16 + 2
	case 0x03:
		var lb [1]byte
		if _, err := io.ReadFull(conn, lb[:]); err != nil {
			_ = conn.Close()
			return nil, err
		}
		skipLen = int(lb[0]) + 2
	}
	if skipLen > 0 {
		discard := make([]byte, skipLen)
		if _, err := io.ReadFull(conn, discard); err != nil {
			_ = conn.Close()
			return nil, err
		}
	}
	_ = conn.SetDeadline(time.Time{})
	return conn, nil
}
