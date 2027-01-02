//go:build !windows && !linux && !darwin

package sysproxy

import (
	"context"
	"errors"
)

func SyncUserProxy(context.Context, string, []string, bool) error {
	return errors.New("user session proxy sync is only available on Windows")
}

func CheckUserProxy(context.Context, string) error {
	return nil
}
