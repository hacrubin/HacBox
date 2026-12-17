//go:build !android

package libcore

func purgeNativeHeap(aggressive bool) {
	_ = aggressive
}
