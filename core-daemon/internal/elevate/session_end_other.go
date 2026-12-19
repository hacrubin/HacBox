//go:build !windows && !linux

package elevate

type SessionEndWatcher struct{}

func StartSessionEndWatcher(func()) (*SessionEndWatcher, error) {
	return nil, nil
}

func (*SessionEndWatcher) Close() {}
