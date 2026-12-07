//go:build windows

package sysproxy

import (
	"testing"
	"unsafe"
)

func TestWinINetStructLayoutAMD64(t *testing.T) {
	if unsafe.Sizeof(uintptr(0)) != 8 {
		t.Skip("64-bit ABI layout check")
	}
	var opt internetPerConnectionOption
	if got := unsafe.Sizeof(opt); got != 16 {
		t.Fatalf("sizeof(internetPerConnectionOption) = %d, want 16", got)
	}
	if got := unsafe.Offsetof(opt.value); got != 8 {
		t.Fatalf("offsetof(opt.value) = %d, want 8", got)
	}

	var list internetPerConnectionOptionList
	if got := unsafe.Sizeof(list); got != 32 {
		t.Fatalf("sizeof(internetPerConnectionOptionList) = %d, want 32", got)
	}
	if got := unsafe.Offsetof(list.pszConnection); got != 8 {
		t.Fatalf("offsetof(list.pszConnection) = %d, want 8", got)
	}
	if got := unsafe.Offsetof(list.dwOptionCount); got != 16 {
		t.Fatalf("offsetof(list.dwOptionCount) = %d, want 16", got)
	}
	if got := unsafe.Offsetof(list.dwOptionError); got != 20 {
		t.Fatalf("offsetof(list.dwOptionError) = %d, want 20", got)
	}
	if got := unsafe.Offsetof(list.pOptions); got != 24 {
		t.Fatalf("offsetof(list.pOptions) = %d, want 24", got)
	}
}
