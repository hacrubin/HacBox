package libcore

import (
	"encoding/json"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/log"
)

const maxBufferedLogs = 1000

var (
	ansiEscapeRe    = regexp.MustCompile(`\x1b\[[0-9;?]*[a-zA-Z]`)
	orphanBracketRe = regexp.MustCompile(`\[\d+(?:;\d+)*m`)
)

type LogEntry struct {
	TimestampMs int64  `json:"timestampMs"`
	Level       int32  `json:"level"`
	Message     string `json:"message"`
}

type logHub struct {
	mu            sync.RWMutex
	entries       [maxBufferedLogs]LogEntry
	head          int
	count         int
	platform      AndroidPlatform
	streamEnabled atomic.Bool
	// maxLevelPlusOne stores log.Level + 1 so zero-initialized logHub defaults to log.LevelInfo.
	maxLevelPlusOne atomic.Int32
}

var globalLogHub = &logHub{}

func stripLeadingLevelPrefix(s string) string {
	// Fast path for standard sing-box format: "INFO[0001] message"
	idx := strings.IndexByte(s, '[')
	if idx < 4 || idx > 7 {
		return s
	}
	prefix := s[:idx]
	switch prefix {
	case "INFO", "WARN", "DEBUG", "ERROR", "TRACE", "FATAL", "PANIC", "WARNING":
	default:
		return s
	}
	closeIdx := strings.IndexByte(s[idx+1:], ']')
	if closeIdx <= 0 {
		return s
	}
	digits := s[idx+1 : idx+1+closeIdx]
	for i := 0; i < len(digits); i++ {
		if digits[i] < '0' || digits[i] > '9' {
			return s
		}
	}
	return strings.TrimLeft(s[idx+1+closeIdx+1:], " \t")
}

func sanitizeLogMessage(raw string) string {
	clean := raw
	if strings.IndexByte(clean, '\x1b') >= 0 {
		clean = ansiEscapeRe.ReplaceAllString(clean, "")
	}
	if strings.IndexByte(clean, '[') >= 0 && strings.IndexByte(clean, 'm') >= 0 {
		clean = orphanBracketRe.ReplaceAllString(clean, "")
	}
	clean = strings.TrimSpace(clean)
	if clean == "" {
		return ""
	}
	clean = stripLeadingLevelPrefix(clean)
	return strings.TrimSpace(clean)
}

func (h *logHub) SetPlatform(platform AndroidPlatform) {
	h.mu.Lock()
	h.platform = platform
	h.mu.Unlock()
}

func (h *logHub) SetStreamEnabled(enabled bool) {
	h.streamEnabled.Store(enabled)
}

func (h *logHub) SetMaxLevel(level log.Level) {
	h.maxLevelPlusOne.Store(int32(level) + 1)
}

func (h *logHub) maxLevel() log.Level {
	if v := h.maxLevelPlusOne.Load(); v > 0 {
		return log.Level(v - 1)
	}
	return log.LevelInfo
}

func (h *logHub) Count() int {
	h.mu.RLock()
	n := h.count
	h.mu.RUnlock()
	return n
}

func (h *logHub) WriteMessage(level log.Level, message string) {
	// sing-box dispatches all levels (including DEBUG/TRACE) to PlatformWriter regardless of
	// log.level; drop verbose levels early before string sanitization or ring-buffer storage.
	if level > h.maxLevel() {
		return
	}
	clean := sanitizeLogMessage(message)
	if clean == "" {
		return
	}
	entry := LogEntry{
		TimestampMs: time.Now().UnixMilli(),
		Level:       int32(level),
		Message:     clean,
	}
	h.mu.Lock()
	if h.count < maxBufferedLogs {
		idx := (h.head + h.count) % maxBufferedLogs
		h.entries[idx] = entry
		h.count++
	} else {
		h.entries[h.head] = entry
		h.head = (h.head + 1) % maxBufferedLogs
	}
	platform := h.platform
	h.mu.Unlock()

	// Only push individual lines across JNI when the Logs screen is actively subscribed;
	// Go's O(1) ring buffer retains full history for instant hydration on screen open.
	if platform != nil && h.streamEnabled.Load() {
		platform.OnLog(entry.Level, entry.Message)
	}
}

func (h *logHub) RecentJson() string {
	h.mu.RLock()
	cp := make([]LogEntry, h.count)
	if h.count > 0 {
		firstLen := maxBufferedLogs - h.head
		if firstLen > h.count {
			firstLen = h.count
		}
		copy(cp, h.entries[h.head:h.head+firstLen])
		if h.count > firstLen {
			copy(cp[firstLen:], h.entries[:h.count-firstLen])
		}
	}
	h.mu.RUnlock()
	data, _ := json.Marshal(cp)
	return string(data)
}

func (h *logHub) Clear() {
	h.mu.Lock()
	clear(h.entries[:])
	h.head = 0
	h.count = 0
	h.mu.Unlock()
}
