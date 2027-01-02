//go:build darwin && cgo

package main

import (
	"archive/zip"
	"crypto/sha256"
	"debug/macho"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
)

const (
	maxArchive  = 512 << 20
	maxExpanded = 1 << 30
	maxEntries  = 32768
)

// Work on a private snapshot. The GUI's verified file can otherwise be
// replaced between handoff and extraction.
func stageArchive(source, dest, expected string) error {
	in, err := os.Open(source)
	if err != nil {
		return err
	}
	defer in.Close()
	info, err := in.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() > maxArchive {
		return errors.New("update must be a regular ZIP under 512 MiB")
	}
	out, err := os.OpenFile(dest, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	hash := sha256.New()
	n, err := io.Copy(io.MultiWriter(hash, out), io.LimitReader(in, maxArchive+1))
	err = errors.Join(err, out.Close())
	if err != nil {
		return err
	}
	if n != info.Size() || !strings.EqualFold(hex.EncodeToString(hash.Sum(nil)), expected) {
		return errors.New("update SHA-256 changed during handoff")
	}
	return nil
}

func extractApp(archive, directory string) error {
	z, err := zip.OpenReader(archive)
	if err != nil {
		return err
	}
	defer z.Close()
	if len(z.File) > maxEntries {
		return errors.New("too many ZIP entries")
	}
	root, err := os.OpenRoot(directory)
	if err != nil {
		return err
	}
	defer root.Close()
	remaining := uint64(maxExpanded)
	for _, file := range z.File {
		name := strings.TrimSuffix(file.Name, "/")
		if !fs.ValidPath(name) || strings.ContainsAny(name, "\\\x00") {
			return fmt.Errorf("invalid ZIP path %q", name)
		}
		// ditto --sequesterRsrc keeps AppleDouble records in __MACOSX.
		// This bundle has no required resource forks.
		if name == "__MACOSX" || strings.HasPrefix(name, "__MACOSX/") {
			continue
		}
		if name != "HacBox.app" && !strings.HasPrefix(name, "HacBox.app/") {
			return errors.New("unexpected top-level entry in HacBox ZIP")
		}
		mode := file.Mode()
		if mode.IsDir() {
			if err := root.MkdirAll(name, 0755); err != nil {
				return err
			}
			continue
		}
		if !mode.IsRegular() || file.UncompressedSize64 > remaining {
			return errors.New("unsupported entry type or oversized update")
		}
		remaining -= file.UncompressedSize64
		// Some versions of ditto store metadata alongside the executable
		// instead. Materializing ._HacBox as a file breaks the resource seal.
		if strings.HasPrefix(path.Base(name), "._") {
			if err := checkAppleDouble(file); err != nil {
				return err
			}
			continue
		}
		if err := root.MkdirAll(path.Dir(name), 0755); err != nil {
			return err
		}
		if err := extractFile(root, file, name); err != nil {
			return err
		}
	}
	return nil
}

func checkAppleDouble(file *zip.File) error {
	in, err := file.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	// AppleDouble magic 0x00051607 and version 2, both big-endian.
	var header [8]byte
	if _, err = io.ReadFull(in, header[:]); err != nil || header != [8]byte{0, 5, 0x16, 7, 0, 2, 0, 0} {
		return errors.New("invalid AppleDouble metadata in macOS update")
	}
	return nil
}

func extractFile(root *os.Root, file *zip.File, name string) error {
	in, err := file.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	perm := fs.FileMode(0644)
	if file.Mode()&0111 != 0 {
		perm = 0755
	}
	out, err := root.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, perm)
	if err != nil {
		return err
	}
	n, err := io.Copy(out, io.LimitReader(in, int64(file.UncompressedSize64)+1))
	if err == nil && uint64(n) != file.UncompressedSize64 {
		err = io.ErrUnexpectedEOF
	}
	return errors.Join(err, out.Close())
}

func validateExecutables(current, staged string) error {
	files := []string{
		"MacOS/HacBox", "MacOS/hacbox-core", "MacOS/hacbox-cli",
		"MacOS/hacbox-update", "Library/LaunchServices/hacbox-tun-helper",
	}
	// This distribution cannot install or upgrade apps with system extensions.
	for _, app := range []string{current, staged} {
		if _, err := os.Lstat(filepath.Join(app, "Contents/Library/SystemExtensions")); !os.IsNotExist(err) {
			return errors.New("apps with system extensions require manual installation")
		}
	}
	for _, relative := range files {
		file := filepath.Join(staged, "Contents", relative)
		info, err := os.Lstat(file)
		if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0100 == 0 {
			return fmt.Errorf("missing executable %s", relative)
		}
		m, err := macho.Open(file)
		if err != nil {
			return err
		}
		m.Close()
		if m.Type != macho.TypeExec || m.Cpu != macho.CpuArm64 {
			return fmt.Errorf("incompatible macOS executable %s", relative)
		}
	}
	return nil
}
