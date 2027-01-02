// Package protocol is the entire privileged API. No profile, path, environment,
// interface name, command, gateway, or DNS server is supplied by the caller.
package protocol

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"

	"go4.org/netipx"
)

const (
	// v1 authorized TUN only. A proxy-capable service requires a new approval.
	Version       = 2
	Ping          = 1
	Prepare       = 2
	Activate      = 3
	Release       = 4
	Check         = 5
	EnableProxy   = 6
	RefreshProxy  = 7
	MaxPayload    = 32 * 1024
	MaxExclusions = 512
	MaxRoutes     = 4096
	IPv4          = "172.19.0.1/30"
	IPv6          = "fdfe:dcba:9877::1/126"
)

type Config struct {
	MTU     uint32
	IPv6    bool
	Strict  bool
	Exclude []netip.Prefix
}

func decodeRequest(raw []byte, dest any) error {
	if len(raw) == 0 || len(raw) > MaxPayload {
		return errors.New("invalid network request size")
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	if err := d.Decode(dest); err != nil {
		return errors.New("invalid network request")
	}
	if d.Decode(new(any)) != io.EOF {
		return errors.New("trailing network request data")
	}
	return nil
}

func Decode(raw []byte) (Config, error) {
	var c Config
	if err := decodeRequest(raw, &c); err != nil {
		return Config{}, err
	}
	return c, c.Validate()
}

func (c Config) Validate() error {
	if c.MTU < 1280 || c.MTU > 9000 || len(c.Exclude) > MaxExclusions {
		return errors.New("invalid TUN MTU or too many exclusions")
	}
	for _, p := range c.Exclude {
		if !p.IsValid() || p.Bits() == 0 || p.Addr().Is4In6() || p != p.Masked() ||
			(p.Addr().Is6() && !c.IPv6) {
			return fmt.Errorf("invalid TUN exclusion: %s", p)
		}
		if p.Overlaps(netip.MustParsePrefix(IPv4)) || p.Overlaps(netip.MustParsePrefix(IPv6)) {
			return fmt.Errorf("TUN exclusion overlaps the tunnel DNS network: %s", p)
		}
	}
	return nil
}

// Match sing-tun's Darwin split routes while preserving the physical default
// route for outgoing connections and recovery probes. A local network may be
// subtracted, but can never be supplied as a gateway or destination device.
func (c Config) Routes() ([]netip.Prefix, error) {
	if err := c.Validate(); err != nil {
		return nil, err
	}
	var b netipx.IPSetBuilder
	b.AddRange(netipx.IPRangeFrom(netip.MustParseAddr("1.0.0.0"), netip.MustParseAddr("255.255.255.255")))
	if c.IPv6 {
		b.AddRange(netipx.IPRangeFrom(netip.MustParseAddr("100::"), netip.MustParseAddr("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")))
	}
	for _, p := range c.Exclude {
		b.RemovePrefix(p)
	}
	set, err := b.IPSet()
	if err != nil {
		return nil, err
	}
	routes := set.Prefixes()
	if len(routes) == 0 || len(routes) > MaxRoutes {
		return nil, errors.New("TUN route count out of range")
	}
	return routes, nil
}
