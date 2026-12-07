package engine

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"runtime/debug"
	"sync"
	"time"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/ntp"
)

var (
	errNoRedirect = errors.New("no redirect")
	errNoOutbound = E.New("no outbound found")
)

type UrlTestBatchResult struct {
	Tag       string `json:"tag"`
	LatencyMs int    `json:"latencyMs"`
	Error     string `json:"error,omitempty"`
}

func (e *Engine) UrlTestBatch(
	ctx context.Context,
	configJson string,
	tags []string,
	testUrl string,
	concurrency int,
	timeoutMs int,
	onResult func(UrlTestBatchResult),
) error {
	if len(tags) == 0 {
		return nil
	}
	if timeoutMs <= 0 {
		timeoutMs = 8000
	}
	if testUrl == "" {
		testUrl = "https://www.google.com/generate_204"
	}
	if concurrency <= 0 {
		concurrency = 20
	}
	if concurrency > 64 {
		concurrency = 64
	}

	batchCtx, cancel := context.WithCancel(e.newBaseContext())
	go func() {
		select {
		case <-ctx.Done():
			cancel()
		case <-batchCtx.Done():
		}
	}()
	defer func() {
		cancel()
		debug.FreeOSMemory()
	}()

	opts, err := parseSingBoxOptions(batchCtx, configJson)
	if err != nil {
		return err
	}
	if opts.Route != nil {
		opts.Route.AutoDetectInterface = false
	}

	instance, err := box.New(box.Options{
		Context: batchCtx,
		Options: opts,
	})
	if err != nil {
		return E.Cause(err, "create urltest batch box")
	}
	defer instance.Close()

	if err := instance.Start(); err != nil {
		return E.Cause(err, "start urltest batch box")
	}

	if concurrency > len(tags) {
		concurrency = len(tags)
	}

	type failedTag struct {
		tag string
		err error
	}

	runPass := func(passTags []string, workers int, passTimeoutMs int, collectRetry bool) []failedTag {
		jobs := make(chan string, len(passTags))
		for _, t := range passTags {
			jobs <- t
		}
		close(jobs)

		var retryMu sync.Mutex
		var failed []failedTag
		var wg sync.WaitGroup
		wg.Add(workers)
		for i := 0; i < workers; i++ {
			go func(idx int) {
				defer wg.Done()
				if idx > 0 {
					select {
					case <-time.After(time.Duration(idx*25) * time.Millisecond):
					case <-batchCtx.Done():
						return
					}
				}
				for tag := range jobs {
					if batchCtx.Err() != nil {
						return
					}
					dialer := lookupDialer(instance, tag)
					if dialer == nil {
						if onResult != nil {
							onResult(UrlTestBatchResult{Tag: tag, LatencyMs: 0, Error: "outbound not found"})
						}
						continue
					}
					reqCtx, reqCancel := context.WithTimeout(batchCtx, time.Duration(passTimeoutMs)*time.Millisecond)
					ms, testErr := measureHttpRttBounded(reqCtx, testUrl, dialer)
					reqCancel()
					if testErr != nil {
						if collectRetry && batchCtx.Err() == nil {
							retryMu.Lock()
							failed = append(failed, failedTag{tag: tag, err: testErr})
							retryMu.Unlock()
						} else if onResult != nil && batchCtx.Err() == nil {
							onResult(UrlTestBatchResult{Tag: tag, LatencyMs: 0, Error: testErr.Error()})
						}
					} else {
						if ms < 1 {
							ms = 1
						}
						if onResult != nil {
							onResult(UrlTestBatchResult{Tag: tag, LatencyMs: int(ms)})
						}
					}
				}
			}(i)
		}
		wg.Wait()
		return failed
	}

	// Single-node tests skip Wave 2 retry so a dead node returns in 1x timeout (~5s) instead of 10s.
	allowRetry := len(tags) > 1
	retryList := runPass(tags, concurrency, timeoutMs, allowRetry)
	if len(retryList) > 0 && batchCtx.Err() == nil {
		// Only retry a small handful (<= 8) of potentially transient timeouts concurrently (~3.5s cap).
		// When many nodes fail simultaneously, emit timeouts right away instead of stalling 25-60s.
		if len(retryList) > 8 {
			if onResult != nil {
				for _, f := range retryList {
					onResult(UrlTestBatchResult{Tag: f.tag, LatencyMs: 0, Error: f.err.Error()})
				}
			}
		} else {
			retryTags := make([]string, len(retryList))
			for i, f := range retryList {
				retryTags[i] = f.tag
			}
			retryTimeout := timeoutMs
			if retryTimeout > 3500 {
				retryTimeout = 3500
			}
			runPass(retryTags, len(retryTags), retryTimeout, false)
		}
	}
	return nil
}

