package cloudsync

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
)

const webdavPropfindBody = `<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>`
const webdavPropfindETagBody = `<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:getetag/></D:prop></D:propfind>`

type WebDAVConfig struct {
	BaseURL  string
	Username string
	Password string
	FileName string
}

func normalizeWebDAVBase(raw string) (string, error) {
	u := strings.TrimSpace(raw)
	if u == "" {
		return "", fmt.Errorf("WebDAV URL is required")
	}
	if !strings.HasPrefix(strings.ToLower(u), "http://") && !strings.HasPrefix(strings.ToLower(u), "https://") {
		u = "https://" + u
	}
	parsed, err := url.Parse(u)
	if err != nil || parsed.Host == "" {
		return "", fmt.Errorf("invalid WebDAV URL: %s", raw)
	}
	return strings.TrimRight(u, "/"), nil
}

func webdavFileURL(cfg WebDAVConfig) (baseURL string, fileURL string, err error) {
	base, err := normalizeWebDAVBase(cfg.BaseURL)
	if err != nil {
		return "", "", err
	}
	name := strings.TrimSpace(cfg.FileName)
	if name == "" {
		name = DefaultFileName
	}
	name = strings.TrimLeft(name, "/")
	// If user already pasted full .json file URL, treat parent as dir
	if strings.HasSuffix(strings.ToLower(base), ".json") {
		idx := strings.LastIndex(base, "/")
		if idx > 8 {
			return base[:idx], base, nil
		}
	}
	return base, base + "/" + url.PathEscape(name), nil
}

func applyWebDAVAuth(req *http.Request, cfg WebDAVConfig) {
	req.Header.Set("User-Agent", "HacBox-CloudSync/2.0")
	if strings.TrimSpace(cfg.Username) != "" || cfg.Password != "" {
		req.SetBasicAuth(strings.TrimSpace(cfg.Username), cfg.Password)
	}
}

func formatWebDAVStatusError(op string, status int) error {
	switch status {
	case http.StatusUnauthorized, http.StatusForbidden:
		return fmt.Errorf("%w (HTTP %d): verify username and third-party app password", ErrAuthFailed, status)
	case http.StatusConflict:
		return fmt.Errorf("WebDAV %s failed (HTTP 409): parent directory is missing or target path conflicts; use a subfolder such as /dav/HacBox", op)
	case http.StatusLocked:
		return fmt.Errorf("WebDAV %s failed (HTTP 423): remote file is locked by another client", op)
	case http.StatusInsufficientStorage:
		return fmt.Errorf("WebDAV %s failed (HTTP 507): remote WebDAV storage quota is full", op)
	default:
		return fmt.Errorf("WebDAV %s failed (HTTP %d)", op, status)
	}
}

func webdavParentURL(rawURL string) (string, bool) {
	parsed, err := url.Parse(strings.TrimRight(rawURL, "/"))
	if err != nil || parsed.Scheme == "" || parsed.Host == "" {
		return "", false
	}
	cleanPath := strings.TrimRight(parsed.Path, "/")
	if cleanPath == "" {
		return "", false
	}
	idx := strings.LastIndex(cleanPath, "/")
	if idx <= 0 {
		return "", false
	}
	parsed.Path = cleanPath[:idx]
	return strings.TrimRight(parsed.String(), "/"), true
}

func doMKCOL(ctx context.Context, client *http.Client, cfg WebDAVConfig, dirURL string) (int, error) {
	req, err := http.NewRequestWithContext(ctx, "MKCOL", strings.TrimRight(dirURL, "/")+"/", nil)
	if err != nil {
		return 0, err
	}
	applyWebDAVAuth(req, cfg)
	resp, err := client.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	return resp.StatusCode, nil
}

