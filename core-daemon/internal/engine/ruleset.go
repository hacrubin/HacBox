package engine

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

var BundledRuleSetTags = []string{
	"geosite-private",
	"geosite-cn",
	"geosite-geolocation-!cn",
	"geosite-telegram",
	"geosite-category-ai-!cn",
	"geosite-category-ads-all",
	"geoip-cn",
}

type RuleSetManager struct {
	dataDir    string
	bundledDir string
}

func NewRuleSetManager(dataDir, bundledDir string) *RuleSetManager {
	return &RuleSetManager{
		dataDir:    filepath.Join(dataDir, "rulesets"),
		bundledDir: bundledDir,
	}
}

func (m *RuleSetManager) EnsureBundled() error {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return err
	}
	if m.bundledDir == "" {
		return nil
	}
	for _, tag := range BundledRuleSetTags {
		dest := filepath.Join(m.dataDir, tag+".srs")
		if isValidSrsFile(dest) {
			continue
		}
		src := filepath.Join(m.bundledDir, tag+".srs")
		raw, err := os.ReadFile(src)
		if err != nil || !hasSrsMagic(raw) {
			continue
		}
		tmp := dest + ".tmp"
		if err := os.WriteFile(tmp, raw, 0o644); err == nil {
			_ = os.Rename(tmp, dest)
		}
	}
	return nil
}

func (m *RuleSetManager) ResolvePaths(tags []string) map[string]string {
	_ = m.EnsureBundled()
	out := make(map[string]string)
	for _, raw := range tags {
		tag := strings.TrimSpace(raw)
		if tag == "" {
			continue
		}
		if _, ok := out[tag]; ok {
			continue
		}
		fp := filepath.Join(m.dataDir, tag+".srs")
		if isValidSrsFile(fp) {
			out[tag] = fp
		}
	}
	return out
}

func (m *RuleSetManager) UpdateAll(ctx context.Context, source string, proxyPort int) (int, error) {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return 0, err
	}
	tr := &http.Transport{}
	if proxyPort > 0 {
		if pu, err := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", proxyPort)); err == nil {
			tr.Proxy = http.ProxyURL(pu)
		}
	}
	client := &http.Client{Transport: tr, Timeout: 25 * time.Second}

	updated := 0
	for _, tag := range BundledRuleSetTags {
		repo := "sing-geosite"
		if strings.HasPrefix(tag, "geoip-") {
			repo = "sing-geoip"
		}
		jsDelivr := fmt.Sprintf("https://cdn.jsdelivr.net/gh/SagerNet/%s@rule-set/%s.srs", repo, tag)
		githubRaw := fmt.Sprintf("https://raw.githubusercontent.com/SagerNet/%s/rule-set/%s.srs", repo, tag)
		urls := []string{jsDelivr, githubRaw}
		if strings.EqualFold(source, "GITHUB_FIRST") {
			urls = []string{githubRaw, jsDelivr}
		}
		for _, u := range urls {
			req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
			if err != nil {
				continue
			}
			req.Header.Set("User-Agent", "HacBox/0.2.3 sing-box/1.14")
			resp, err := client.Do(req)
			if err != nil {
				continue
			}
			body, readErr := io.ReadAll(io.LimitReader(resp.Body, 32*1024*1024))
			_ = resp.Body.Close()
			if readErr != nil || resp.StatusCode != 200 || !hasSrsMagic(body) {
				continue
			}
			dest := filepath.Join(m.dataDir, tag+".srs")
			tmp := dest + ".tmp"
			if err := os.WriteFile(tmp, body, 0o644); err == nil {
				if err := os.Rename(tmp, dest); err == nil {
					updated++
					break
				}
			}
		}
	}
	if updated == 0 {
		return 0, fmt.Errorf("failed to download any rule-set")
	}
	return updated, nil
}

func isValidSrsFile(path string) bool {
	f, err := os.Open(path)
	if err != nil {
		return false
	}
	defer f.Close()
	buf := make([]byte, 3)
	n, err := f.Read(buf)
	return err == nil && n == 3 && hasSrsMagic(buf)
}

func hasSrsMagic(b []byte) bool {
	return len(b) >= 3 && b[0] == 'S' && b[1] == 'R' && b[2] == 'S'
}
