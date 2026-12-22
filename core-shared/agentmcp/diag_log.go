package agentmcp

import (
	"context"
	"errors"
	"net"
	"strings"
)

type redactedLogWriter struct {
	kind string
	emit func(int, string)
}

func (w *redactedLogWriter) Write(p []byte) (int, error) {
	if w.emit == nil {
		return len(p), nil
	}
	msg := strings.TrimSpace(string(p))
	if msg == "" {
		return len(p), nil
	}
	// Strip client IP/host/path details while preserving the actionable TLS/HTTP reason.
	reason := msg
	if idx := strings.LastIndex(msg, ": "); idx >= 0 && idx+2 < len(msg) {
		reason = strings.TrimSpace(msg[idx+2:])
	}
	if len(reason) > 120 {
		reason = reason[:120]
	}
	if strings.Contains(msg, "TLS handshake error") {
		w.emit(3, "[agentmcp] "+w.kind+" TLS handshake error: "+reason)
	} else {
		w.emit(3, "[agentmcp] "+w.kind+" server error: "+reason)
	}
	return len(p), nil
}

func sanitizeLogReason(err error) string {
	if err == nil {
		return "none"
	}
	switch {
	case errors.Is(err, context.DeadlineExceeded):
		return "timeout"
	case errors.Is(err, context.Canceled):
		return "canceled"
	case errors.Is(err, net.ErrClosed):
		return "closed"
	}
	s := strings.TrimSpace(err.Error())
	if idx := strings.LastIndex(s, ": "); idx >= 0 && idx+2 < len(s) {
		s = strings.TrimSpace(s[idx+2:])
	}
	if len(s) > 96 {
		s = s[:96]
	}
	if s == "" {
		return "unavailable"
	}
	return s
}
