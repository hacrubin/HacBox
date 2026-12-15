// Run the desktop or Android build with HacBox's Clash API display names.
// sing-box has no display-name registry. Keep the change local to proxyInfo
// in a private build tree, leaving go.mod and the Go module cache untouched.
package main

import (
	"bytes"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

const singBox = "github.com/sagernet/sing-box"

// Preserve the public types of transports (XHTTP, VLESS Encryption, Realm)
// and the upstream fallback for protocols that we do not register.
const displayNames = `	case "mieru":
		clashType = "Mieru"
	case "trusttunnel":
		clashType = "TrustTunnel"
	case "juicity":
		clashType = "Juicity"
	case "masque":
		clashType = "MASQUE"
	case "amneziawg":
		clashType = "AmneziaWG"
	case "fallback":
		clashType = "Fallback"
`

func extendProxyInfo(dir string) error {
	path := filepath.Join(dir, "experimental", "clashapi", "proxies.go")
	source, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	const anchor = "\tdefault:\n\t\tclashType = C.ProxyDisplayName(detour.Type())"
	source = bytes.ReplaceAll(source, []byte("\r\n"), []byte("\n"))
	if bytes.Count(source, []byte(anchor)) != 1 {
		return fmt.Errorf("sing-box proxyInfo changed: review the Clash API display names")
	}
	return os.WriteFile(path, bytes.Replace(source, []byte(anchor), []byte(displayNames+anchor), 1), 0644)
}

func build() error {
	wd, err := os.Getwd()
	if err != nil {
		return err
	}
	module := filepath.Base(wd)
	if len(os.Args) < 3 || (module != "core-daemon" && module != "libcore") {
		return fmt.Errorf("run with_clash_names.go from core-daemon or libcore with a build command")
	}
	lookup := exec.Command("go", "list", "-mod=readonly", "-f", "{{.Module.Dir}}", singBox+"/constant")
	lookup.Stderr = os.Stderr
	output, err := lookup.Output()
	if err != nil {
		return err
	}
	upstream := strings.TrimSpace(string(output))
	if !filepath.IsAbs(upstream) {
		return fmt.Errorf("cannot locate the pinned sing-box module")
	}

	tmp, err := os.MkdirTemp("", "hacbox-clash-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(tmp)
	// gomobile derives its own go.mod from the binding module. A local
	// replacement in the temporary copy works for both gomobile and go build.
	for name, src := range map[string]string{
		module:        wd,
		"core-shared": filepath.Join(wd, "..", "core-shared"),
		"sing-box":    upstream,
	} {
		if err := os.CopyFS(filepath.Join(tmp, name), os.DirFS(src)); err != nil {
			return err
		}
	}
	if err := extendProxyInfo(filepath.Join(tmp, "sing-box")); err != nil {
		return err
	}
	run := func(cmd *exec.Cmd) error {
		cmd.Dir = filepath.Join(tmp, module)
		cmd.Stdout, cmd.Stderr = os.Stdout, os.Stderr
		cmd.Env = append(cmd.Environ(), "GOWORK=off")
		if module == "core-daemon" {
			for _, name := range []string{"OS", "ARCH"} {
				if target := os.Getenv("HACBOX_TARGET_" + name); target != "" {
					cmd.Env = append(cmd.Env, "GO"+name+"="+target)
				}
			}
		}
		return cmd.Run()
	}
	if err := run(exec.Command("go", "mod", "edit", "-replace="+singBox+"=../sing-box")); err != nil {
		return err
	}
	return run(exec.Command(os.Args[1], os.Args[2:]...))
}

func main() {
	if err := build(); err != nil {
		fmt.Fprintln(os.Stderr, "HacBox Clash API build:", err)
		os.Exit(1)
	}
}
