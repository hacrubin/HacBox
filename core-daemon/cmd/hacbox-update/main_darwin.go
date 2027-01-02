//go:build darwin && cgo

// hacbox-update is a user-session process. It never elevates or modifies
// system settings. It only exchanges the enclosing app with a verified ZIP.
package main

/*
#cgo LDFLAGS: -framework Foundation -framework Security
#include <stdlib.h>
int HBUpdateTrust(const char *path, const char *version, int current);
*/
import "C"

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"
	"unsafe"

	"golang.org/x/sys/unix"
)

type updatePlan struct {
	Package    string   `json:"package_path"`
	SHA256     string   `json:"sha256"`
	Version    string   `json:"target_version"`
	UpdatesDir string   `json:"updates_dir"`
	DataDir    string   `json:"data_dir"`
	ParentPID  int      `json:"current_pid"`
	Args       []string `json:"relaunch_args"`
}

func (p updatePlan) validate() error {
	if p.ParentPID <= 1 || p.ParentPID != os.Getppid() {
		return errors.New("invalid update parent")
	}
	if !filepath.IsAbs(p.UpdatesDir) || !filepath.IsAbs(p.DataDir) ||
		filepath.Dir(p.Package) != filepath.Clean(p.UpdatesDir) || !strings.EqualFold(filepath.Ext(p.Package), ".zip") {
		return errors.New("update must be a ZIP in the updates directory")
	}
	if !slices.Equal(p.Args, []string{"--show"}) && !slices.Equal(p.Args, []string{"--data-dir", p.DataDir, "--show"}) {
		return errors.New("unsupported relaunch arguments")
	}
	if !regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?(-[A-Za-z0-9.-]+)?$`).MatchString(p.Version) {
		return errors.New("invalid macOS update version")
	}
	return nil
}

func trustedApp(app, version string, current bool) bool {
	a, v := C.CString(app), C.CString(version)
	defer C.free(unsafe.Pointer(a))
	defer C.free(unsafe.Pointer(v))
	var isCurrent C.int
	if current {
		isCurrent = 1
	}
	return C.HBUpdateTrust(a, v, isCurrent) == 1
}

func (p updatePlan) record(err error, rolledBack bool) {
	message := ""
	if err != nil {
		message = err.Error()
	}
	result, _ := json.Marshal(map[string]any{
		"targetVersion": p.Version, "ok": err == nil, "error": message, "rolledBack": rolledBack,
		"timestamp": time.Now().UTC().Format(time.RFC3339),
	})
	if log, openErr := os.OpenFile(filepath.Join(p.UpdatesDir, "apply-update.log"),
		os.O_WRONLY|os.O_CREATE|os.O_APPEND|unix.O_NOFOLLOW, 0600); openErr == nil {
		_, _ = fmt.Fprintln(log, string(result))
		_ = log.Close()
	}
	file, e := os.CreateTemp(p.UpdatesDir, ".apply-result-")
	if e != nil {
		return
	}
	defer os.Remove(file.Name())
	_, e = file.Write(result)
	if errors.Join(e, file.Close()) == nil {
		_ = os.Rename(file.Name(), filepath.Join(p.UpdatesDir, "last-apply-result.json"))
	}
}

// Only a child that starts successfully and remains running past early
// initialization is considered a replacement. Never kill a running GUI.
func launch(app string, args []string, observe time.Duration) error {
	cmd := exec.Command(filepath.Join(app, "Contents/MacOS/HacBox"), args...)
	cmd.Dir = "/"
	if err := cmd.Start(); err != nil {
		return err
	}
	if observe == 0 {
		return cmd.Process.Release()
	}
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	select {
	case err := <-done:
		if err == nil {
			return errors.New("updated app exited during startup")
		}
		return fmt.Errorf("updated app exited during startup: %w", err)
	case <-time.After(observe):
		return nil
	}
}

type launchApp func(string, []string, time.Duration) error

// Both paths are on the same volume. Even a crash during the exchange
// leaves an intact app at the install location. Keep the original bundle
// when a second exchange fails, reporting its path for manual recovery.
func (p updatePlan) replace(app, staged string, start launchApp) (preserve bool, err error) {
	// Keep both directory identities pinned across the launch observation.
	original, err := os.Open(app)
	if err != nil {
		return false, err
	}
	defer original.Close()
	candidate, err := os.Open(staged)
	if err != nil {
		return false, err
	}
	defer candidate.Close()
	if err = unix.RenamexNp(app, staged, unix.RENAME_SWAP); err != nil {
		p.record(err, false)
		return false, errors.Join(err, start(app, p.Args, 0))
	}
	if err = start(app, p.Args, 10*time.Second); err == nil {
		p.record(nil, false)
		return false, nil
	}
	sameDir := func(dir *os.File, path string) bool {
		expected, e := dir.Stat()
		actual, statErr := os.Lstat(path)
		return e == nil && statErr == nil && actual.IsDir() && os.SameFile(expected, actual)
	}
	if !sameDir(candidate, app) || !sameDir(original, staged) {
		err = fmt.Errorf("%w; installation changed during startup, rollback skipped. Check %s", err, staged)
		p.record(err, false)
		return true, err
	}
	if rollback := unix.RenamexNp(app, staged, unix.RENAME_SWAP); rollback != nil {
		err = fmt.Errorf("%w; rollback failed: %v. Original app retained at %s", err, rollback, staged)
		p.record(err, false)
		return true, err
	}
	p.record(err, true)
	return false, errors.Join(err, start(app, p.Args, 0))
}

func reply(status, message string) error {
	return json.NewEncoder(os.Stdout).Encode(map[string]string{"status": status, "message": message})
}

func run() error {
	if len(os.Args) != 2 || os.Args[1] != "--apply" {
		return errors.New("expected --apply")
	}
	reader := bufio.NewReaderSize(os.Stdin, 64<<10)
	line, err := reader.ReadSlice('\n')
	if err != nil {
		return err
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	exe, err = filepath.EvalSymlinks(exe)
	if err != nil {
		return err
	}
	app := filepath.Dir(filepath.Dir(filepath.Dir(exe)))
	if filepath.Ext(app) != ".app" || exe != filepath.Join(app, "Contents/MacOS/hacbox-update") ||
		!trustedApp(app, "", true) {
		return reply("manual", "Open the complete HacBox.app as a regular user to install updates.")
	}
	// Serialize competing windows without creating any file inside the app.
	lock, err := os.Open(exe)
	if err != nil {
		return err
	}
	defer lock.Close()
	if unix.Flock(int(lock.Fd()), unix.LOCK_EX|unix.LOCK_NB) != nil {
		return errors.New("another update is in progress")
	}
	var p updatePlan
	if err := json.Unmarshal(line, &p); err != nil {
		return err
	}
	if err := p.validate(); err != nil {
		return err
	}
	before, err := os.Lstat(app)
	if err != nil || !before.IsDir() {
		return errors.New("installed app is no longer available")
	}
	work, err := os.MkdirTemp(filepath.Dir(app), ".HacBox-update-")
	if err != nil {
		return reply("manual", "Move HacBox to a writable Applications folder or replace it manually.")
	}
	preserve := false
	defer func() {
		if !preserve {
			_ = os.RemoveAll(work)
		}
	}()
	archive, staged := filepath.Join(work, "verified.zip"), filepath.Join(work, "HacBox.app")
	if err := stageArchive(p.Package, archive, p.SHA256); err != nil {
		return err
	}
	if err := extractApp(archive, work); err != nil {
		return err
	}
	if err := validateExecutables(app, staged); err != nil {
		return err
	}
	if !trustedApp(staged, p.Version, false) {
		return errors.New("the new app failed bundle integrity, identifier or version checks")
	}
	if err := reply("ready", ""); err != nil {
		return err
	}
	// A vanished UI or a preflight timeout never constitutes a commit.
	if ack, err := reader.ReadSlice('\n'); err != nil || string(ack) != "apply\n" {
		return errors.New("update was not confirmed")
	}
	deadline := time.Now().Add(2 * time.Minute)
	for os.Getppid() == p.ParentPID {
		if time.Now().After(deadline) {
			err := errors.New("HacBox did not quit in time. The installation is unchanged")
			p.record(err, false)
			return err
		}
		time.Sleep(100 * time.Millisecond)
	}
	installed, err := os.Lstat(app)
	if err != nil || !os.SameFile(before, installed) || !trustedApp(staged, p.Version, false) {
		err := errors.New("the installation changed during handoff")
		p.record(err, false)
		return err
	}
	preserve, err = p.replace(app, staged, launch)
	return err
}

func main() {
	if err := run(); err != nil {
		_ = reply("error", err.Error())
		os.Exit(1)
	}
}
