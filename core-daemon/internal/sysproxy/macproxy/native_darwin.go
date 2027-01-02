//go:build darwin && cgo

package macproxy

/*
#cgo LDFLAGS: -framework Foundation -framework SystemConfiguration -framework Security
#include <stdlib.h>

char *hacbox_read_proxies(int effective);
int hacbox_set_proxies(const char *changes);
*/
import "C"

import (
	"encoding/json"
	"errors"
	"fmt"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
)

func macReadProxyJSON(effective C.int, out any) error {
	data := C.hacbox_read_proxies(effective)
	if data == nil {
		return errors.New("cannot read macOS proxy settings")
	}
	defer C.free(unsafe.Pointer(data))
	return json.Unmarshal([]byte(C.GoString(data)), out)
}

func macReadServices() (map[string]macNetworkService, error) {
	var services map[string]macNetworkService
	err := macReadProxyJSON(0, &services)
	return services, err
}

func macReadEffective() (macProxyConfig, error) {
	var cfg macProxyConfig
	err := macReadProxyJSON(1, &cfg)
	return cfg, err
}

func macApplyChanges(changes map[string]macProxyChange) error {
	raw, err := json.Marshal(changes)
	if err != nil {
		return err
	}
	data := C.CString(string(raw))
	defer C.free(unsafe.Pointer(data))
	switch status := C.hacbox_set_proxies(data); status {
	case 0:
		return nil
	case 1:
		return proxyerr.Changed
	default:
		return fmt.Errorf("macOS could not apply proxy settings (SystemConfiguration status %d)", status)
	}
}
