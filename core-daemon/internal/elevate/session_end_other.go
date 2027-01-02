//go:build !windows && !linux && (!darwin || !cgo)

package elevate

type SessionEndWatcher struct{}

func StartSessionEndWatcher(func()) (*SessionEndWatcher, error) {
	return nil, nil
}

func (*SessionEndWatcher) Close() {}
