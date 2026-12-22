package agent

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

type Action struct {
	ID          string `json:"id"`
	TimestampMs int64  `json:"timestampMs"`
	Method      string `json:"method"`
	Summary     string `json:"summary"`
	SnapshotID  string `json:"snapshotId"`
	CanUndo     bool   `json:"canUndo"`
	Scope       string `json:"scope"`
}

func actionSummary(method string) string {
	return strings.ReplaceAll(strings.TrimPrefix(method, "agent/"), "/", " ")
}

func NewAction(method, scope string, undo bool) Action {
	var random [8]byte
	if _, err := rand.Read(random[:]); err != nil {
		panic(err)
	}
	id := fmt.Sprintf("%019d-%x", time.Now().UnixNano(), random)
	var snapshotID string
	if undo {
		snapshotID = id
	}
	return Action{ID: id, SnapshotID: snapshotID, TimestampMs: model.NowMs(), Method: method, Summary: actionSummary(method), CanUndo: undo, Scope: scope}
}

type History struct {
	Dir, SID string
}

func (h History) dir() string   { return filepath.Join(h.Dir, "agent-snapshots") }
func (h History) audit() string { return filepath.Join(h.Dir, "logs", "agent-audit.jsonl") }

func validID(id string) bool {
	if len(id) != 36 || id[19] != '-' {
		return false
	}
	for _, d := range id[:19] {
		if d < '0' || d > '9' {
			return false
		}
	}
	_, err := hex.DecodeString(id[20:])
	return err == nil
}

func (h History) IDs() []string {
	files, _ := os.ReadDir(h.dir())
	ids := []string{}
	for _, entry := range files {
		if name, ok := strings.CutSuffix(entry.Name(), ".json"); ok && validID(name) && entry.Type().IsRegular() {
			ids = append(ids, name)
		}
	}
	sort.Sort(sort.Reverse(sort.StringSlice(ids)))
	return ids
}

func (h History) ensureDir(dir string) error {
	if err := os.Mkdir(dir, 0700); err == nil {
		if err := userfile.RestoreOwnership(h.Dir); err != nil {
			return err
		}
	} else if !os.IsExist(err) {
		return err
	}
	if st, err := os.Lstat(dir); err != nil || !st.IsDir() {
		return ErrInvalid
	}
	return nil
}

func (h History) Save(id string, value any) error {
	if !validID(id) {
		return ErrInvalid
	}
	if err := h.ensureDir(h.dir()); err != nil {
		return err
	}
	raw, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return Publish(filepath.Join(h.dir(), id+".json"), h.SID, raw)
}
func (h History) Load(id string, value any) error {
	if !validID(id) {
		return ErrInvalid
	}
	raw, err := ReadLocal(filepath.Join(h.dir(), id+".json"))
	if err != nil {
		return ErrInvalid
	}
	return json.Unmarshal(raw, value)
}
func (h History) Remove(id string) {
	if validID(id) {
		_ = os.Remove(filepath.Join(h.dir(), id+".json"))
	}
}

// Snapshots outlive the rotating audit log. The writer puts the action
// first so listing never has to deserialize credentials or rule-set files.
func (h History) snapshotAction(id string) (Action, bool) {
	var a Action
	path := filepath.Join(h.dir(), id+".json")
	st, err := os.Lstat(path)
	if err != nil || !st.Mode().IsRegular() {
		return a, false
	}
	f, err := os.Open(path)
	if err != nil {
		return a, false
	}
	defer f.Close()
	dec := json.NewDecoder(io.LimitReader(f, 4096))
	if t, err := dec.Token(); err != nil || t != json.Delim('{') {
		return a, false
	}
	if key, err := dec.Token(); err != nil || key != "action" || dec.Decode(&a) != nil {
		return a, false
	}
	if a.ID != id || a.SnapshotID != id || Required(a.Method) < Control || (a.Scope != "control" && a.Scope != "admin") {
		return a, false
	}
	a.Summary = actionSummary(a.Method)
	return a, true
}

func (h History) Prune(limit int) {
	ids := h.IDs()
	if len(ids) <= limit {
		return
	}
	for _, id := range ids {
		// Older builds also saved non-undoable runtime operations.
		if a, ok := h.snapshotAction(id); ok && !a.CanUndo {
			h.Remove(id)
			continue
		}
		if limit <= 0 {
			h.Remove(id)
		} else {
			limit--
		}
	}
}

const auditLimit = 2 << 20

// Atomic replacement also avoids appending through a pre-existing symlink.
func (h History) Record(a Action) error {
	if err := h.ensureDir(filepath.Dir(h.audit())); err != nil {
		return err
	}
	old, err := ReadLocal(h.audit())
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	line, err := json.Marshal(a)
	if err != nil {
		return err
	}
	if len(old)+len(line)+1 > auditLimit {
		_, old, _ = bytes.Cut(old[max(0, len(old)-auditLimit/2):], []byte{'\n'})
	}
	return Publish(h.audit(), h.SID, append(append(old, line...), '\n'))
}

func (h History) List(limit int, snapshots bool, scope string) []Action {
	if limit < 1 || limit > 100 {
		limit = 50
	}
	result := []Action{}
	exists := map[string]bool{}
	for _, id := range h.IDs() {
		if snapshots {
			a, ok := h.snapshotAction(id)
			if ok && a.CanUndo && (a.Scope != "admin" || scope == "admin") {
				result = append(result, a)
				if len(result) == limit {
					break
				}
			}
		} else {
			exists[id] = true
		}
	}
	if snapshots {
		return result
	}
	raw, _ := ReadLocal(h.audit())
	lines := bytes.Split(raw, []byte{'\n'})
	for i := len(lines) - 1; i >= 0 && len(result) < limit; i-- {
		var a Action
		if json.Unmarshal(lines[i], &a) != nil || !validID(a.ID) || (a.SnapshotID != "" && a.ID != a.SnapshotID) || Required(a.Method) < Control {
			continue
		}
		if a.Scope != "control" && a.Scope != "admin" {
			continue
		}
		a.Summary = actionSummary(a.Method)
		a.CanUndo = a.CanUndo && exists[a.SnapshotID] && (a.Scope != "admin" || scope == "admin")
		if !a.CanUndo {
			a.SnapshotID = ""
		}
		result = append(result, a)
	}
	return result
}
