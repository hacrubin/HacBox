//go:build !darwin

package engine

import "github.com/sagernet/sing-box/option"

func installTunDNS(_ []option.Inbound) (func(), error) {
	return nil, nil
}
