package libcore

import (
	"context"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"sync"
	"time"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
)

const tailscaleEndpointTag = "tailscale"

type tailscalePeerSnapshot struct {
	StableID       string   `json:"stableId"`
	HostName       string   `json:"hostName"`
	DNSName        string   `json:"dnsName"`
	OS             string   `json:"os,omitempty"`
	TailscaleIPs   []string `json:"tailscaleIps"`
	Online         bool     `json:"online"`
	ExitNode       bool     `json:"exitNode"`
	ExitNodeOption bool     `json:"exitNodeOption"`
	Expired        bool     `json:"expired"`
	Active         bool     `json:"active"`
	RxBytes        int64    `json:"rxBytes,omitempty"`
	TxBytes        int64    `json:"txBytes,omitempty"`
	LastSeen       int64    `json:"lastSeen,omitempty"`
	KeyExpiry      int64    `json:"keyExpiry,omitempty"`
}

type tailscaleStatusSnapshot struct {
	Running        bool                    `json:"running"`
	EndpointActive bool                    `json:"endpointActive"`
	BackendState   string                  `json:"backendState"`
	AuthURL        string                  `json:"authUrl,omitempty"`
	NetworkName    string                  `json:"networkName,omitempty"`
	MagicDNSSuffix string                  `json:"magicDnsSuffix,omitempty"`
	KeyAuth        bool                    `json:"keyAuth,omitempty"`
	Self           *tailscalePeerSnapshot  `json:"self,omitempty"`
	ExitNode       *tailscalePeerSnapshot  `json:"exitNode,omitempty"`
	Peers          []tailscalePeerSnapshot `json:"peers"`
	Error          string                  `json:"error,omitempty"`
}

type tailscalePingSnapshot struct {
	LatencyMs      float64 `json:"latencyMs"`
	IsDirect       bool    `json:"isDirect"`
	Endpoint       string  `json:"endpoint,omitempty"`
	PeerRelay      string  `json:"peerRelay,omitempty"`
	DERPRegionID   int32   `json:"derpRegionId,omitempty"`
	DERPRegionCode string  `json:"derpRegionCode,omitempty"`
	Error          string  `json:"error,omitempty"`
}

var (
	tsMu     sync.Mutex
	tsGen    uint64
	tsActive bool
	tsStatus *tailscaleStatusSnapshot
)

func resetTailscaleWatcher() {
	tsMu.Lock()
	tsGen++
	tsActive = false
	tsStatus = nil
	tsMu.Unlock()
}

func findLibcoreTailscaleEndpoint(instance *box.Box) (adapter.TailscaleEndpoint, bool) {
	if instance == nil || instance.Endpoint() == nil {
		return nil, false
	}
	if ep, ok := instance.Endpoint().Get(tailscaleEndpointTag); ok {
		if tsEp, ok := ep.(adapter.TailscaleEndpoint); ok {
			return tsEp, true
		}
	}
	for _, ep := range instance.Endpoint().Endpoints() {
		if tsEp, ok := ep.(adapter.TailscaleEndpoint); ok {
			return tsEp, true
		}
	}
	return nil, false
}

func startTailscaleWatcher(instance *box.Box, ctx context.Context) {
	tsMu.Lock()
	tsGen++
	gen := tsGen
	tsActive = false
	tsStatus = nil
	tsEp, ok := findLibcoreTailscaleEndpoint(instance)
	if !ok {
		tsMu.Unlock()
		return
	}
	tsActive = true
	tsStatus = &tailscaleStatusSnapshot{
		Running:        true,
		EndpointActive: true,
		BackendState:   "Starting",
		Peers:          []tailscalePeerSnapshot{},
	}
	tsMu.Unlock()

	go func() {
		err := tsEp.SubscribeTailscaleStatus(ctx, func(st *adapter.TailscaleEndpointStatus) {
			snap := convertLibcoreTailscaleStatus(st)
			tsMu.Lock()
			if tsGen == gen {
				tsStatus = &snap
			}
			tsMu.Unlock()
		})
		if err != nil && ctx.Err() == nil {
			tsMu.Lock()
			if tsGen == gen {
				cur := tailscaleStatusSnapshot{
					Running:        true,
					EndpointActive: true,
					Peers:          []tailscalePeerSnapshot{},
				}
				if tsStatus != nil {
					cur = *tsStatus
				}
				cur.Error = err.Error()
				tsStatus = &cur
			}
			tsMu.Unlock()
		}
	}()
}

func activeLibcoreTailscaleEndpoint() (adapter.TailscaleEndpoint, error) {
	instanceMu.RLock()
	instance := mainBox
	instanceMu.RUnlock()
	if instance == nil {
		return nil, fmt.Errorf("core is not running")
	}
	tsEp, ok := findLibcoreTailscaleEndpoint(instance)
	if !ok {
		return nil, fmt.Errorf("Tailscale endpoint is not enabled")
	}
	return tsEp, nil
}

// GetTailscaleStatusJson returns the latest Tailscale status snapshot as JSON.
func GetTailscaleStatusJson() string {
	running := coreRunning.Load()
	tsMu.Lock()
	var snap tailscaleStatusSnapshot
	switch {
	case !running:
		snap = tailscaleStatusSnapshot{
			Running:        false,
			EndpointActive: false,
			Peers:          []tailscalePeerSnapshot{},
		}
	case !tsActive:
		snap = tailscaleStatusSnapshot{
			Running:        true,
			EndpointActive: false,
			Peers:          []tailscalePeerSnapshot{},
		}
	case tsStatus != nil:
		snap = *tsStatus
	default:
		snap = tailscaleStatusSnapshot{
			Running:        true,
			EndpointActive: true,
			BackendState:   "Starting",
			Peers:          []tailscalePeerSnapshot{},
		}
	}
	tsMu.Unlock()
	raw, err := json.Marshal(snap)
	if err != nil {
		return `{"running":false,"endpointActive":false,"peers":[]}`
	}
	return string(raw)
}

