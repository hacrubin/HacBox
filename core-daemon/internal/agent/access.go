package agent

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"

	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

const (
	Read    = agentmcp.Read
	Control = agentmcp.Control
	Admin   = agentmcp.Admin
)

func Level(permission string) int { return agentmcp.Level(permission) }

func Required(method string) int { return agentmcp.Required(method) }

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
	raw, err := os.ReadFile(path)
	if err != nil && errors.Is(err, os.ErrPermission) {
		if ensureServiceReadable(path) == nil {
			return os.ReadFile(path)
		}
	}
	return raw, err
}

func RemoveOwned(path string, raw []byte) {
	if b, err := ReadLocal(path); err == nil && bytes.Equal(b, raw) {
		_ = os.Remove(path)
	}
}
