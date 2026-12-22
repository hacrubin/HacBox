//go:build !windows

package agent

import (
	"os"
)

func privateFile(name, sid string) (*os.File, error) {
	return os.OpenFile(name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
}

func ensureServiceReadable(string) error {
	return os.ErrPermission
}
