// Run the desktop or Android build with HacBox's Clash API display names.
// sing-box has no display-name registry. Adapt only the HTTP handlers
// in a private build tree, leaving go.mod and the Go module cache untouched.
package main

import (
	"fmt"
	"go/format"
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

type edit struct {
	before, after string
	count         int
}

// Keep aliases at the HTTP boundary. The core, selector cache and history
// continue to use stable tags, including when clients send an old raw tag.
func patchClashFile(dir, file string, edits ...edit) error {
	path := filepath.Join(dir, "experimental", "clashapi", file)
	source, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	text := strings.ReplaceAll(string(source), "\r\n", "\n")
	for _, e := range edits {
		if strings.Contains(e.after, "controller.") {
			edits = append(edits, edit{"import (", "import (\n\t\"github.com/hacrubin/hacbox/core-shared/controller\"", 1})
			break
		}
	}
	for _, e := range edits {
		if strings.Count(text, e.before) != e.count {
			return fmt.Errorf("sing-box %s changed: review Clash API adapter at %q", file, e.before)
		}
		text = strings.ReplaceAll(text, e.before, e.after)
	}
	formatted, err := format.Source([]byte(text))
	if err != nil {
		return fmt.Errorf("format %s: %w", file, err)
	}
	return os.WriteFile(path, formatted, 0644)
}

func extendProxyInfo(dir string) error {
	const anchor = "\tdefault:\n\t\tclashType = C.ProxyDisplayName(detour.Type())"
	if err := patchClashFile(dir, "proxies.go",
		edit{anchor, displayNames + anchor, 1},
		edit{`info.Put("name", detour.Tag())`, `info.Put("name", controller.DisplayName(server.ctx, detour.Tag()))`, 1},
		edit{`info.Put("now", now)`, `info.Put("now", controller.DisplayName(server.ctx, now))`, 1},
		edit{`info.Put("all", group.All())`, `info.Put("all", controller.DisplayNames(server.ctx, group.All()))`, 1},
		edit{`proxyMap.Put(tag, proxyInfo`, `proxyMap.Put(controller.DisplayName(server.ctx, tag), proxyInfo`, 1},
		edit{`"all":     allProxies`, `"all": controller.DisplayNames(server.ctx, allProxies)`, 1},
		edit{`"now":     defaultTag`, `"now": controller.DisplayName(server.ctx, defaultTag)`, 1},
		edit{`"udp":     true`, `"udp": common.Contains(server.outbound.Default().Network(), N.NetworkUDP)`, 1},
		edit{`server.outbound.Outbound(name)`, `server.outbound.Outbound(controller.OutboundTag(server.ctx, name))`, 1},
		edit{`r.Put("/", updateProxy)`, `r.Put("/", server.updateProxy)`, 1},
		edit{`func updateProxy(`, `func (server *Server) updateProxy(`, 1},
		edit{`selector.SelectOutbound(req.Name)`, `selector.SelectOutbound(controller.OutboundTag(server.ctx, req.Name))`, 1},
	); err != nil {
		return err
	}
	if err := patchClashFile(dir, "api_meta_group.go",
		edit{`render.JSON(w, r, result)`, `render.JSON(w, r, controller.DisplayDelays(server.ctx, result))`, 1},
	); err != nil {
		return err
	}
	if err := patchClashFile(dir, "server.go",
		edit{`ruleRouter(s.router)`, `ruleRouter(s)`, 1},
	); err != nil {
		return err
	}
	if err := patchClashFile(dir, "rules.go",
		edit{`"github.com/sagernet/sing-box/adapter"`, "", 1},
		edit{`router adapter.Router`, `server *Server`, 2},
		edit{`getRules(router)`, `getRules(server)`, 1},
		edit{`router.Rules()`, `server.router.Rules()`, 1},
		edit{`rule.Action().String()`, `controller.DisplayRuleAction(server.ctx, rule.Action().String())`, 1},
	); err != nil {
		return err
	}
	return patchClashFile(dir, "connections.go",
		edit{`func connectionsSnapshot(trafficManager`, `func connectionsSnapshot(ctx context.Context, trafficManager`, 1},
		edit{`connectionsSnapshot(trafficManager)`, `connectionsSnapshot(ctx, trafficManager)`, 2},
		edit{`return connectionObject(*metadata)`, `item := connectionObject(*metadata)
			item.Chain = controller.DisplayNames(ctx, item.Chain)
			return item`, 1},
	)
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
