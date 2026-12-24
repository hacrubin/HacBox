package outboundgroup

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing-mux"
	"github.com/sagernet/sing-snell"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/batch"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/ntp"
	"github.com/sagernet/sing/service"
)

const defaultGroupProbeURL = "https://www.gstatic.com/generate_204"

// ProbeStatusOK checks the response promised by connectivity-check URLs.
// Other targets are user-defined latency probes and may intentionally redirect.
func ProbeStatusOK(path string, status int) bool {
	switch path {
	case "/generate_204", "/gen_204":
		return status == http.StatusNoContent
	default:
		return status >= 200 && status < 400
	}
}

// WaitForEndpointWithManagers waits for any OpenConnect endpoint reached directly,
// through nested policy groups, or via outbound detour dependencies.
func WaitForEndpointWithManagers(
	ctx context.Context,
	dialer N.Dialer,
	om adapter.OutboundManager,
	em adapter.EndpointManager,
) error {
	endpoints := collectOpenConnectEndpoints(dialer, om, em)
	for _, ep := range endpoints {
		if err := waitSingleOpenConnect(ctx, ep); err != nil {
			return err
		}
	}
	return nil
}

func waitSingleOpenConnect(ctx context.Context, ep adapter.OpenConnectEndpoint) error {
	for {
		updated := ep.StatusUpdated()
		status := ep.OpenConnectStatus()
		switch status.State {
		case adapter.OpenConnectStateConnected:
			return nil
		case adapter.OpenConnectStateAuthPending:
			return errors.New("OpenConnect requires interactive authentication")
		case adapter.OpenConnectStateError:
			return errors.New("OpenConnect login failed")
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-updated:
		}
	}
}

func collectOpenConnectEndpoints(
	dialer N.Dialer,
	om adapter.OutboundManager,
	em adapter.EndpointManager,
) []adapter.OpenConnectEndpoint {
	if dialer == nil {
		return nil
	}
	visited := make(map[string]struct{})
	seenPtr := make(map[any]struct{})
	queue := []N.Dialer{dialer}
	var endpoints []adapter.OpenConnectEndpoint
	enqueue := func(d N.Dialer) {
		if d == nil {
			return
		}
		if ob, ok := d.(adapter.Outbound); ok {
			if tag := ob.Tag(); tag != "" {
				if _, seen := visited[tag]; seen {
					return
				}
				visited[tag] = struct{}{}
			}
		} else {
			if _, seen := seenPtr[d]; seen {
				return
			}
			seenPtr[d] = struct{}{}
		}
		queue = append(queue, d)
	}
	if ob, ok := dialer.(adapter.Outbound); ok {
		if tag := ob.Tag(); tag != "" {
			visited[tag] = struct{}{}
		}
	}
	for len(queue) > 0 {
		cur := queue[0]
		queue = queue[1:]
		if ep, ok := cur.(adapter.OpenConnectEndpoint); ok {
			endpoints = append(endpoints, ep)
		}
		if g, ok := cur.(adapter.OutboundGroup); ok {
			enqueue(g.Selected(N.NetworkTCP))
			continue
		}
		if ob, ok := cur.(adapter.Outbound); ok {
			for _, depTag := range ob.Dependencies() {
				if depTag == "" {
					continue
				}
				if _, seen := visited[depTag]; seen {
					continue
				}
				if em != nil {
					if ep, found := em.Get(depTag); found && ep != nil {
						enqueue(ep)
						continue
					}
				}
				if om != nil {
					if nextOb, found := om.Outbound(depTag); found && nextOb != nil {
						enqueue(nextOb)
					}
				}
			}
		}
	}
	return endpoints
}

