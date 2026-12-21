package winbridge

// Keep the generated little-endian CO-RE object in source control. Linux builds
// need neither a C compiler nor host kernel headers. Regenerate with LLVM 18.
//go:generate go run github.com/cilium/ebpf/cmd/bpf2go -target bpfel -tags linux -no-global-types bridge bpf/bridge.c -- -O2 -Wall -Werror -fdebug-compilation-dir=.
