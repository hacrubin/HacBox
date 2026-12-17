//go:build darwin

package sysproxy

import (
	"errors"
	"fmt"
	"os/exec"
	"strconv"
	"strings"
	"sync"
)

var (
	proxyKinds = []string{"webproxy", "securewebproxy", "socksfirewallproxy"}
	mu         sync.Mutex
	active     bool
	configured []proxySetting
)

func listActiveNetworkServices() ([]string, error) {
	out, err := exec.Command("/usr/sbin/networksetup", "-listallnetworkservices").CombinedOutput()
	if err != nil {
		return nil, fmt.Errorf("%w: %s", err, strings.TrimSpace(string(out)))
	}
	var services []string
	if strings.Contains(string(out), "** Error") {
		return nil, errors.New(strings.TrimSpace(string(out)))
	}
	for _, line := range strings.Split(string(out), "\n") {
		s := strings.TrimSpace(line)
		if s == "" || strings.HasPrefix(s, "*") || strings.HasPrefix(strings.ToLower(s), "an asterisk") {
			continue
		}
		services = append(services, s)
	}
	return services, nil
}

func Enable(host string, port int, bypass []string, _ string) error {
	mu.Lock()
	defer mu.Unlock()

	if host == "" {
		host = "127.0.0.1"
	}
	if len(bypass) == 0 {
		bypass = DefaultBypassDomains
	}
	services, err := listActiveNetworkServices()
	if err != nil {
		return fmt.Errorf("list macOS network services: %w", err)
	}
	if len(services) == 0 {
		return errors.New("no active macOS network services")
	}
	var domains []string
	for _, b := range bypass {
		if b != "<local>" {
			domains = append(domains, b)
		}
	}
	for _, svc := range services {
		for _, kind := range proxyKinds {
			if err := networkSetup("-set"+kind, svc, host, strconv.Itoa(port)); err != nil {
				return errors.Join(err, disableLocked())
			}
			recordConfigured(proxySetting{svc, kind})
			if err := networkSetup("-set"+kind+"state", svc, "on"); err != nil {
				return errors.Join(err, disableLocked())
			}
		}
		if len(domains) > 0 {
			if err := networkSetup("-setproxybypassdomains", svc, domains...); err != nil {
				return errors.Join(err, disableLocked())
			}
		}
	}
	active = true
	return nil
}

type proxySetting struct {
	service string
	kind    string
}

func recordConfigured(target proxySetting) {
	for _, existing := range configured {
		if existing == target {
			return
		}
	}
	configured = append(configured, target)
}

func networkSetup(action, service string, values ...string) error {
	args := append([]string{action, service}, values...)
	out, err := exec.Command("/usr/sbin/networksetup", args...).CombinedOutput()
	message := strings.TrimSpace(string(out))
	if err != nil {
		return fmt.Errorf("networksetup %s %q: %w %s", action, service, err, message)
	}
	if strings.Contains(message, "** Error") {
		return fmt.Errorf("networksetup %s %q: %s", action, service, message)
	}
	return nil
}

// --clear-sysproxy runs in a fresh process with no in-memory ownership list.
func Clear(_ string) error {
	mu.Lock()
	defer mu.Unlock()
	services, err := listActiveNetworkServices()
	if err != nil {
		return err
	}
	for _, svc := range services {
		for _, kind := range proxyKinds {
			recordConfigured(proxySetting{svc, kind})
		}
	}
	return disableLocked()
}

func Disable(_ string) error {
	mu.Lock()
	defer mu.Unlock()
	return disableLocked()
}

// Keep failed operations for the next cleanup attempt.
func disableLocked() error {
	var failed []proxySetting
	var errs []error
	for _, setting := range configured {
		if err := networkSetup("-set"+setting.kind+"state", setting.service, "off"); err != nil {
			failed = append(failed, setting)
			errs = append(errs, err)
		}
	}
	configured = failed
	active = false
	return errors.Join(errs...)
}

func IsActive() bool {
	mu.Lock()
	defer mu.Unlock()
	return active
}