func measureHttpRttBounded(ctx context.Context, link string, detour N.Dialer) (int32, error) {
	type res struct {
		ms  int32
		err error
	}
	ch := make(chan res, 1)
	go func() {
		ms, err := measureHttpRtt(ctx, link, detour)
		ch <- res{ms: ms, err: err}
	}()
	select {
	case r := <-ch:
		return r.ms, r.err
	case <-ctx.Done():
		return -1, ctx.Err()
	}
}

func lookupDialer(instance *box.Box, outboundTag string) N.Dialer {
	if outboundTag == "" {
		return nil
	}
	if ob, loaded := instance.Outbound().Outbound(outboundTag); loaded {
		return ob
	}
	if ep, loaded := instance.Endpoint().Get(outboundTag); loaded {
		if d, ok := ep.(N.Dialer); ok {
			return d
		}
	}
	return nil
}

func measureHttpRtt(ctx context.Context, link string, detour N.Dialer) (int32, error) {
	parsedURL, err := url.Parse(link)
	if err != nil {
		return -1, err
	}
	if parsedURL.Scheme == "" {
		parsedURL.Scheme = "http"
		link = parsedURL.String()
	}

	transport := &http.Transport{
		DialContext: func(dialCtx context.Context, network, addr string) (net.Conn, error) {
			return detour.DialContext(dialCtx, network, M.ParseSocksaddr(addr))
		},
		TLSClientConfig: &tls.Config{
			Time:    ntp.TimeFuncFromContext(ctx),
			RootCAs: adapter.RootPoolFromContext(ctx),
		},
		TLSHandshakeTimeout:   5 * time.Second,
		DisableKeepAlives:     false,
		DisableCompression:    true,
		MaxIdleConns:          2,
		MaxIdleConnsPerHost:   2,
		IdleConnTimeout:       15 * time.Second,
		ForceAttemptHTTP2:     false,
		ResponseHeaderTimeout: 6 * time.Second,
	}
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return errNoRedirect
		},
	}

	var (
		lastRtt    time.Duration
		haveResult bool
	)

	// NekoBox UrlTestStandard_RTT methodology:
	// Pass 1 establishes TCP/proxy/TLS; Pass 2 reuses Keep-Alive socket to measure pure 1-RTT.
	for attempt := 0; attempt < 2; attempt++ {
		attemptCtx := ctx
		var attemptCancel context.CancelFunc
		if attempt == 1 {
			attemptCtx, attemptCancel = context.WithTimeout(ctx, 3500*time.Millisecond)
		}

		var (
			wroteHeaders time.Time
			firstByte    time.Time
			reqStart     = time.Now()
		)
		trace := &httptrace.ClientTrace{
			WroteHeaders:         func() { wroteHeaders = time.Now() },
			GotFirstResponseByte: func() { firstByte = time.Now() },
		}

		req, reqErr := http.NewRequestWithContext(httptrace.WithClientTrace(attemptCtx, trace), http.MethodGet, link, nil)
		if reqErr != nil {
			if attemptCancel != nil {
				attemptCancel()
			}
			return -1, reqErr
		}
		req.Header.Set("User-Agent", "curl/8.0")
		req.Header.Set("Connection", "keep-alive")

		resp, doErr := client.Do(req)
		if attemptCancel != nil {
			attemptCancel()
		}
		if doErr != nil && !errors.Is(doErr, errNoRedirect) {
			if haveResult {
				break
			}
			return -1, doErr
		}
		if resp != nil && resp.Body != nil {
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
		rtt := end.Sub(start)
		if rtt < 0 {
			rtt = time.Since(reqStart)
		}
		lastRtt = rtt
		haveResult = true
	}

	if !haveResult {
		return -1, E.New("urltest produced no response")
	}
	return int32(lastRtt / time.Millisecond), nil
}
