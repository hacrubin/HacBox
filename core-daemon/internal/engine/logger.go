package engine

import (
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/sagernet/sing-box/log"
)

const maxBufferedLogs = 3000

var (
	ansiEscapeRe    = regexp.MustCompile(`\x1b\[[0-9;?]*[a-zA-Z]`)
	orphanBracketRe = regexp.MustCompile(`\[\d+(?:;\d+)*m`)
	leadingLevelRe  = regexp.MustCompile(`^(?:TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL|PANIC)\[\d+\]\s*`)
)

type LogHub struct {
	mu       sync.RWMutex
	entries  []model.CoreLogEntry
	nextID   atomic.Int64
	listener func(model.CoreLogEntry)
}

func NewLogHub() *LogHub {
	return &LogHub{
		entries: make([]model.CoreLogEntry, 0, 256),
	}
}

func (h *LogHub) SetListener(fn func(model.CoreLogEntry)) {
	h.mu.Lock()
	h.listener = fn
	h.mu.Unlock()
}

func sanitizeLogMessage(raw string) string {
	clean := ansiEscapeRe.ReplaceAllString(raw, "")
	clean = orphanBracketRe.ReplaceAllString(clean, "")
	clean = strings.TrimSpace(clean)
	clean = leadingLevelRe.ReplaceAllString(clean, "")
	return strings.TrimSpace(clean)
}

func (h *LogHub) WriteMessage(level log.Level, message string) {
	clean := sanitizeLogMessage(message)
	if clean == "" {
		return
	}
	entry := model.CoreLogEntry{
		ID:          h.nextID.Add(1),
		TimestampMs: time.Now().UnixMilli(),
		Level:       int(level),
		Message:     clean,
	}
	h.mu.Lock()
	if len(h.entries) >= maxBufferedLogs {
		copy(h.entries, h.entries[1:])
		h.entries[len(h.entries)-1] = entry
	} else {
		h.entries = append(h.entries, entry)
	}
	cb := h.listener
	h.mu.Unlock()

	if cb != nil {
		cb(entry)
	}
}

func (h *LogHub) AppendSystem(level int, message string) {
	h.WriteMessage(log.Level(level), message)
}

func (h *LogHub) Recent() []model.CoreLogEntry {
	h.mu.RLock()
	cp := make([]model.CoreLogEntry, len(h.entries))
	copy(cp, h.entries)
	h.mu.RUnlock()
	return cp
}

func (h *LogHub) Clear() {
	h.mu.Lock()
	h.entries = h.entries[:0]
	h.mu.Unlock()
}
