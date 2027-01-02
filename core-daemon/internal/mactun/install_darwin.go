//go:build cgo

package mactun

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"time"
)

// Installed includes an incomplete installation so the UI can still offer
// repair and removal. Only a successful, authenticated Ping means ready.
func Installed() bool {
	for _, path := range []string{installedJob, installedHelper} {
		if _, err := os.Lstat(path); !os.IsNotExist(err) {
			return true
		}
	}
	return false
}

func serviceFilesReady() bool {
	for _, path := range []string{installedJob, installedHelper} {
		info, err := os.Lstat(path)
		if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&022 != 0 || info.Sys().(*syscall.Stat_t).Uid != 0 {
			return false
		}
	}
	return true
}

// Only an explicit desktop install/repair/remove action reaches authorization.
// The RPC supplies neither a path nor the identity to approve.
func Manage(install bool) error {
	if !Supported() {
		return errors.New("the network service requires a regular, non-isolated HacBox.app session")
	}
	if !install && !Installed() {
		return nil
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	args, err := serviceArgs(install, exe, coreHash(), os.Getuid())
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, "/usr/bin/osascript", args...)
	cmd.Dir = "/"
	cmd.Env = []string{"PATH=/usr/bin:/bin:/usr/sbin:/sbin"}
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		if ctx.Err() != nil {
			return fmt.Errorf("network service administrator approval: %w", ctx.Err())
		}
		if strings.Contains(stderr.String(), "(-128)") {
			return errors.New("network service administrator approval cancelled")
		}
		return fmt.Errorf("network service: %w (%s)", err, strings.TrimSpace(stderr.String()))
	}
	if install != Installed() {
		return errors.New("network service installation did not complete")
	}
	return nil
}
