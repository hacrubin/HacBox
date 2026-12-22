package agent

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"

	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

const (
	Read    = 1
	Control = 2
	Admin   = 3
)

func Level(permission string) int {
	switch permission {
	case "admin":
		return Admin
	case "control":
		return Control
	default:
		return Read
	}
}

func Required(method string) int {
	switch method {
	case "agent/ping", "agent/status", "agent/nodes/list", "agent/groups/list", "agent/policy/list",
		"agent/routing/get", "agent/route/explain", "agent/appProxy/list", "agent/settings/get",
		"agent/diag/logs", "agent/diag/connections", "agent/diag/egress", "agent/diag/traffic", "agent/rollback/list", "agent/audit/list":
		return Read
	case "agent/core/start", "agent/core/stop", "agent/core/reload", "agent/core/resetNetwork",
		"agent/mode/set", "agent/nodes/select", "agent/nodes/test", "agent/policy/select", "agent/policy/test",
		"agent/routing/ruleSave", "agent/routing/ruleDelete", "agent/routing/ruleToggle", "agent/routing/profileSelect", "agent/routing/dryRun",
		"agent/appProxy/update", "agent/settings/update", "agent/diag/closeConnection", "agent/rollback/apply":
		return Control
	case "agent/subscription/add", "agent/subscription/refresh", "agent/subscription/refreshAll", "agent/subscription/importText", "agent/ruleset/update", "agent/ruleset/updateAll":
		return Admin
	}
	return 0
}

func Lock(path string, exclusive bool) (*os.File, error) {
	return userfile.Lock(path, exclusive)
}

func Publish(path, sid string, data []byte) error {
	dir := filepath.Dir(path)
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return err
	}
	name := filepath.Join(dir, ".agent-"+hex.EncodeToString(nonce[:]))
	f, err := privateFile(name, sid)
	if err != nil {
		return err
	}
	defer os.Remove(name)
	if _, err = f.Write(data); err == nil {
		err = userfile.ChownNewFile(f, dir)
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(name, path)
}

func ReadLocal(path string) ([]byte, error) {
	st, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !st.Mode().IsRegular() {
		return nil, errors.New("expected a regular file")
	}
	return os.ReadFile(path)
}

func RemoveOwned(path string, raw []byte) {
	if b, err := ReadLocal(path); err == nil && bytes.Equal(b, raw) {
		_ = os.Remove(path)
	}
}
