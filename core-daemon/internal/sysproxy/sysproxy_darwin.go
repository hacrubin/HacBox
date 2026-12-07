//go:build darwin

package sysproxy

import (
	"fmt"
	"os/exec"
	"strconv"
	"strings"
	"sync"
)

var (
	mu               sync.Mutex
	active           bool
	configuredSvcs   []string
)

func listActiveNetworkServices() ([]string, error) {
	out, err := exec.Command("/usr/sbin/networksetup", "-listallnetworkservices").Output()
	if err != nil {
		return nil, err
	}
	var services []string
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
	portStr := strconv.Itoa(port)
	var applied []string
	var macBypass []string
	for _, b := range bypass {
		if b != "<local>" {
			macBypass = append(macBypass, b)
		}
	}
	for _, svc := range services {
		_ = exec.Command("/usr/sbin/networksetup", "-setwebproxy", svc, host, portStr).Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setsecurewebproxy", svc, host, portStr).Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setsocksfirewallproxy", svc, host, portStr).Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setwebproxystate", svc, "on").Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setsecurewebproxystate", svc, "on").Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setsocksfirewallproxystate", svc, "on").Run()
		if len(macBypass) > 0 {
			args := append([]string{"-setproxybypassdomains", svc}, macBypass...)
			_ = exec.Command("/usr/sbin/networksetup", args...).Run()
		}
		applied = append(applied, svc)
	}
	configuredSvcs = applied
	active = true
	return nil
}

func Disable(_ string) error {
	mu.Lock()
	defer mu.Unlock()

	services := configuredSvcs
	if len(services) == 0 {
		services, _ = listActiveNetworkServices()
	}
	for _, svc := range services {
		_ = exec.Command("/usr/sbin/networksetup", "-setwebproxystate", svc, "off").Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setsecurewebproxystate", svc, "off").Run()
		_ = exec.Command("/usr/sbin/networksetup", "-setsocksfirewallproxystate", svc, "off").Run()
	}
	configuredSvcs = nil
	active = false
	return nil
}

func IsActive() bool {
	mu.Lock()
	defer mu.Unlock()
	return active
}
