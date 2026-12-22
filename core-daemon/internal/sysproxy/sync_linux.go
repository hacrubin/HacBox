//go:build linux

package sysproxy

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strconv"
	"time"
)

func ownedPreviousTarget(state linuxProxyState, existing *OwnershipRecord, target string) (string, bool) {
	if state.Mode != "manual" {
		return "", false
	}
	cur := state.primaryEndpoint()
	if !isValidLoopbackTarget(cur) || cur == target || !existing.ownsEndpoint(cur) {
		return "", false
	}
	// Refuse if any protocol points to a third-party endpoint different from cur.
	if state.changedOwner(cur) {
		return "", false
	}
	return cur, true
}

// SyncUserProxy checks, restores, or clears a HacBox-owned desktop proxy in the
// active Linux desktop user session without clobbering third-party proxy tools.
func SyncUserProxy(ctx context.Context, target string, bypass []string, clear bool) error {
	if ctx == nil {
		ctx = context.Background()
	}
	host, rawPort, err := net.SplitHostPort(target)
	port, portErr := strconv.Atoi(rawPort)
	if err != nil || host != "127.0.0.1" || portErr != nil || port < 1 || port > 65535 {
		return errors.New("invalid local proxy target")
	}
	if !clear {
		dialer := net.Dialer{Timeout: time.Second}
		conn, err := dialer.DialContext(ctx, "tcp4", target)
		if err != nil {
			return errProxyUnavailable
		}
		_ = conn.Close()
	}

	unlock, err := activeOwnDriver.lockCrossProc(ctx)
	if err != nil {
		return err
	}
	defer unlock()

	mu.Lock()
	defer mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	if clear {
		return clearLocked(ctx, target)
	}

	state, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return err
	}
	existing, err := activeOwnDriver.loadRecord()
	if err != nil {
		return fmt.Errorf("read proxy ownership record during sync: %w", err)
	}
	if state.changedOwner(target) {
		cur, ok := ownedPreviousTarget(state, existing, target)
		if !ok || activeOwnDriver.probePortOpen(ctx, cur) {
			return ErrProxyChanged
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		// Re-read DE proxy state after TCP probe to eliminate TOCTOU races.
		latest, err := activeOwnDriver.readState(ctx)
		if err != nil {
			return err
		}
		latestCur, latestOK := ownedPreviousTarget(latest, existing, target)
		if !latestOK || latestCur != cur || latest.Mode != state.Mode {
			return ErrProxyChanged
		}
		state = latest
	}
	if err := ctx.Err(); err != nil {
		return err
	}

	normBypass := normalizeLinuxBypass(bypass)
	if state.Mode == "manual" && state.primaryEndpoint() == target {
		if !existing.ownsEndpoint(target) && activeServer != target {
			return ErrProxyChanged
		}
	}

	if state.matches(target, normBypass) {
		commit, _, err := prepareOwnershipWriteAheadLocked(state, target, normBypass, true)
		if err != nil {
			return err
		}
		commit()
		activeServer = target
		writeManagedProxyEnvFile(currentDataDir(), target, normBypass)
		return nil
	}

	commit, rollback, err := prepareOwnershipWriteAheadLocked(state, target, normBypass, true)
	if err != nil {
		return err
	}
	desired := linuxProxyState{
		Backend:     state.Backend,
		Mode:        "manual",
		HTTPHost:    host,
		HTTPPort:    port,
		HTTPSHost:   host,
		HTTPSPort:   port,
		SOCKSHost:   host,
		SOCKSPort:   port,
		IgnoreHosts: normBypass,
	}
	if err := activeOwnDriver.applyState(ctx, desired); err != nil {
		rollback()
		return err
	}
	commit()
	activeServer = target
	writeManagedProxyEnvFile(currentDataDir(), target, normBypass)

	verified, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return err
	}
	if !verified.matches(target, normBypass) {
		return errProxyNotApplied
	}
	return nil
}

// CheckUserProxy performs a strictly read-only check of the active Linux desktop
// proxy configuration against target (127.0.0.1:<port>). It never mutates DE
// settings or ownership records.
func CheckUserProxy(ctx context.Context, target string) error {
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	host, rawPort, err := net.SplitHostPort(target)
	port, portErr := strconv.Atoi(rawPort)
	if err != nil || host != "127.0.0.1" || portErr != nil || port < 1 || port > 65535 {
		return errors.New("invalid local proxy target")
	}
	state, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return err
	}
	if state.matches(target, nil) {
		return nil
	}
	if state.changedOwner(target) {
		return ErrProxyChanged
	}
	return errProxyNotApplied
}