func doPROPFIND(ctx context.Context, client *http.Client, cfg WebDAVConfig, targetURL string, isDir bool) (int, error) {
	reqURL := targetURL
	if isDir {
		reqURL = strings.TrimRight(targetURL, "/") + "/"
	}
	req, err := http.NewRequestWithContext(ctx, "PROPFIND", reqURL, strings.NewReader(webdavPropfindBody))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Depth", "0")
	req.Header.Set("Content-Type", "application/xml; charset=utf-8")
	req.Header.Set("Accept-Encoding", "identity")
	applyWebDAVAuth(req, cfg)
	resp, err := client.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 8192))
	return resp.StatusCode, nil
}

// ensureWebDAVDir creates baseURL (and any missing intermediate parent collections when a server
// returns HTTP 409 Conflict for MKCOL on a nested path). Trying the leaf first avoids issuing
// MKCOL against read-only DAV mount roots (such as Jianguoyun's /dav/).
func ensureWebDAVDir(ctx context.Context, client *http.Client, cfg WebDAVConfig, baseURL string) error {
	return ensureWebDAVDirDepth(ctx, client, cfg, baseURL, 0)
}

func mkcolDirReady(ctx context.Context, client *http.Client, cfg WebDAVConfig, dirURL string, code int) bool {
	if (code >= 200 && code < 300) || code == http.StatusMethodNotAllowed || code == http.StatusMovedPermanently || code == http.StatusFound {
		return true
	}
	if code == http.StatusForbidden || code == http.StatusNotImplemented {
		// Some WebDAV servers (e.g. Alist/OpenList, Caddy, reverse-proxied DAV mounts)
		// return 403 or 501 for MKCOL on an already-existing directory. Probe PROPFIND
		// before failing so existing folders proceed directly to PUT.
		if pfCode, pfErr := doPROPFIND(ctx, client, cfg, dirURL, true); pfErr == nil && ((pfCode >= 200 && pfCode < 300) || pfCode == 207) {
			return true
		}
	}
	return false
}

func ensureWebDAVDirDepth(ctx context.Context, client *http.Client, cfg WebDAVConfig, dirURL string, depth int) error {
	const maxAncestorDepth = 8
	code, err := doMKCOL(ctx, client, cfg, dirURL)
	if err != nil {
		return err
	}
	if mkcolDirReady(ctx, client, cfg, dirURL, code) {
		return nil
	}
	switch {
	case code == http.StatusUnauthorized || code == http.StatusForbidden:
		return formatWebDAVStatusError("directory creation", code)
	case code == http.StatusConflict && depth < maxAncestorDepth:
		// Intermediate parent collection does not exist yet — create parent recursively, then retry leaf.
		parent, ok := webdavParentURL(dirURL)
		if !ok {
			return formatWebDAVStatusError("directory creation", code)
		}
		if err := ensureWebDAVDirDepth(ctx, client, cfg, parent, depth+1); err != nil {
			return err
		}
		retryCode, retryErr := doMKCOL(ctx, client, cfg, dirURL)
		if retryErr != nil {
			return retryErr
		}
		if mkcolDirReady(ctx, client, cfg, dirURL, retryCode) {
			return nil
		}
		return formatWebDAVStatusError("directory creation", retryCode)
	default:
		return formatWebDAVStatusError("directory creation", code)
	}
}

func WebDAVTest(ctx context.Context, client *http.Client, cfg WebDAVConfig) error {
	baseURL, _, err := webdavFileURL(cfg)
	if err != nil {
		return err
	}
	code, err := doPROPFIND(ctx, client, cfg, baseURL, true)
	if err != nil {
		return err
	}
	if code == http.StatusUnauthorized || code == http.StatusForbidden {
		return formatWebDAVStatusError("connection test", code)
	}
	// Many WebDAV providers (including Jianguoyun) return 404 or 409 when the target subfolder
	// has not been created yet. Create it recursively and verify connectivity.
	if code == http.StatusNotFound || code == http.StatusConflict {
		if mkErr := ensureWebDAVDir(ctx, client, cfg, baseURL); mkErr != nil {
			return fmt.Errorf("WebDAV directory not found and MKCOL failed: %w", mkErr)
		}
		return nil
	}
	if (code >= 200 && code < 300) || code == 207 {
		return nil
	}
	return fmt.Errorf("WebDAV server returned HTTP %d", code)
}

