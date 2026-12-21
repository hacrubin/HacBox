//go:build windows

package winbridge

import (
	"context"
	"io"
	"net"
	"net/netip"
	"syscall"
	"testing"

	"golang.org/x/sys/windows"
)

// A benign process query models the Go-to-DLL boundary on each mock call.
// Neither variant opens a driver or copies packets to a physical interface.
func BenchmarkPacketIO(b *testing.B) {
	const n = 64
	frame := tcpSample(false, 1500)
	data := make([]byte, n*len(frame))
	for i := range n {
		copy(data[i*len(frame):], frame)
	}
	var a [n]WinDivertAddress
	for _, batch := range []bool{false, true} {
		name := "Single"
		if batch {
			name = "Batch64"
		}
		b.Run(name, func(b *testing.B) {
			ops := &divertOps{
				recv: func(_ syscall.Handle, p []byte, _ *WinDivertAddress) (uint32, error) {
					_ = windows.GetCurrentProcessId()
					return uint32(len(p)), nil
				},
				send: func(_ syscall.Handle, p []byte, _ *WinDivertAddress) (uint32, error) {
					_ = windows.GetCurrentProcessId()
					return uint32(len(p)), nil
				},
				recvBatch: func(_ syscall.Handle, p []byte, a []WinDivertAddress) (uint32, uint32, error) {
					_ = windows.GetCurrentProcessId()
					return uint32(len(p)), uint32(len(a)), nil
				},
				sendBatch: func(_ syscall.Handle, p []byte, _ []WinDivertAddress) (uint32, error) {
					_ = windows.GetCurrentProcessId()
					return uint32(len(p)), nil
				},
			}
			s := bridgeSession{ctx: context.Background(), bridge: &Bridge{ops: ops}, handle: 1}
			b.SetBytes(int64(len(data)))
			b.ReportAllocs()
			for b.Loop() {
				if batch {
					size, count, _ := ops.recvBatch(1, data, a[:])
					if err := s.processBatch(data[:size], a[:count]); err != nil {
						b.Fatal(err)
					}
				} else {
					for i := range n {
						pkt := data[i*1500 : (i+1)*1500]
						size, _ := ops.recv(1, pkt, &a[i])
						s.handleOutboundPacket(pkt[:size], &a[i])
					}
				}
			}
			b.ReportMetric(n*float64(b.N)/b.Elapsed().Seconds(), "pps")
		})
	}
}

func BenchmarkChecksum(b *testing.B) {
	for _, fast := range []bool{false, true} {
		name := "Full"
		if fast {
			name = "Incremental"
		}
		b.Run(name, func(b *testing.B) {
			p := tcpSample(false, 1500)
			s := bridgeSession{bridge: &Bridge{ops: &divertOps{calcChecksums: fullTCP}}}
			var a WinDivertAddress
			port := uint16(443)
			b.SetBytes(int64(len(p)))
			for b.Loop() {
				port ^= 443 ^ 32100
				if !fast {
					a.Flags = 0
				} else {
					a.Flags = addrFlagTCPChecksum | addrFlagIPChecksum
				}
				s.rewriteTCP(p, &a, false, 20, 22, port)
			}
			b.ReportMetric(float64(b.N)/b.Elapsed().Seconds(), "pps")
		})
	}
}

func benchmarkPair(b *testing.B) (*net.TCPConn, *net.TCPConn) {
	ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		b.Fatal(err)
	}
	defer ln.Close()
	in, err := net.DialTCP("tcp4", nil, ln.Addr().(*net.TCPAddr))
	if err != nil {
		b.Fatal(err)
	}
	out, err := ln.AcceptTCP()
	if err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() { in.Close(); out.Close() })
	return in, out
}

type zeroReader struct{}

func (zeroReader) Read(p []byte) (int, error) { clear(p); return len(p), nil }

// Keep peer traffic running across iterations. Each operation transfers one
// 16 MiB stream, excluding connection setup and SOCKS negotiation.
func BenchmarkRelay(b *testing.B) {
	const stream = 16 << 20
	for _, pool := range []bool{false, true} {
		name := "Copy"
		if pool {
			name = "Pooled"
		}
		b.Run(name, func(b *testing.B) {
			src, producer := benchmarkPair(b)
			dst, consumer := benchmarkPair(b)
			if pool {
				tuneRelay(src, true)
				tuneRelay(dst, false)
			}
			stop := make(chan struct{})
			sendBuf, recvBuf := make([]byte, 256<<10), make([]byte, 256<<10)
			// Large peer buffers keep 8 KiB discard reads from dominating the relay.
			go func() {
				_, _ = io.CopyBuffer(struct{ io.Writer }{producer}, zeroReader{}, sendBuf)
				close(stop)
			}()
			done := make(chan struct{})
			go func() {
				_, _ = io.CopyBuffer(struct{ io.Writer }{io.Discard}, struct{ io.Reader }{consumer}, recvBuf)
				close(done)
			}()
			defer func() {
				src.Close()
				dst.Close()
				producer.Close()
				consumer.Close()
				<-stop
				<-done
			}()
			b.SetBytes(stream)
			for b.Loop() {
				var n int64
				var err error
				r := io.LimitReader(src, stream)
				if pool {
					n, err = copyStream(dst, r)
				} else {
					n, err = io.Copy(dst, r)
				}
				if err != nil || n != stream {
					b.Fatalf("copy %d: %v", n, err)
				}
			}
		})
	}
}

var packetSink []byte

func BenchmarkUDPBurst(b *testing.B) {
	from, to := netip.MustParseAddr("192.0.2.1"), netip.MustParseAddr("198.51.100.1")
	payload := make([]byte, 1400)
	for _, pooled := range []bool{false, true} {
		name := "Allocate"
		if pooled {
			name = "Pooled"
		}
		b.Run(name, func(b *testing.B) {
			b.SetBytes(int64(len(payload)))
			for b.Loop() {
				if pooled {
					data := borrowDatagram(len(payload))
					copy(data, payload)
					p := buildUDPPacket(false, from, 53, to, 43210, data)
					releaseDatagram(p)
					releaseDatagram(data)
				} else {
					data := append([]byte(nil), payload...)
					packetSink = make([]byte, 28+len(data))
					copy(packetSink[28:], data)
				}
			}
			b.ReportMetric(float64(b.N)/b.Elapsed().Seconds(), "pps")
		})
	}
}
