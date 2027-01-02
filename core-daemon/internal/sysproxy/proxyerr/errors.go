// Package proxyerr defines shared outcomes for the core and the macOS helper.
// It deliberately has no dependency on application profiles or the proxy engine.
package proxyerr

import "errors"

var (
	Changed    = errors.New("another proxy configuration is active")
	NotApplied = errors.New("system proxy did not take effect after wake")
	Deferred   = errors.New("system proxy recovery deferred while core state settles")
	Isolated   = errors.New("system proxy changes are disabled in an isolated desktop. Reopen HacBox without --data-dir to use the system proxy")
)