// ProbeDialerBounded executes a bounded 2-pass Keep-Alive 1-RTT HTTP probe over dialer.
// If timeout fires during Pass 2 after Pass 1 already succeeded, Pass 1's RTT is returned.
func ProbeDialerBounded(
	parentCtx context.Context,
	boxCtx context.Context,
	testURL string,
	dialer N.Dialer,
	timeout time.Duration,
) (uint16, error) {
	if timeout <= 0 {
		timeout = C.TCPTimeout
	}
	probeCtx, cancel := context.WithTimeout(parentCtx, timeout)
	defer cancel()
	var firstRTT atomic.Uint32
	type res struct {
		delay uint16
		err   error
	}
	ch := make(chan res, 1)
	go func() {
		d, err := compactURLTest(probeCtx, boxCtx, testURL, dialer, &firstRTT)
		ch <- res{delay: d, err: err}
	}()
	select {
	case r := <-ch:
		return r.delay, r.err
	case <-probeCtx.Done():
		if ms := firstRTT.Load(); ms > 0 {
			return uint16(min(ms, 65535)), nil
		}
		return 0, probeCtx.Err()
	}
}

// compactURLTest performs a 2-pass Keep-Alive 1-RTT URLTest probe with a single-packet-ClientHello
// (classic X25519/P-256/P-384 curves instead of Go 1.24+ X25519MLKEM768 ~1750B ClientHello that
// exceeds 1460B TCP MSS and stalls on PMTU/NAT/middlebox-constrained Wi-Fi or cellular paths).
// Pass 1 warms TCP/proxy/TLS and records a fallback RTT; Pass 2 reuses the Keep-Alive socket and
// measures GotFirstResponseByte - WroteHeaders (pure 1-RTT), matching UrlTestBatch methodology.
func compactURLTest(
	ctx context.Context,
	boxCtx context.Context,
	rawURL string,
	dialer N.Dialer,
	firstRTT *atomic.Uint32,
) (uint16, error) {
	if strings.TrimSpace(rawURL) == "" {
		rawURL = defaultGroupProbeURL
	}
	parsedURL, err := url.Parse(rawURL)
	if err != nil {
		return 0, err
	}
	if parsedURL.Scheme == "" {
		parsedURL.Scheme = "http"
		rawURL = parsedURL.String()
	}
	if parsedURL.Hostname() == "" || (parsedURL.Scheme != "http" && parsedURL.Scheme != "https") {
		return 0, errors.New("invalid HTTP probe URL")
	}
	tlsCtx := boxCtx
	if tlsCtx == nil {
		tlsCtx = ctx
	}
	if err := WaitForEndpointWithManagers(ctx, dialer,
		service.FromContext[adapter.OutboundManager](tlsCtx),
		service.FromContext[adapter.EndpointManager](tlsCtx),
	); err != nil {
		return 0, err
	}

	useMuxWarm := false
	if ob, ok := common.Cast[adapter.OutboundWithMultiplex](dialer); ok && ob.MultiplexEnabled() {
		useMuxWarm = true
	}

	tr := &http.Transport{
		DialContext: func(dialCtx context.Context, network, addr string) (net.Conn, error) {
			childCtx, childCancel := context.WithCancel(ctx)
			stop := context.AfterFunc(dialCtx, childCancel)
			defer stop()
			defer childCancel()
			if useMuxWarm {
				childCtx = adapter.ContextWithKeepSession(childCtx)
				childCtx = mux.ContextWithKeepSession(childCtx)
				childCtx = withQUICProbeSession(childCtx)
				childCtx = snell.ContextWithKeepSession(childCtx)
			}
			return dialer.DialContext(childCtx, N.NetworkTCP, M.ParseSocksaddr(addr))
		},
		TLSClientConfig: &tls.Config{
			Time:             ntp.TimeFuncFromContext(tlsCtx),
			RootCAs:          adapter.RootPoolFromContext(tlsCtx),
			CurvePreferences: []tls.CurveID{tls.X25519, tls.CurveP256, tls.CurveP384},
		},
		DisableKeepAlives:     false,
		DisableCompression:    true,
		MaxIdleConns:          2,
		MaxIdleConnsPerHost:   2,
		IdleConnTimeout:       15 * time.Second,
		ForceAttemptHTTP2:     false,
		TLSHandshakeTimeout:   5 * time.Second,
		ResponseHeaderTimeout: 6 * time.Second,
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{
		Transport: tr,
		CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	runOnce := func(reqCtx context.Context, method string) (status int, rtt time.Duration, serverClosed bool, err error) {
		var (
			wroteHeaders time.Time
			firstByte    time.Time
			reqStart     = time.Now()
		)
		trace := &httptrace.ClientTrace{
			WroteHeaders:         func() { wroteHeaders = time.Now() },
			GotFirstResponseByte: func() { firstByte = time.Now() },
		}
		req, reqErr := http.NewRequestWithContext(httptrace.WithClientTrace(reqCtx, trace), method, rawURL, nil)
		if reqErr != nil {
			return 0, 0, false, reqErr
		}
		req.Header.Set("User-Agent", "curl/8.0")
		req.Header.Set("Connection", "keep-alive")

		resp, doErr := client.Do(req)
		if doErr != nil {
			return 0, 0, false, doErr
		}
		if resp.Body != nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
			_ = resp.Body.Close()
		}
		end := firstByte
		if end.IsZero() {
			end = time.Now()
		}
		start := wroteHeaders
		if start.IsZero() {
			start = reqStart
		}
		elapsed := end.Sub(start)
		if elapsed < 0 {
			elapsed = time.Since(reqStart)
		}
		return resp.StatusCode, elapsed, resp.Close, nil
	}

	method := http.MethodHead
	var (
		lastRtt    time.Duration
		haveResult bool
	)

	// Pass 1 establishes TCP/proxy/TLS (with HEAD->GET fallback on 405/501);
	// Pass 2 reuses the warm Keep-Alive socket to measure pure 1-RTT.
	for attempt := 0; attempt < 2; attempt++ {
		attemptCtx := ctx
		var attemptCancel context.CancelFunc
		if attempt == 1 {
			attemptCtx, attemptCancel = context.WithTimeout(ctx, 3500*time.Millisecond)
		}

		status, rtt, serverClosed, err := runOnce(attemptCtx, method)
		if err == nil && attempt == 0 && method == http.MethodHead &&
			(status == http.StatusMethodNotAllowed || status == http.StatusNotImplemented) {
			method = http.MethodGet
			status, rtt, serverClosed, err = runOnce(attemptCtx, method)
		}
		if attemptCancel != nil {
			attemptCancel()
		}
		if err != nil {
			if haveResult {
				break
			}
			return 0, err
		}
		if !ProbeStatusOK(parsedURL.Path, status) {
			return 0, fmt.Errorf("HTTP response: unexpected status %d", status)
		}
		lastRtt = rtt
		if !haveResult && firstRTT != nil {
			firstRTT.Store(uint32(min(max(rtt.Milliseconds(), 1), 65535)))
		}
		haveResult = true
		if serverClosed {
			break
		}
	}
	if !haveResult {
		return 0, errors.New("HTTP response: failed")
	}
	return uint16(min(max(lastRtt.Milliseconds(), 1), 65535)), nil
}

type urlTestBatch struct {
	ctx      context.Context
	boxCtx   context.Context
	outbound adapter.OutboundManager
	history  *urltest.HistoryStorage
	logger   log.Logger
	batch    *batch.Batch[any]
	checked  map[string]bool
	groups   []adapter.OutboundGroup
	access   sync.Mutex
	result   map[string]uint16
	stored   map[string]*adapter.URLTestHistory
	deleted  []string
}

// URLTestOutbounds mirrors sing-box's group.URLTestOutbounds semantics while using
// ProbeDialerBounded (2-pass Keep-Alive pure 1-RTT) so startup/periodic auto-probes match
// manual policy-group and node-mode latency measurements.
func URLTestOutbounds(
	ctx context.Context,
	boxCtx context.Context,
	outboundManager adapter.OutboundManager,
	history *urltest.HistoryStorage,
	logger log.Logger,
	outbounds []adapter.Outbound,
	link string,
	interval time.Duration,
	force bool,
) map[string]uint16 {
	result := urlTestOutbounds(ctx, boxCtx, outboundManager, history, logger, outbounds, link, interval, force)
	if history != nil {
		history.NotifyUpdated()
	}
	return result
}

func urlTestOutbounds(
	ctx context.Context,
	boxCtx context.Context,
	outboundManager adapter.OutboundManager,
	history *urltest.HistoryStorage,
	logger log.Logger,
	outbounds []adapter.Outbound,
	link string,
	interval time.Duration,
	force bool,
) map[string]uint16 {
	if boxCtx == nil {
		boxCtx = ctx
	}
	if strings.TrimSpace(link) == "" {
		link = defaultGroupProbeURL
	}
	b, _ := batch.New(ctx, batch.WithConcurrencyNum[any](10))
	tb := &urlTestBatch{
		ctx:      ctx,
		boxCtx:   boxCtx,
		outbound: outboundManager,
		history:  history,
		logger:   logger,
		batch:    b,
		checked:  make(map[string]bool),
		result:   make(map[string]uint16),
		stored:   make(map[string]*adapter.URLTestHistory),
	}
	tb.test(outbounds, link, interval, force)
	b.Wait()
	if history != nil {
		history.UpdateURLTestHistory(tb.stored, tb.deleted)
		for _, og := range tb.groups {
			if gh := history.LoadURLTestHistory(group.RealTag(og, N.NetworkTCP)); gh != nil {
				tb.result[og.Tag()] = gh.Delay
			}
		}
	}
	return tb.result
}

func (b *urlTestBatch) test(outbounds []adapter.Outbound, link string, interval time.Duration, force bool) {
	for _, detour := range outbounds {
		if detour == nil {
			continue
		}
		tag := detour.Tag()
		if b.checked[tag] {
			continue
		}
		switch nested := detour.(type) {
		case *URLTest:
			b.checked[tag] = true
			b.groups = append(b.groups, nested)
			b.batch.Go(tag, func() (any, error) {
				if nested.group == nil {
					return nil, nil
				}
				nestedResult, _ := nested.group.urlTest(b.ctx, force)
				b.access.Lock()
				maps.Copy(b.result, nestedResult)
				b.access.Unlock()
				return nil, nil
			})
		case *Fallback:
			b.checked[tag] = true
			b.groups = append(b.groups, nested)
			b.batch.Go(tag, func() (any, error) {
				nestedResult, _ := nested.urlTest(b.ctx, force)
				b.access.Lock()
				maps.Copy(b.result, nestedResult)
				b.access.Unlock()
				return nil, nil
			})
		case adapter.OutboundGroup:
			b.checked[tag] = true
			b.groups = append(b.groups, nested)
			if b.outbound != nil {
				b.test(common.FilterNotNil(common.Map(nested.All(), func(it string) adapter.Outbound {
					member, _ := b.outbound.Outbound(it)
					return member
				})), link, interval, force)
			}
		default:
			if b.history != nil {
				h := b.history.LoadURLTestHistory(tag)
				if !force && h != nil && time.Since(h.Time) < interval {
					continue
				}
			}
			b.checked[tag] = true
			detourCopy := detour
			b.batch.Go(tag, func() (any, error) {
				delay, testErr := ProbeDialerBounded(b.ctx, b.boxCtx, link, detourCopy, C.TCPTimeout)
				if testErr != nil {
					if b.ctx.Err() != nil {
						return nil, nil
					}
					if b.logger != nil {
						b.logger.Debug("outbound ", tag, " unavailable: ", testErr)
					}
					b.access.Lock()
					b.deleted = append(b.deleted, tag)
					b.access.Unlock()
				} else {
					if b.logger != nil {
						b.logger.Debug("outbound ", tag, " available: ", delay, "ms")
					}
					b.access.Lock()
					b.stored[tag] = &adapter.URLTestHistory{
						Time:  time.Now(),
						Delay: delay,
					}
					b.result[tag] = delay
					b.access.Unlock()
				}
				return nil, nil
			})
		}
	}
}