// SetTailscaleExitNode switches the active Tailscale exit node at runtime (empty clears it).
func SetTailscaleExitNode(stableID string) error {
	tsEp, err := activeLibcoreTailscaleEndpoint()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return tsEp.SetTailscaleExitNode(ctx, strings.TrimSpace(stableID))
}

// LogoutTailscale signs out of the current Tailscale tailnet and requests a fresh login URL.
func LogoutTailscale() error {
	tsEp, err := activeLibcoreTailscaleEndpoint()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return tsEp.Logout(ctx)
}

// PingTailscalePeerJson runs a single disco ping against a Tailscale peer IP and returns JSON.
func PingTailscalePeerJson(peerIP string, timeoutMs int32) (string, error) {
	tsEp, err := activeLibcoreTailscaleEndpoint()
	if err != nil {
		return "", err
	}
	peerIP = strings.TrimSpace(peerIP)
	if peerIP == "" {
		return "", fmt.Errorf("peer IP is empty")
	}
	timeout := time.Duration(timeoutMs) * time.Millisecond
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 8 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()

	resultCh := make(chan tailscalePingSnapshot, 1)
	errCh := make(chan error, 1)
	go func() {
		pingErr := tsEp.StartTailscalePing(ctx, peerIP, func(r *adapter.TailscalePingResult) {
			if r == nil {
				return
			}
			select {
			case resultCh <- tailscalePingSnapshot{
				LatencyMs:      r.LatencyMs,
				IsDirect:       r.IsDirect,
				Endpoint:       r.Endpoint,
				PeerRelay:      r.PeerRelay,
				DERPRegionID:   r.DERPRegionID,
				DERPRegionCode: r.DERPRegionCode,
				Error:          r.Error,
			}:
				cancel()
			default:
			}
		})
		errCh <- pingErr
	}()

	var res tailscalePingSnapshot
	select {
	case res = <-resultCh:
		<-errCh
	case pingErr := <-errCh:
		select {
		case res = <-resultCh:
		default:
			if pingErr != nil {
				return "", pingErr
			}
			return "", fmt.Errorf("ping ended without result")
		}
	case <-ctx.Done():
		<-errCh
		select {
		case res = <-resultCh:
		default:
			return "", fmt.Errorf("ping timed out")
		}
	}
	raw, err := json.Marshal(res)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

func convertLibcoreTailscaleStatus(st *adapter.TailscaleEndpointStatus) tailscaleStatusSnapshot {
	if st == nil {
		return tailscaleStatusSnapshot{
			Running:        true,
			EndpointActive: true,
			Peers:          []tailscalePeerSnapshot{},
		}
	}
	out := tailscaleStatusSnapshot{
		Running:        true,
		EndpointActive: true,
		BackendState:   st.BackendState,
		AuthURL:        st.AuthURL,
		NetworkName:    st.NetworkName,
		MagicDNSSuffix: st.MagicDNSSuffix,
		KeyAuth:        st.KeyAuth,
		Peers:          []tailscalePeerSnapshot{},
	}
	if st.Self != nil {
		self := convertLibcoreTailscalePeer(st.Self)
		out.Self = &self
	}
	if st.ExitNode != nil {
		exit := convertLibcoreTailscalePeer(st.ExitNode)
		out.ExitNode = &exit
	}
	for _, grp := range st.UserGroups {
		if grp == nil {
			continue
		}
		for _, peer := range grp.Peers {
			if peer == nil {
				continue
			}
			out.Peers = append(out.Peers, convertLibcoreTailscalePeer(peer))
		}
	}
	sort.SliceStable(out.Peers, func(i, j int) bool {
		if out.Peers[i].Online != out.Peers[j].Online {
			return out.Peers[i].Online
		}
		ni := strings.ToLower(libcorePeerSortName(out.Peers[i]))
		nj := strings.ToLower(libcorePeerSortName(out.Peers[j]))
		if ni != nj {
			return ni < nj
		}
		return out.Peers[i].StableID < out.Peers[j].StableID
	})
	return out
}

func libcorePeerSortName(p tailscalePeerSnapshot) string {
	if s := strings.TrimSpace(p.HostName); s != "" {
		return s
	}
	return strings.TrimSuffix(strings.TrimSpace(p.DNSName), ".")
}

func convertLibcoreTailscalePeer(p *adapter.TailscalePeer) tailscalePeerSnapshot {
	ips := make([]string, len(p.TailscaleIPs))
	copy(ips, p.TailscaleIPs)
	return tailscalePeerSnapshot{
		StableID:       p.StableID,
		HostName:       p.HostName,
		DNSName:        strings.TrimSuffix(p.DNSName, "."),
		OS:             p.OS,
		TailscaleIPs:   ips,
		Online:         p.Online,
		ExitNode:       p.ExitNode,
		ExitNodeOption: p.ExitNodeOption,
		Expired:        p.Expired,
		Active:         p.Active,
		RxBytes:        p.RxBytes,
		TxBytes:        p.TxBytes,
		LastSeen:       p.LastSeen,
		KeyExpiry:      p.KeyExpiry,
	}
}
