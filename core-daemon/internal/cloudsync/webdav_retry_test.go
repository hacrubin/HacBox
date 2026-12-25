package cloudsync

import (
	"crypto/sha256"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestWebDAVRechecksContentOnRetry(t *testing.T) {
	for _, removed := range []bool{false, true} {
		var reads, writes int
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch r.Method {
			case "GET":
				reads++
				if reads == 1 {
					_, _ = io.WriteString(w, "old")
				} else if removed {
					w.WriteHeader(404)
				} else {
					_, _ = io.WriteString(w, "other")
				}
			case "PUT":
				writes++
				w.WriteHeader(409)
			case "MKCOL":
				w.WriteHeader(201)
			default:
				w.WriteHeader(405)
			}
		}))
		cfg := WebDAVConfig{BaseURL: server.URL + "/dav/"}
		digest := sha256.Sum256([]byte("old"))
		err := uploadWebDAV(t.Context(), server.Client(), cfg, []byte("new"), "", false, &digest)
		server.Close()
		if !errors.Is(err, ErrRemoteConflict) || writes != 1 {
			t.Fatalf("removed=%v: got %v after %d PUTs", removed, err, writes)
		}
	}
}
