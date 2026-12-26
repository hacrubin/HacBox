//go:build !linux && !windows

package userfile

import (
	"os"
	"path/filepath"
)

func SetTargetOwner(int, int)       {}
func SetTargetOwnerFromSpec(string) {}
func DesktopUserDirs(string) (string, string) {
	home, _ := os.UserHomeDir()
	return home, filepath.Join(home, ".config")
}
func ChownNewFile(*os.File, string) error  { return nil }
func RestoreOwnership(string) error        { return nil }
func RestoreRuntimeOwnership(string) error { return nil }
