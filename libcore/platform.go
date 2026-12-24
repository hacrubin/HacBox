package libcore

import (
	"context"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/common/x/list"
)

var _ adapter.PlatformInterface = (*platformBridge)(nil)

type platformBridge struct {
	android        AndroidPlatform
	tunFd          int32
	isPrimary      bool
	networkManager adapter.NetworkManager
	myTunName      string
	myTunAddress   []netip.Addr
}

func newPlatformBridge(android AndroidPlatform, tunFd int32) *platformBridge {
	return &platformBridge{
		android: android,
		tunFd:   tunFd,
	}
}

func newPrimaryPlatformBridge(android AndroidPlatform, tunFd int32) *platformBridge {
	return &platformBridge{
		android:   android,
		tunFd:     tunFd,
		isPrimary: true,
	}
}

func (p *platformBridge) Initialize(networkManager adapter.NetworkManager) error {
	p.networkManager = networkManager
	if networkManager != nil {
		if updater, ok := networkManager.InterfaceFinder().(interfaceListUpdater); ok {
			defaultIfaceMu.Lock()
			if p.isPrimary {
				activeInterfaceFinder = updater
			}
			snapshot := cloneDefaultInterfaceListLocked()
			defaultIfaceMu.Unlock()
			if len(snapshot) > 0 {
				updater.UpdateInterfaces(snapshot)
			}
		}
	}
	return nil
}

func (p *platformBridge) UsePlatformAutoDetectInterfaceControl() bool {
	// Always handle AutoDetectInterfaceControl on Android so sing-box never falls back to
	// BindToInterface(defaultInterface == nil) -> tun.ErrNoRoute when VPN is off.
	return true
}

func (p *platformBridge) AutoDetectInterfaceControl(fd int) error {
	if p.android == nil {
		// VPN is stopped: let Android's default network route sockets directly.
		return nil
	}
	if !p.android.ProtectFd(int32(fd)) {
		return E.New("android VpnService.protect failed for fd ", fd)
	}
	return nil
}

func (p *platformBridge) UsePlatformInterface() bool {
	return p.tunFd >= 0
}

func (p *platformBridge) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	if p.tunFd < 0 {
		return nil, E.New("tun file descriptor not provided")
	}
	name, err := getTunnelName(p.tunFd)
	if err != nil {
		name = "tun0"
	}
	dupFd, err := dupFd(int(p.tunFd))
	if err != nil {
		return nil, E.Cause(err, "dup tun fd")
	}

	options.Name = name
	options.FileDescriptor = dupFd
	if options.InterfaceMonitor != nil {
		options.InterfaceMonitor.RegisterMyInterface(name)
	}

	addrs := make([]netip.Addr, 0, len(options.Inet4Address)+len(options.Inet6Address))
	for _, prefix := range options.Inet4Address {
		addrs = append(addrs, prefix.Addr())
	}
	for _, prefix := range options.Inet6Address {
		addrs = append(addrs, prefix.Addr())
	}
	p.myTunName = name
	p.myTunAddress = addrs

	return tun.New(*options)
}

func (p *platformBridge) ProcessPlatformOptions(options option.TunPlatformOptions) error {
	return nil
}

func (p *platformBridge) UsePlatformDefaultInterfaceMonitor() bool {
	return true
}

func (p *platformBridge) CreateDefaultInterfaceMonitor(l logger.Logger) tun.DefaultInterfaceMonitor {
	return newAndroidInterfaceMonitor()
}

func (p *platformBridge) UsePlatformNetworkInterfaces() bool {
	return false
}

func (p *platformBridge) NetworkInterfaces() ([]adapter.NetworkInterface, error) {
	return nil, nil
}

func (p *platformBridge) UnderNetworkExtension() bool {
	return false
}

func (p *platformBridge) NetworkExtensionIncludeAllNetworks() bool {
	return false
}

func (p *platformBridge) ClearDNSCache() {}

func (p *platformBridge) RequestPermissionForWIFIState() error {
	return nil
}

