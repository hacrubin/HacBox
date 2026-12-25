//go:build with_quic

package coreruntime

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
)

func TestDoH3IdleCleanupKeepsActiveQueries(t *testing.T) {
	socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	cert := httptest.NewTLSServer(nil)
	cert.Close()
	dest := &url.URL{Scheme: "https", Host: socket.LocalAddr().String(), Path: "/dns-query"}
	tr := &queryAwareHTTP3Transport{
		destination: dest,
		headers:     make(http.Header),
		transport:   &http3.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}},
	}
	defer tr.transport.Close()
	var pool adapter.IdleConnectionKeeper = tr
	pool.SetKeepIdleConnections(true)
	var connections atomic.Int32
	q := new(mDNS.Msg).SetQuestion("host.example.", mDNS.TypeA)
	answer, err := new(mDNS.Msg).SetReply(q).Pack()
	if err != nil {
		t.Fatal(err)
	}
	srv := &http3.Server{
		TLSConfig: &tls.Config{Certificates: cert.TLS.Certificates},
		ConnContext: func(ctx context.Context, _ *quic.Conn) context.Context {
			connections.Add(1)
			return ctx
		},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// Simulate a wake while the response is still in flight.
			pool.CloseIdleConnections()
			w.Header().Set("Content-Type", "application/dns-message")
			_, _ = w.Write(answer)
		}),
	}
	go srv.Serve(socket)
	defer srv.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	query := func(want int32) {
		t.Helper()
		if _, err := tr.Exchange(ctx, q); err != nil {
			t.Fatal(err)
		}
		if got := connections.Load(); got != want {
			t.Fatalf("opened %d QUIC connections, want %d", got, want)
		}
	}
	query(1)
	query(1)
	pool.CloseIdleConnections()
	query(2)
	pool.SetKeepIdleConnections(false)
	query(3)
	query(4)
}
