//go:build cgo

package elevate

/*
#cgo CFLAGS: -fblocks
#cgo LDFLAGS: -framework CoreFoundation -framework IOKit -framework SystemConfiguration
#include <stdbool.h>
typedef struct hb_watch hb_watch;
hb_watch *hb_watch_create(bool session);
int hb_watch_next(hb_watch *);
void hb_watch_stop(hb_watch *);
void hb_watch_destroy(hb_watch *);
*/
import "C"

import (
	"errors"
	"runtime"
	"sync"
)

// CLI/stdio cores do not run AppKit. Each source lives on a private CFRunLoop
// so sleep and logout still work after handoff to the background listener.
type nativeWatch struct {
	ptr  *C.hb_watch
	done chan struct{}
	once sync.Once
}

func startNativeWatch(session bool, handle func(int)) (*nativeWatch, error) {
	started := make(chan *nativeWatch, 1)
	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		ptr := C.hb_watch_create(C.bool(session))
		if ptr == nil {
			started <- nil
			return
		}
		w := &nativeWatch{ptr: ptr, done: make(chan struct{})}
		started <- w
		defer close(w.done)
		defer C.hb_watch_destroy(ptr)
		for {
			event := int(C.hb_watch_next(ptr))
			if event < 0 {
				return
			}
			handle(event)
		}
	}()
	w := <-started
	if w == nil {
		return nil, errors.New("cannot subscribe to macOS system events")
	}
	return w, nil
}

func (w *nativeWatch) close() {
	if w == nil {
		return
	}
	w.once.Do(func() {
		C.hb_watch_stop(w.ptr)
		<-w.done
	})
}

type PowerNotifier struct{ watch *nativeWatch }

func StartPowerNotifier(onEvent func(string)) (*PowerNotifier, error) {
	if onEvent == nil {
		return nil, nil
	}
	w, err := startNativeWatch(false, func(event int) {
		switch event {
		case 1:
			onEvent("suspend")
		case 2:
			onEvent("resume")
		}
	})
	if err != nil {
		return nil, err
	}
	return &PowerNotifier{watch: w}, nil
}

func (n *PowerNotifier) Close() error {
	if n != nil {
		n.watch.close()
	}
	return nil
}

type SessionEndWatcher struct{ watch *nativeWatch }

func StartSessionEndWatcher(onEnd func()) (*SessionEndWatcher, error) {
	if onEnd == nil {
		return nil, nil
	}
	var once sync.Once
	w, err := startNativeWatch(true, func(event int) {
		if event == 3 {
			once.Do(onEnd)
		}
	})
	if err != nil {
		return nil, err
	}
	return &SessionEndWatcher{watch: w}, nil
}

func (w *SessionEndWatcher) Close() {
	if w != nil {
		w.watch.close()
	}
}
