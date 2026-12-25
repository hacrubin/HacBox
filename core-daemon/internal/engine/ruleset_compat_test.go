package engine

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestRuleSetTagAtEmptyPayloadAndDirectFallback(t *testing.T) {
	// 1. SagerNet @-suffixed tags like geosite-apple@cn must be accepted.
	tag, err := ValidateRuleSetTag("GeoSite-Apple@CN")
	if err != nil || tag != "geosite-apple@cn" {
		t.Fatalf("ValidateRuleSetTag(GeoSite-Apple@CN) = (%q, %v)", tag, err)
	}
	if _, err := ValidateRuleSetTag("bad..tag"); err == nil {
		t.Fatalf("expected path traversal tag rejected")
	}

	// 2. Valid empty sing-box JSON rule-set is accepted; missing version {} is still rejected.
	if err := ValidateRuleSetPayload("source", []byte(`{"version":2,"rules":[]}`)); err != nil {
		t.Fatalf("valid empty rule-set rejected: %v", err)
	}
	if err := ValidateRuleSetPayload("source", []byte(`{}`)); err == nil {
		t.Fatalf("missing-version {} must remain rejected")
	}

	// 3. FetchEntry skips proxy for loopback URLs directly, AND for non-loopback public URLs
	// tries the proxy first within a bounded sub-budget before falling back to direct.
	rsBody := `{"version":2,"rules":[{"domain_suffix":["example.test"]}]}`
	rsSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(rsBody))
	}))
	defer rsSrv.Close()

	mgr := NewRuleSetManager(t.TempDir(), "")
	entry := model.RuleSetEntry{
		Tag:        "geosite-apple@cn",
		Name:       "Apple CN",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        rsSrv.URL + "/apple.json",
	}
	fetched, file, err := mgr.FetchEntry(context.Background(), entry, "", 1)
	if err != nil || !fetched.Ready || !file.HasJson {
		t.Fatalf("FetchEntry loopback direct-first failed: entry=%+v hasJson=%v err=%v", fetched, file.HasJson, err)
	}

	// Non-loopback public URL: proxy attempt MUST execute first, fail (502), and fall back to direct!
	var proxyHits, directHits int
	mgr.httpClientFactory = func(proxyPort int) *http.Client {
		return &http.Client{
			Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
				if proxyPort > 0 {
					proxyHits++
					return &http.Response{
						StatusCode: http.StatusBadGateway,
						Body:       io.NopCloser(strings.NewReader("proxy failed")),
						Header:     make(http.Header),
						Request:    req,
					}, nil
				}
				directHits++
				return &http.Response{
					StatusCode: http.StatusOK,
					Body:       io.NopCloser(strings.NewReader(rsBody)),
					Header:     make(http.Header),
					Request:    req,
				}, nil
			}),
		}
	}
	pubEntry := model.RuleSetEntry{
		Tag:        "geosite-google@cn",
		Name:       "Google CN",
		SourceType: "REMOTE_URL",
		Format:     "source",
		URL:        "https://rules.example.test/google.json",
	}
	fetchedPub, filePub, err := mgr.FetchEntry(context.Background(), pubEntry, "", 7890)
	if err != nil || !fetchedPub.Ready || !filePub.HasJson {
		t.Fatalf("FetchEntry public proxy->direct fallback failed: err=%v", err)
	}
	if proxyHits != 1 || directHits != 1 {
		t.Fatalf("expected exactly 1 proxy hit then 1 direct fallback hit, got proxy=%d direct=%d", proxyHits, directHits)
	}

	for _, target := range []model.RuleSetEntry{entry, pubEntry} {
		proxyHits, directHits = 0, 0
		if _, _, err := mgr.FetchViaProxy(t.Context(), target, "", 7890); err == nil || proxyHits != 1 || directHits != 0 {
			t.Fatalf("bootstrap must use only the temporary proxy: proxy=%d direct=%d err=%v", proxyHits, directHits, err)
		}
	}
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