func WebDAVDownloadWithETag(ctx context.Context, client *http.Client, cfg WebDAVConfig) ([]byte, string, error) {
	return downloadWebDAV(ctx, client, cfg, true)
}
func downloadWebDAV(ctx context.Context, client *http.Client, cfg WebDAVConfig, forUpdate bool) ([]byte, string, error) {
	baseURL, fileURL, err := webdavFileURL(cfg)
	if err != nil {
		return nil, "", err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, fileURL, nil)
	if err != nil {
		return nil, "", err
	}
	req.Header.Set("Accept-Encoding", "identity")
	applyWebDAVAuth(req, cfg)
	resp, err := client.Do(req)
	if err != nil {
		return nil, "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, "", ErrRemoteNotFound
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return nil, "", formatWebDAVStatusError("download", resp.StatusCode)
	}
	if resp.StatusCode == http.StatusConflict {
		// Strict WebDAV servers (notably Jianguoyun / Nutstore) return HTTP 409 Conflict instead of
		// 404 when the parent collection (e.g. /dav/HacBox/) does not exist yet. Probe the parent
		// directory via PROPFIND to distinguish a missing first-time directory from a real conflict.
		probeCode, probeErr := doPROPFIND(ctx, client, cfg, baseURL, true)
		if probeErr == nil {
			if probeCode == http.StatusNotFound || probeCode == http.StatusConflict {
				return nil, "", ErrRemoteNotFound
			}
			if probeCode == http.StatusUnauthorized || probeCode == http.StatusForbidden {
				return nil, "", formatWebDAVStatusError("download", probeCode)
			}
			// Some Jianguoyun accounts return 409 on GET even when the folder exists but the file
			// does not exist yet; verify with a Depth:0 PROPFIND directly on the file resource (no trailing slash).
			if (probeCode >= 200 && probeCode < 300) || probeCode == 207 {
				fileProbeCode, fileProbeErr := doPROPFIND(ctx, client, cfg, fileURL, false)
				if fileProbeErr == nil && (fileProbeCode == http.StatusNotFound || fileProbeCode == http.StatusConflict) {
					return nil, "", ErrRemoteNotFound
				}
			}
		}
		return nil, "", formatWebDAVStatusError("download", resp.StatusCode)
	}
	if resp.StatusCode != http.StatusOK {
		return nil, "", formatWebDAVStatusError("download", resp.StatusCode)
	}
	readBody := func(r *http.Response) ([]byte, error) {
		const limit = 32 << 20
		data, err := io.ReadAll(io.LimitReader(r.Body, limit+1))
		if len(data) > limit {
			return nil, fmt.Errorf("WebDAV snapshot too large")
		}
		return data, err
	}
	data, err := readBody(resp)
	etag := strings.TrimSpace(resp.Header.Get("ETag"))
	if err != nil || !forUpdate || StrongETag(etag) {
		return data, etag, err
	}
	// A PROPFIND validator never authenticates the preceding GET. Re-read
	// under that precondition and bracket weak responses with a second probe.
	resp.Body.Close()
	tag, pfErr := doPROPFINDETag(ctx, client, cfg, fileURL)
	if pfErr != nil {
		return nil, "", pfErr
	}
	if !StrongETag(tag) {
		return data, "", nil
	}
	conditional := req.Clone(ctx)
	conditional.Header.Set("If-Match", tag)
	conditional.Header.Set("Cache-Control", "no-cache")
	fresh, err := client.Do(conditional)
	if err != nil {
		return nil, "", err
	}
	defer fresh.Body.Close()
	if fresh.StatusCode != http.StatusOK {
		if fresh.StatusCode == http.StatusPreconditionFailed || fresh.StatusCode == http.StatusNotFound {
			return nil, "", ErrRemoteConflict
		}
		if fresh.StatusCode == http.StatusNotImplemented {
			return data, "", nil
		}
		return nil, "", formatWebDAVStatusError("conditional download", fresh.StatusCode)
	}
	data, err = readBody(fresh)
	if err != nil {
		return nil, "", err
	}
	actual := strings.TrimSpace(fresh.Header.Get("ETag"))
	if !StrongETag(actual) {
		fresh.Body.Close()
		var pfErr2 error
		actual, pfErr2 = doPROPFINDETag(ctx, client, cfg, fileURL)
		if pfErr2 != nil {
			return nil, "", pfErr2
		}
	}
	if actual != tag {
		return nil, "", ErrRemoteConflict
	}
	return data, tag, nil
}

