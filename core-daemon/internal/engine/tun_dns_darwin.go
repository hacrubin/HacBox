package engine

import (
	"errors"
	"fmt"
	"sync"

	"github.com/ebitengine/purego"
	"github.com/sagernet/sing-box/option"
)

// Use the peer address that sing-tun reserves for DNS. Leave custom
// inbounds and explicit DNS overrides under the user's control.
func installTunDNS(inbounds []option.Inbound) (func(), error) {
	for _, inbound := range inbounds {
		t, ok := inbound.Options.(*option.TunInboundOptions)
		if !ok || inbound.Tag != "tun-in" || !t.AutoRoute || t.DNSMode == "disabled" || len(t.DNSAddress) > 0 {
			continue
		}
		for _, prefix := range t.Address {
			if peer := prefix.Addr().Next(); peer.Is4() && prefix.Contains(peer) {
				return publishResolver(peer.String())
			}
		}
	}
	return nil, nil
}

// The desktop core is built without cgo on both macOS architectures.
type systemConfiguration struct {
	stringCreate func(uintptr, string, uint32) uintptr
	dataCreate   func(uintptr, string, int) uintptr
	parsePlist   func(uintptr, uintptr, uintptr, uintptr, uintptr) uintptr
	release      func(uintptr)
	createStore  func(uintptr, uintptr, uintptr, uintptr) uintptr
	addTemporary func(uintptr, uintptr, uintptr) bool
}

var loadSystemConfiguration = sync.OnceValues(func() (*systemConfiguration, error) {
	cf, err := purego.Dlopen("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", purego.RTLD_NOW)
	if err != nil {
		return nil, err
	}
	sc, err := purego.Dlopen("/System/Library/Frameworks/SystemConfiguration.framework/SystemConfiguration", purego.RTLD_NOW)
	if err != nil {
		return nil, err
	}
	api := new(systemConfiguration)
	purego.RegisterLibFunc(&api.stringCreate, cf, "CFStringCreateWithCString")
	purego.RegisterLibFunc(&api.dataCreate, cf, "CFDataCreate")
	purego.RegisterLibFunc(&api.parsePlist, cf, "CFPropertyListCreateWithData")
	purego.RegisterLibFunc(&api.release, cf, "CFRelease")
	purego.RegisterLibFunc(&api.createStore, sc, "SCDynamicStoreCreate")
	purego.RegisterLibFunc(&api.addTemporary, sc, "SCDynamicStoreAddTemporaryValue")
	return api, nil
})

// An empty match domain supplies the default resolver without replacing
// Wi-Fi/Ethernet preferences. The session owns the key even on abnormal exit.
func publishResolver(peer string) (func(), error) {
	api, err := loadSystemConfiguration()
	if err != nil {
		return nil, err
	}
	const utf8 = 0x08000100
	key := api.stringCreate(0, "State:/Network/Service/HacBox/DNS", utf8)
	if key == 0 {
		return nil, errors.New("cannot allocate TUN DNS key")
	}
	defer api.release(key)
	plist := fmt.Sprintf(`<plist version="1.0"><dict>
		<key>ServerAddresses</key><array><string>%s</string></array>
		<key>SupplementalMatchDomains</key><array><string></string></array>
		<key>SearchOrder</key><integer>100000</integer>
	</dict></plist>`, peer)
	data := api.dataCreate(0, plist, len(plist))
	if data == 0 {
		return nil, errors.New("cannot allocate TUN DNS plist")
	}
	defer api.release(data)
	resolver := api.parsePlist(0, data, 0, 0, 0)
	if resolver == 0 {
		return nil, errors.New("invalid TUN resolver properties")
	}
	defer api.release(resolver)
	store := api.createStore(0, key, 0, 0)
	if store == 0 {
		return nil, errors.New("cannot open SystemConfiguration session")
	}
	if !api.addTemporary(store, key, resolver) {
		api.release(store)
		return nil, errors.New("cannot register temporary TUN resolver")
	}
	var releaseOnce sync.Once
	return func() {
		releaseOnce.Do(func() { api.release(store) })
	}, nil
}
