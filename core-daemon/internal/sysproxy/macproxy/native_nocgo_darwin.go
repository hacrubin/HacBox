//go:build darwin && !cgo

package macproxy

import "errors"

// A cross-compiled, pure-Go core can still serve the mixed inbound. Never
// report successful system integration when the native backend isn't linked.
var errNoSystemConfiguration = errors.New("macOS system proxy requires a CGO-enabled HacBox core")

func macReadServices() (map[string]macNetworkService, error) {
	return nil, errNoSystemConfiguration
}
func macReadEffective() (macProxyConfig, error)       { return nil, errNoSystemConfiguration }
func macApplyChanges(map[string]macProxyChange) error { return errNoSystemConfiguration }