func webdavSameResourceURL(a, b *url.URL) bool {
	if a == nil || b == nil {
		return false
	}
	schemeA := strings.ToLower(strings.TrimSpace(a.Scheme))
	schemeB := strings.ToLower(strings.TrimSpace(b.Scheme))
	if schemeA != schemeB {
		return false
	}
	if !strings.EqualFold(a.Hostname(), b.Hostname()) {
		return false
	}
	effPort := func(scheme, port string) string {
		if port != "" {
			return port
		}
		switch scheme {
		case "http":
			return "80"
		case "https":
			return "443"
		default:
			return ""
		}
	}
	if effPort(schemeA, a.Port()) != effPort(schemeB, b.Port()) {
		return false
	}
	normPath := func(p string) string {
		if p == "" {
			return "/"
		}
		trimmed := strings.TrimRight(p, "/")
		if trimmed == "" {
			return "/"
		}
		return trimmed
	}
	return normPath(a.Path) == normPath(b.Path) && a.RawQuery == b.RawQuery
}

func extractPropfindETag(raw []byte, fileURL string) string {
	var doc struct {
		XMLName   xml.Name `xml:"DAV: multistatus"`
		Responses []struct {
			Href  string `xml:"DAV: href"`
			Props []struct {
				Status string `xml:"DAV: status"`
				Prop   struct {
					ETag string `xml:"DAV: getetag"`
				} `xml:"DAV: prop"`
			} `xml:"DAV: propstat"`
		} `xml:"DAV: response"`
	}
	target, err := url.Parse(fileURL)
	if err != nil || xml.Unmarshal(raw, &doc) != nil {
		return ""
	}
	var result string
	for _, item := range doc.Responses {
		href := strings.TrimSpace(item.Href)
		u, err := target.Parse(href)
		if href == "" || err != nil || !webdavSameResourceURL(u, target) {
			continue
		}
		for _, p := range item.Props {
			status := strings.Fields(p.Status)
			tag := strings.TrimSpace(p.Prop.ETag)
			if len(status) < 2 || status[1] != "200" || !StrongETag(tag) {
				continue
			}
			if result != "" && tag != result {
				return ""
			}
			result = tag
		}
	}
	return result
}

func doPROPFINDETag(ctx context.Context, client *http.Client, cfg WebDAVConfig, fileURL string) (string, error) {
	req, err := http.NewRequestWithContext(ctx, "PROPFIND", fileURL, strings.NewReader(webdavPropfindETagBody))
	if err != nil {
		return "", err
	}
	req.Header.Set("Depth", "0")
	req.Header.Set("Content-Type", "application/xml; charset=utf-8")
	req.Header.Set("Accept-Encoding", "identity")
	req.Header.Set("Cache-Control", "no-cache")
	applyWebDAVAuth(req, cfg)
	resp, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden ||
		(resp.StatusCode >= 500 && resp.StatusCode != http.StatusNotImplemented) {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return "", formatWebDAVStatusError("ETag probe", resp.StatusCode)
	}
	if resp.StatusCode != http.StatusMultiStatus && (resp.StatusCode < 200 || resp.StatusCode >= 300) {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return "", nil
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 65537))
	if err != nil {
		return "", err
	}
	if len(body) > 65536 {
		return "", nil
	}
	return extractPropfindETag(body, fileURL), nil
}

