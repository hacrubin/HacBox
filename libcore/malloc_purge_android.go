//go:build android

package libcore

/*
#include <malloc.h>

static void hacbox_purge_native_heap(int aggressive) {
#ifdef M_PURGE_ALL
	if (aggressive) {
		if (mallopt(M_PURGE_ALL, 0) != 0) {
			return;
		}
	}
#endif
#ifdef M_PURGE
	mallopt(M_PURGE, 0);
#endif
}
*/
import "C"

func purgeNativeHeap(aggressive bool) {
	if aggressive {
		C.hacbox_purge_native_heap(1)
	} else {
		C.hacbox_purge_native_heap(0)
	}
}