func (p *platformBridge) ReadWIFIState(ctx context.Context) adapter.WIFIState {
	return adapter.WIFIState{}
}

func (p *platformBridge) UsePlatformConnectionOwnerFinder() bool {
	return p.android != nil
}

func (p *platformBridge) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	if p.android == nil || request == nil {
		return nil, os.ErrInvalid
	}
	// When no enabled routing rule inspects package_name, skip per-connection JNI + system_server
	// Binder IPC during routing. Returning UserId=-1 with nil error avoids sing-box error logs,
	// while active Connections UI still resolves package owners lazily on demand in tracker.go.
	if !eagerConnOwnerLookup.Load() {
		return &adapter.ConnectionOwner{UserId: -1}, nil
	}
	uid := p.android.FindConnectionOwner(
		request.IpProtocol,
		request.SourceAddress,
		request.SourcePort,
		request.DestinationAddress,
		request.DestinationPort,
	)
	if uid < 0 {
		return nil, E.New("connection owner not found")
	}
	pkg := p.android.PackageNameByUid(uid)
	owner := &adapter.ConnectionOwner{
		UserId: uid,
	}
	if pkg != "" {
		owner.AndroidPackageNames = []string{pkg}
		owner.ProcessPath = pkg
	}
	return owner, nil
}

func (p *platformBridge) UsePlatformWIFIMonitor() bool {
	return false
}

func (p *platformBridge) UsePlatformNotification() bool {
	return false
}

func (p *platformBridge) SendNotification(notification *adapter.Notification) error {
	return nil
}

func (p *platformBridge) CancelNotification(identifier string, typeID int32) error {
	return nil
}

func (p *platformBridge) MyInterfaceAddress() []netip.Addr {
	return p.myTunAddress
}

func (p *platformBridge) UsePlatformNeighborResolver() bool {
	return false
}

func (p *platformBridge) StartNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return os.ErrInvalid
}

func (p *platformBridge) CloseNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return nil
}

func (p *platformBridge) UsePlatformShell() bool {
	return false
}

func (p *platformBridge) CheckPlatformShell() error {
	return nil
}

func (p *platformBridge) OpenShellSession(user *adapter.PlatformUser, command string, env []string, term string, rows int32, cols int32) (adapter.ShellSession, error) {
	return nil, os.ErrInvalid
}

func (p *platformBridge) LookupUser(username string) (*adapter.PlatformUser, error) {
	return nil, os.ErrInvalid
}

func (p *platformBridge) LookupSFTPServer() (string, error) {
	return "", os.ErrInvalid
}

func (p *platformBridge) ReadSystemSSHHostKey() ([]byte, error) {
	return nil, os.ErrInvalid
}

func (p *platformBridge) TailscaleHostname() string {
	return ""
}

func (p *platformBridge) UsePlatformBridge() bool {
	return false
}

func (p *platformBridge) CreateBridge(options adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, os.ErrInvalid
}

type interfaceListUpdater interface {
	UpdateInterfaces(interfaces []control.Interface)
}

var (
	defaultIfaceMu        sync.RWMutex
	defaultIfaceInfo      *control.Interface
	activeInterfaceFinder interfaceListUpdater
)

func parseInterfacePrefixes(prefixesCsv string) []netip.Prefix {
	if strings.TrimSpace(prefixesCsv) == "" {
		return nil
	}
	parts := strings.Split(prefixesCsv, ",")
	out := make([]netip.Prefix, 0, len(parts))
	for _, raw := range parts {
		tok := strings.TrimSpace(raw)
		if tok == "" {
			continue
		}
		var prefix netip.Prefix
		if p, err := netip.ParsePrefix(tok); err == nil {
			addr := p.Addr().Unmap()
			if addr != p.Addr() && p.Bits() >= 96 {
				prefix = netip.PrefixFrom(addr, p.Bits()-96)
			} else {
				prefix = p
			}
		} else if a, err := netip.ParseAddr(tok); err == nil {
			addr := a.Unmap()
			prefix = netip.PrefixFrom(addr, addr.BitLen())
		} else {
			continue
		}
		addr := prefix.Addr()
		if !addr.IsValid() || addr.IsLoopback() || addr.IsUnspecified() {
			continue
		}
		out = append(out, prefix)
	}
	return out
}

