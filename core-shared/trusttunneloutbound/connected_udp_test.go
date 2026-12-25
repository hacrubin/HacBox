package trusttunneloutbound

import (
	"net"
	"testing"

	M "github.com/sagernet/sing/common/metadata"
)

type captureDestination struct {
	net.PacketConn
	dst net.Addr
}

func (c *captureDestination) WriteTo(p []byte, dst net.Addr) (int, error) {
	c.dst = dst
	return len(p), nil
}

func TestConnectedUDPPreservesDestination(t *testing.T) {
	for _, host := range []string{"resolver.example", "192.0.2.1", "2001:db8::1"} {
		dst := M.ParseSocksaddrHostPort(host, 53)
		pc := &captureDestination{}
		conn := &ttConnectedPacketConn{PacketConn: pc, dst: dst}
		if _, err := conn.Write([]byte("test")); err != nil || M.SocksaddrFromNet(pc.dst) != dst {
			t.Fatalf("write to %v used %v: %v", dst, pc.dst, err)
		}
	}
}
