package coreruntime

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
)

type testDoHMember struct {
	adapter.DNSTransport
	exchange func(context.Context, *mDNS.Msg) (*mDNS.Msg, error)
}

func (m testDoHMember) Exchange(ctx context.Context, query *mDNS.Msg) (*mDNS.Msg, error) {
	return m.exchange(ctx, query)
}

func TestDoHFallback(t *testing.T) {
	for _, mode := range []string{"healthy", "timeout", "servfail", "nxdomain", "all-failed", "cancelled"} {
		t.Run(mode, func(t *testing.T) {
			var backupCalls atomic.Int32
			stopped := make(chan struct{})
			primary := testDoHMember{exchange: func(ctx context.Context, query *mDNS.Msg) (*mDNS.Msg, error) {
				switch mode {
				case "healthy":
					return new(mDNS.Msg).SetReply(query), nil
				case "timeout":
					<-ctx.Done()
					close(stopped)
					return nil, ctx.Err()
				case "servfail":
					return new(mDNS.Msg).SetRcode(query, mDNS.RcodeServerFailure), nil
				case "nxdomain":
					return new(mDNS.Msg).SetRcode(query, mDNS.RcodeNameError), nil
				default:
					return nil, errors.New("private resolver address")
				}
			}}
			backup := testDoHMember{exchange: func(ctx context.Context, query *mDNS.Msg) (*mDNS.Msg, error) {
				backupCalls.Add(1)
				if mode == "all-failed" {
					return nil, errors.New("private resolver address")
				}
				return new(mDNS.Msg).SetReply(query), nil
			}}
			group := dohFallback{members: []adapter.DNSTransport{primary, backup}}
			ctx, cancel := context.WithTimeout(context.Background(), time.Second)
			defer cancel()
			if mode == "cancelled" {
				cancel()
			}
			reply, err := group.Exchange(ctx, new(mDNS.Msg).SetQuestion("node.example.", mDNS.TypeAAAA))
			switch mode {
			case "cancelled":
				if !errors.Is(err, context.Canceled) || backupCalls.Load() != 0 {
					t.Fatal("cancelled lookup started another request")
				}
				return
			case "all-failed":
				if err == nil || err.Error() != "all subscription DoH resolvers failed" {
					t.Fatalf("expected sanitized failure, got %v", err)
				}
				return
			case "timeout":
				select {
				case <-stopped:
				case <-time.After(time.Second):
					t.Fatal("primary was not cancelled")
				}
			}
			if err != nil || reply == nil || reply.Rcode != mDNS.RcodeSuccess {
				t.Fatalf("unexpected DNS result: %v", err)
			}
			if (backupCalls.Load() == 0) != (mode == "healthy") {
				t.Fatalf("unexpected backup calls: %d", backupCalls.Load())
			}
		})
	}
}

func TestDoHFallbackLateFailure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var thirdCalls atomic.Int32
		primary := testDoHMember{exchange: func(_ context.Context, query *mDNS.Msg) (*mDNS.Msg, error) {
			time.Sleep(510 * time.Millisecond)
			return new(mDNS.Msg).SetRcode(query, mDNS.RcodeServerFailure), nil
		}}
		second := testDoHMember{exchange: func(ctx context.Context, query *mDNS.Msg) (*mDNS.Msg, error) {
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(100 * time.Millisecond):
				return new(mDNS.Msg).SetReply(query), nil
			}
		}}
		third := testDoHMember{exchange: func(_ context.Context, query *mDNS.Msg) (*mDNS.Msg, error) {
			thirdCalls.Add(1)
			return new(mDNS.Msg).SetReply(query), nil
		}}
		group := dohFallback{members: []adapter.DNSTransport{primary, second, third}}
		_, err := group.Exchange(t.Context(), new(mDNS.Msg).SetQuestion("node.example.", mDNS.TypeA))
		if err != nil || thirdCalls.Load() != 0 {
			t.Fatalf("late primary failure skipped the second resolver's grace period: %v", err)
		}
	})
}
