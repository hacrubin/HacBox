package cloudsync

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
)

const webdavPropfindBody = `<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>`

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

func ensureWebDAVDirDepth(ctx context.Context, client *http.Client, cfg WebDAVConfig, dirURL string, depth int) error {
	const maxAncestorDepth = 8
	code, err := doMKCOL(ctx, client, cfg, dirURL)
	if err != nil {
		return err
	}
	switch {
	case code >= 200 && code < 300, code == http.StatusMethodNotAllowed, code == http.StatusMovedPermanently, code == http.StatusFound:
		// 201 Created, 200/204 OK, 405 already exists
		return nil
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
		if (retryCode >= 200 && retryCode < 300) || retryCode == http.StatusMethodNotAllowed {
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

func WebDAVDownload(ctx context.Context, client *http.Client, cfg WebDAVConfig) ([]byte, error) {
	baseURL, fileURL, err := webdavFileURL(cfg)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, fileURL, nil)
	if err != nil {
		return nil, err
	}
	applyWebDAVAuth(req, cfg)
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, ErrRemoteNotFound
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return nil, formatWebDAVStatusError("download", resp.StatusCode)
	}
	if resp.StatusCode == http.StatusConflict {
		// Strict WebDAV servers (notably Jianguoyun / Nutstore) return HTTP 409 Conflict instead of
		// 404 when the parent collection (e.g. /dav/HacBox/) does not exist yet. Probe the parent
		// directory via PROPFIND to distinguish a missing first-time directory from a real conflict.
		probeCode, probeErr := doPROPFIND(ctx, client, cfg, baseURL, true)
		if probeErr == nil {
			if probeCode == http.StatusNotFound || probeCode == http.StatusConflict {
				return nil, ErrRemoteNotFound
			}
			if probeCode == http.StatusUnauthorized || probeCode == http.StatusForbidden {
				return nil, formatWebDAVStatusError("download", probeCode)
			}
			// Some Jianguoyun accounts return 409 on GET even when the folder exists but the file
			// does not exist yet; verify with a Depth:0 PROPFIND directly on the file resource (no trailing slash).
			if (probeCode >= 200 && probeCode < 300) || probeCode == 207 {
				fileProbeCode, fileProbeErr := doPROPFIND(ctx, client, cfg, fileURL, false)
				if fileProbeErr == nil && (fileProbeCode == http.StatusNotFound || fileProbeCode == http.StatusConflict) {
					return nil, ErrRemoteNotFound
				}
			}
		}
		return nil, formatWebDAVStatusError("download", resp.StatusCode)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, formatWebDAVStatusError("download", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 32*1024*1024))
}

func WebDAVUpload(ctx context.Context, client *http.Client, cfg WebDAVConfig, data []byte) error {
	baseURL, fileURL, err := webdavFileURL(cfg)
	if err != nil {
		return err
	}
	if err := ensureWebDAVDir(ctx, client, cfg, baseURL); err != nil {
		return err
	}
	putOnce := func() (int, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodPut, fileURL, bytes.NewReader(data))
		if err != nil {
			return 0, err
		}
		req.Header.Set("Content-Type", "application/json; charset=utf-8")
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
	if code == http.StatusUnauthorized || code == http.StatusForbidden {
		return formatWebDAVStatusError("upload", code)
	}
	if code < 200 || code >= 300 {
		return formatWebDAVStatusError("upload", code)
	}
	return nil
}
