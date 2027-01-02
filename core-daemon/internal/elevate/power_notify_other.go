//go:build !windows && !linux && (!darwin || !cgo)

package elevate

// PowerNotifier is a no-op placeholder when no native observer is available.
type PowerNotifier struct{}

func StartPowerNotifier(_ func(event string)) (*PowerNotifier, error) {
	return nil, nil
}

func (n *PowerNotifier) Close() error {
	return nil
}
