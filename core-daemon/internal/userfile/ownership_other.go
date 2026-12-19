//go:build !linux

package userfile

import "os"

func SetTargetOwner(int, int)             {}
func SetTargetOwnerFromSpec(string)       {}
func ChownNewFile(*os.File, string) error { return nil }
func RestoreOwnership(string) error       { return nil }
func RestoreRuntimeOwnership(string) error { return nil }
