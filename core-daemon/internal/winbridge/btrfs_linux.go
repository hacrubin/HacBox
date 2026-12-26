//go:build linux

package winbridge

import (
	"fmt"
	"math"
	"os"

	"github.com/cilium/ebpf/btf"
)

// Btrfs may be built in or loaded separately. A cgroup program has no
// module attachment, so normal CO-RE relocations only see vmlinux.
func (c *hookConfig) configureBtrfs() error {
	if _, err := os.Stat("/sys/fs/btrfs"); os.IsNotExist(err) {
		return nil
	}
	var spec *btf.Spec
	var err error
	if _, statErr := os.Stat("/sys/kernel/btf/btrfs"); statErr == nil {
		spec, err = btf.LoadKernelModuleSpec("btrfs")
	} else {
		spec, err = btf.LoadKernelSpec()
	}
	if err != nil {
		return err
	}
	var inode, root *btf.Struct
	if err = spec.TypeByName("btrfs_inode", &inode); err != nil {
		return err
	}
	if err = spec.TypeByName("btrfs_root", &root); err != nil {
		return err
	}
	return c.setBtrfsLayout(inode, root)
}

func (c *hookConfig) setBtrfsLayout(inode, root *btf.Struct) error {
	offset := func(s *btf.Struct, field string) int32 {
		for _, m := range s.Members {
			if m.Name == field {
				return int32(m.Offset.Bytes())
			}
		}
		return -1
	}
	vfs, ptr, dev := offset(inode, "vfs_inode"), offset(inode, "root"), offset(root, "anon_dev")
	if vfs < 0 || ptr < 0 || dev < 0 || ptr == vfs {
		return fmt.Errorf("missing Btrfs inode or root fields in BTF")
	}
	delta := ptr - vfs
	if delta < math.MinInt16 || delta > math.MaxInt16 || dev > math.MaxUint16 {
		return fmt.Errorf("Btrfs field offset exceeds hook layout")
	}
	c.BtrfsRootDelta = int16(delta)
	c.BtrfsAnonDev = uint16(dev)
	return nil
}
