//go:build !windows

package sysproxy

import "context"

func SetDataDir(string) {}

func RecoverStaleProxy(context.Context, string, bool) error {
	return nil
}