func WebDAVDownload(ctx context.Context, client *http.Client, cfg WebDAVConfig) ([]byte, error) {
	data, _, err := downloadWebDAV(ctx, client, cfg, false)
	return data, err
}

// StrongETag excludes weak validators, wildcard and malformed lists.
func StrongETag(tag string) bool {
	if len(tag) < 2 || tag[0] != '"' || tag[len(tag)-1] != '"' {
		return false
	}
	for _, ch := range tag[1 : len(tag)-1] {
		if ch < 0x21 || ch == '"' || ch == 0x7f {
			return false
		}
	}
	return true
}
func WebDAVUploadConditional(
	ctx context.Context,
	client *http.Client,
	cfg WebDAVConfig,
	data []byte,
	expectedETag string,
	createOnly bool,
) error {
	return uploadWebDAV(ctx, client, cfg, data, expectedETag, createOnly, nil)
}

func uploadWebDAV(ctx context.Context, client *http.Client, cfg WebDAVConfig,
	data []byte, expectedETag string, createOnly bool, baseDigest *[32]byte) error {
	baseURL, fileURL, err := webdavFileURL(cfg)
	if err != nil {
		return err
	}
	if err := ensureWebDAVDir(ctx, client, cfg, baseURL); err != nil {
		return err
	}
	putOnce := func() (int, error) {
		// Without If-Match the check and write cannot be atomic. Recheck after
		// directory creation and on each retry to minimize the window.
		if baseDigest != nil && expectedETag == "" && !createOnly {
			raw, tag, err := downloadWebDAV(ctx, client, cfg, true)
			if errors.Is(err, ErrRemoteNotFound) {
				return 0, ErrRemoteConflict
			}
			if err != nil {
				return 0, err
			}
			if sha256.Sum256(raw) != *baseDigest {
				return 0, ErrRemoteConflict
			}
			if StrongETag(tag) {
				expectedETag = tag
			}
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodPut, fileURL, bytes.NewReader(data))
		if err != nil {
			return 0, err
		}
		req.Header.Set("Content-Type", "application/json; charset=utf-8")
		if createOnly {
			req.Header.Set("If-None-Match", "*")
		} else if etag := strings.TrimSpace(expectedETag); etag != "" {
			req.Header.Set("If-Match", etag)
		}
		applyWebDAVAuth(req, cfg)
		resp, err := client.Do(req)
		if err != nil {
			return 0, err
		}
		defer resp.Body.Close()
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return resp.StatusCode, nil
	}

	code, err := putOnce()
	if err != nil {
		return err
	}
	if code == http.StatusConflict {
		// Re-ensure directory hierarchy once in case a parent collection was removed concurrently.
		if mkErr := ensureWebDAVDir(ctx, client, cfg, baseURL); mkErr != nil {
			return mkErr
		}
		code, err = putOnce()
		if err != nil {
			return err
		}
	}
	if code == http.StatusPreconditionFailed {
		return fmt.Errorf("%w (HTTP 412)", ErrRemoteConflict)
	}
	if code == http.StatusUnauthorized || code == http.StatusForbidden {
		return formatWebDAVStatusError("upload", code)
	}
	if code < 200 || code >= 300 {
		return formatWebDAVStatusError("upload", code)
	}
	return nil
}

func WebDAVUpload(ctx context.Context, client *http.Client, cfg WebDAVConfig, data []byte) error {
	return WebDAVUploadConditional(ctx, client, cfg, data, "", false)
}