func cloneControlInterface(src *control.Interface) *control.Interface {
	if src == nil {
		return nil
	}
	cp := *src
	if len(src.Addresses) > 0 {
		cp.Addresses = append([]netip.Prefix(nil), src.Addresses...)
	}
	if len(src.HardwareAddr) > 0 {
		cp.HardwareAddr = append(net.HardwareAddr(nil), src.HardwareAddr...)
	}
	return &cp
}

func cloneDefaultInterfaceListLocked() []control.Interface {
	if defaultIfaceInfo == nil {
		return nil
	}
	return []control.Interface{*cloneControlInterface(defaultIfaceInfo)}
}

func clearActiveInterfaceFinder(networkManager adapter.NetworkManager) {
	if networkManager == nil {
		return
	}
	updater, ok := networkManager.InterfaceFinder().(interfaceListUpdater)
	if !ok {
		return
	}
	defaultIfaceMu.Lock()
	if activeInterfaceFinder == updater {
		activeInterfaceFinder = nil
	}
	defaultIfaceMu.Unlock()
}

func setAndroidDefaultInterface(name string, index int32) {
	setAndroidDefaultInterfaceDetails(name, index, 0, "")
}

func setAndroidDefaultInterfaceDetails(name string, index int32, mtu int32, prefixesCsv string) {
	name = strings.TrimSpace(name)
	defaultIfaceMu.Lock()
	if name != "" && index > 0 {
		if mtu <= 0 {
			mtu = 1500
		}
		defaultIfaceInfo = &control.Interface{
			Index:     int(index),
			MTU:       int(mtu),
			Name:      name,
			Flags:     net.FlagUp | net.FlagRunning | net.FlagMulticast,
			Addresses: parseInterfacePrefixes(prefixesCsv),
		}
	} else {
		defaultIfaceInfo = nil
	}
	updater := activeInterfaceFinder
	snapshot := cloneDefaultInterfaceListLocked()
	defaultIfaceMu.Unlock()

	if updater != nil {
		updater.UpdateInterfaces(snapshot)
	}
}

func getAndroidDefaultInterface() *control.Interface {
	defaultIfaceMu.RLock()
	cur := cloneControlInterface(defaultIfaceInfo)
	defaultIfaceMu.RUnlock()
	return cur
}

type androidInterfaceMonitor struct {
	mu           sync.Mutex
	myInterfaces []string
}

func newAndroidInterfaceMonitor() *androidInterfaceMonitor {
	return &androidInterfaceMonitor{}
}

func (m *androidInterfaceMonitor) Start() error { return nil }
func (m *androidInterfaceMonitor) Close() error { return nil }
func (m *androidInterfaceMonitor) DefaultInterface() *control.Interface {
	return getAndroidDefaultInterface()
}
func (m *androidInterfaceMonitor) OverrideAndroidVPN() bool { return false }
func (m *androidInterfaceMonitor) AndroidVPNEnabled() bool  { return true }
func (m *androidInterfaceMonitor) RegisterCallback(cb tun.DefaultInterfaceUpdateCallback) *list.Element[tun.DefaultInterfaceUpdateCallback] {
	return nil
}
func (m *androidInterfaceMonitor) UnregisterCallback(el *list.Element[tun.DefaultInterfaceUpdateCallback]) {
}
func (m *androidInterfaceMonitor) RegisterMyInterface(name string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.myInterfaces = append(m.myInterfaces, name)
}
func (m *androidInterfaceMonitor) MyInterfaces() []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	cp := make([]string, len(m.myInterfaces))
	copy(cp, m.myInterfaces)
	return cp
}
