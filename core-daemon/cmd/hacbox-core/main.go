package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/elevate"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/rpc"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

func nativePowerSource() string {
	if runtime.GOOS == "windows" {
		return "windows-powernotify"
	}
	if runtime.GOOS == "linux" {
		return "systemd-logind"
	}
	if runtime.GOOS == "darwin" {
		return "macos-iokit"
	}
	return "os-powernotify"
}

func watchNativePower(srv *rpc.Server) *elevate.PowerNotifier {
	source := nativePowerSource()
	sub, err := elevate.StartPowerNotifier(func(ev string) {
		srv.HandlePowerEvent(ev, source)
	})
	if err != nil {
		srv.LogDiagnostic(3, fmt.Sprintf("[power] native suspend/resume notification unavailable (%s): %v", source, err))
		return nil
	}
	if sub != nil {
		srv.LogDiagnostic(4, fmt.Sprintf("[power] registered native suspend/resume notification (%s)", source))
	}
	return sub
}

func closeNativePower(srv *rpc.Server, sub *elevate.PowerNotifier) {
	if sub != nil {
		if err := sub.Close(); err != nil {
			srv.LogDiagnostic(3, fmt.Sprintf("[power] unregister native suspend/resume notification failed: %v", err))
		}
	}
}

func baseConfigDataDir() string {
	cfgDir, err := os.UserConfigDir()
	if err != nil || cfgDir == "" {
		home, _ := os.UserHomeDir()
		return filepath.Join(home, ".hacbox")
	}
	return filepath.Join(cfgDir, "HacBox")
}

func defaultDataDir() string {
	base := baseConfigDataDir()
	// Honor optional custom data directory bootstrap pointer (`data-dir.json`) when no explicit
	// `--data-dir` CLI flag was supplied.
	raw, err := os.ReadFile(filepath.Join(base, "data-dir.json"))
	if err == nil {
		raw = []byte(strings.TrimPrefix(string(raw), "\uFEFF"))
		var ptr struct {
			DataDir string `json:"dataDir"`
		}
		if json.Unmarshal(raw, &ptr) == nil {
			custom := strings.TrimSpace(ptr.DataDir)
			if custom != "" && filepath.IsAbs(custom) {
				if err := os.MkdirAll(custom, 0o755); err == nil {
					return filepath.Clean(custom)
				}
			}
		}
	}
	return base
}

func defaultRulesetDir() string {
	exe, err := os.Executable()
	if err != nil {
		return ""
	}
	dir := filepath.Dir(exe)
	candidates := []string{
		filepath.Join(dir, "rulesets"),
		filepath.Join(dir, "..", "rulesets"),
		filepath.Join(dir, "..", "Resources", "rulesets"),
	}
	for _, c := range candidates {
		if st, err := os.Stat(c); err == nil && st.IsDir() {
			return c
		}
	}
	return ""
}

func main() {
	var (
		exitIfNotStarted = flag.Bool("exit-if-not-started", false, "Exit an unclaimed CLI bootstrap if startup fails")
		headless         = flag.Bool("headless", false, "Run the local core without a desktop session")
		stdioMode        = flag.Bool("stdio", false, "Run JSON-RPC 2.0 server over stdin/stdout")
		serviceMode      = flag.Bool("service", false, "Run as Windows Service (or standalone local TCP daemon)")
		requestService   = flag.Bool("request-install-service", false, "Request Linux service installation from the desktop session")
		requestRemoval   = flag.Bool("request-uninstall-service", false, "Request Linux service removal from the desktop session")
		installService   = flag.Bool("install-service", false, "Install and start HacBoxCoreService (requires elevation)")
		uninstallService = flag.Bool("uninstall-service", false, "Stop and uninstall HacBoxCoreService")
		applyUpdate      = flag.String("apply-update", "", "Apply Windows desktop update plan JSON natively (no PowerShell)")
		applyUpdatePriv  = flag.String("apply-update-privileged", "", "Execute privileged Windows update mirror/service restart step")
		extractZip       = flag.String("extract-zip", "", "Extract a ZIP archive natively into --extract-dest")
		extractDest      = flag.String("extract-dest", "", "Destination directory for --extract-zip")
		syncSysProxy     = flag.String("sync-sysproxy", "", "Check or restore a local proxy (host:port) in the current Windows session")
		checkSysProxy    = flag.String("check-sysproxy", "", "Read-only check whether OS system proxy matches local target (host:port) and exit")
		setSysProxy      = flag.String("set-sysproxy", "", "Enable OS system proxy (host:port) in current user session and exit")
		sysProxyBypass   = flag.String("sysproxy-bypass", "", "Extra semicolon-separated bypass domains for --set-sysproxy")
		clearSysProxy    = flag.Bool("clear-sysproxy", false, "Disable OS system proxy in current user session and exit")
		recoverSysProxy  = flag.Bool("recover-sysproxy", false, "Clean up a stale HacBox OS system proxy if no live core is active and exit")
		fromRunOnce      = flag.Bool("from-runonce", false, "Indicates logon recovery triggered via Windows RunOnce")
		showVersion      = flag.Bool("version", false, "Print embedded sing-box and runtime version")
		dataDir          = flag.String("data-dir", "", "Directory for persisted state, rulesets, and icon cache")
		rulesetDir       = flag.String("ruleset-dir", "", "Directory containing bundled .srs rule-set assets")
		userSID          = flag.String("user-sid", "", "Windows user SID for system proxy updates when running as service")
	)
	flag.Parse()

	if *showVersion {
		fmt.Println(engine.Version())
		return
	}

	explicitDataDir := strings.TrimSpace(*dataDir)
	resolvedDataDir := explicitDataDir
	if resolvedDataDir == "" {
		resolvedDataDir = defaultDataDir()
	}
	userfile.SetTargetOwnerFromSpec(*userSID)
	sysproxy.SetDataDir(resolvedDataDir)

	if *recoverSysProxy {
		var err error
		backoffs := []time.Duration{0}
		if *fromRunOnce {
			// Windows deletes RunOnce before execution; if the core is briefly busy or
			// starting during logon, perform a short bounded recheck within this process.
			backoffs = []time.Duration{0, 250 * time.Millisecond, 750 * time.Millisecond, 1500 * time.Millisecond}
		}
		for _, delay := range backoffs {
			if delay > 0 {
				time.Sleep(delay)
			}
			// Pass the raw explicit --data-dir so an omitted flag falls back to
			// OwnershipRecord.DataDir before defaulting to the standard user config dir.
			err = sysproxy.RecoverStaleProxy(context.Background(), explicitDataDir, *fromRunOnce)
			if !errors.Is(err, sysproxy.ErrProxyRecoveryDeferred) {
				break
			}
		}
		if err != nil {
			fmt.Fprintln(os.Stderr, "recover-sysproxy failed:", err)
			os.Exit(sysproxy.HelperExitCode(err))
		}
		return
	}

	if *checkSysProxy != "" {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		err := sysproxy.CheckUserProxy(ctx, *checkSysProxy)
		cancel()
		if err != nil {
			os.Exit(sysproxy.HelperExitCode(err))
		}
		return
	}

	if *syncSysProxy != "" {
		bypass := sysproxy.MergeBypassDomains(sysproxy.SplitBypassArg(*sysProxyBypass))
		if err := sysproxy.SyncUserProxy(context.Background(), *syncSysProxy, bypass, *clearSysProxy); err != nil {
			os.Exit(sysproxy.HelperExitCode(err))
		}
		return
	}

	if *setSysProxy != "" {
		host, portStr, err := net.SplitHostPort(*setSysProxy)
		if err != nil {
			fmt.Fprintln(os.Stderr, "invalid --set-sysproxy address:", err)
			os.Exit(1)
		}
		port, err := strconv.Atoi(portStr)
		if err != nil || port <= 0 || port > 65535 {
			fmt.Fprintln(os.Stderr, "invalid --set-sysproxy port:", portStr)
			os.Exit(1)
		}
		bypass := sysproxy.MergeBypassDomains(sysproxy.SplitBypassArg(*sysProxyBypass))
		if err := sysproxy.Enable(host, port, bypass, *userSID); err != nil {
			fmt.Fprintln(os.Stderr, "set-sysproxy failed:", err)
			os.Exit(1)
		}
		return
	}

	if *clearSysProxy {
		if err := sysproxy.Clear(*userSID); err != nil {
			fmt.Fprintln(os.Stderr, "clear-sysproxy failed:", err)
			os.Exit(1)
		}
		return
	}

	if *extractZip != "" {
		if *extractDest == "" {
			fmt.Fprintln(os.Stderr, "--extract-dest is required with --extract-zip")
			os.Exit(1)
		}
		if err := elevate.ExtractZip(*extractZip, *extractDest); err != nil {
			fmt.Fprintln(os.Stderr, "extract-zip failed:", err)
			os.Exit(1)
		}
		return
	}

	if *applyUpdatePriv != "" {
		if err := elevate.ApplyWindowsUpdate(*applyUpdatePriv, true); err != nil {
			fmt.Fprintln(os.Stderr, "apply-update-privileged failed:", err)
			os.Exit(1)
		}
		return
	}

	if *applyUpdate != "" {
		if err := elevate.ApplyWindowsUpdate(*applyUpdate, false); err != nil {
			fmt.Fprintln(os.Stderr, "apply-update failed:", err)
			os.Exit(1)
		}
		return
	}

	resolvedRulesetDir := *rulesetDir
	if resolvedRulesetDir == "" {
		resolvedRulesetDir = defaultRulesetDir()
	}

	if *requestService || *requestRemoval {
		// The existing systemd unit has a read-only system tree. Run the
		// authorization request as the desktop user with the bundled binary.
		if runtime.GOOS != "linux" || os.Geteuid() == 0 {
			fmt.Fprintln(os.Stderr, "service authorization requires a Linux desktop user")
			os.Exit(1)
		}
		var err error
		if *requestRemoval {
			err = elevate.RequestUninstallService("")
		} else {
			err = elevate.RequestInstallService("", resolvedDataDir, resolvedRulesetDir)
		}
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}

	if *installService {
		exe, _ := os.Executable()
		if err := elevate.InstallAndStartServiceDirect(exe, resolvedDataDir, resolvedRulesetDir, *userSID); err != nil {
			fmt.Fprintln(os.Stderr, "install-service failed:", err)
			os.Exit(1)
		}
		return
	}

	if *uninstallService {
		if err := elevate.UninstallServiceDirect(); err != nil {
			fmt.Fprintln(os.Stderr, "uninstall-service failed:", err)
			os.Exit(1)
		}
		return
	}

	// Apply bounded Go runtime memory defaults when not explicitly overridden by env vars,
	// keeping desktop core-daemon resident memory lean after connection or URLTest bursts.
	if os.Getenv("GOMEMLIMIT") == "" {
		debug.SetMemoryLimit(64 * 1024 * 1024)
	}
	if os.Getenv("GOGC") == "" {
		debug.SetGCPercent(50)
	}

	if *serviceMode {
		engine.RecoverServiceTunDNS()
	}
	guard, err := rpc.GuardHeadless(resolvedDataDir, *headless)
	if err != nil {
		fmt.Fprintln(os.Stderr, "core unavailable:", err)
		os.Exit(1)
	}
	defer guard.Close()
	if runtime.GOOS == "darwin" {
		// A previous login or crash can leave a proxy with no listening core.
		// A live detached core keeps ownership even when the UI is reopened.
		if err := sysproxy.RecoverStaleProxy(context.Background(), resolvedDataDir, false); err != nil && !errors.Is(err, sysproxy.ErrProxyRecoveryDeferred) {
			fmt.Fprintln(os.Stderr, "recover macOS proxy:", err)
		}
	}
	srv, err := rpc.NewServer(resolvedDataDir, resolvedRulesetDir, *userSID)
	if err != nil {
		fmt.Fprintln(os.Stderr, "init hacbox-core server failed:", err)
		os.Exit(1)
	}
	if *headless {
		defer srv.ShutdownHeadless()
		ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer cancel()
		if runtime.GOOS == "darwin" {
			sub := watchNativePower(srv)
			defer closeNativePower(srv, sub)
			if watcher, watchErr := elevate.StartSessionEndWatcher(cancel); watchErr != nil {
				srv.LogDiagnostic(3, fmt.Sprintf("[power] native session-end watcher unavailable: %v", watchErr))
			} else if watcher != nil {
				defer watcher.Close()
			}
		}
		go func() {
			<-ctx.Done()
			srv.ShutdownHeadless()
		}()
		if *exitIfNotStarted {
			srv.ExpireUnusedBootstrap(30 * time.Second)
		}
		if err := srv.ServeHeadless(guard); err != nil {
			fmt.Fprintln(os.Stderr, "headless:", err)
			srv.ShutdownHeadless()
			os.Exit(1)
		}
		return
	}

	defer srv.Shutdown()
	if *serviceMode {
		if runtime.GOOS == "windows" && elevate.IsRunningAsService() {
			if err := elevate.RunWindowsServiceWithPower(
				srv.ServeTCPService,
				srv.Shutdown,
				func(ev, source string) {
					srv.HandlePowerEvent(ev, source)
				},
				srv.LogDiagnostic,
			); err != nil {
				fmt.Fprintln(os.Stderr, "windows service error:", err)
				os.Exit(1)
			}
			return
		}
		powerSub := watchNativePower(srv)
		defer closeNativePower(srv, powerSub)
		stopCh := make(chan struct{})
		var stopOnce sync.Once
		stopService := func() {
			stopOnce.Do(func() {
				if powerSub != nil {
					_ = powerSub.Close()
				}
				close(stopCh)
				srv.Shutdown()
			})
		}
		if watcher, err := elevate.StartSessionEndWatcher(stopService); err != nil {
			srv.LogDiagnostic(3, fmt.Sprintf("[power] native session-end watcher unavailable: %v", err))
		} else if watcher != nil {
			defer watcher.Close()
		}
		sigCh := make(chan os.Signal, 1)
		signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
		go func() {
			<-sigCh
			stopService()
		}()
		if err := srv.ServeTCPService(stopCh); err != nil {
			fmt.Fprintln(os.Stderr, "service error:", err)
			os.Exit(1)
		}
		return
	}

	// Default mode: --stdio (JSON-RPC 2.0 over stdin/stdout)
	_ = *stdioMode
	// Electron can close both output pipes during a background handoff.
	// Keep failed writes local to the stream, including third-party stderr logs.
	if runtime.GOOS != "windows" {
		signal.Ignore(syscall.SIGPIPE)
	}
	stdioPowerSub := watchNativePower(srv)
	defer closeNativePower(srv, stdioPowerSub)
	if watcher, err := elevate.StartSessionEndWatcher(func() {
		if stdioPowerSub != nil {
			_ = stdioPowerSub.Close()
		}
		srv.Shutdown()
		if runtime.GOOS == "darwin" {
			// A still-connected desktop can otherwise keep ServeStdio blocked
			// across a fast user switch after the session has been cleaned up.
			_ = os.Stdin.Close()
		}
	}); err != nil {
		srv.LogDiagnostic(3, fmt.Sprintf("[power] native session-end watcher unavailable: %v", err))
	} else if watcher != nil {
		defer watcher.Close()
	}
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sigCh
		if stdioPowerSub != nil {
			_ = stdioPowerSub.Close()
		}
		srv.Shutdown()
		os.Exit(0)
	}()

	if err := srv.ServeStdio(os.Stdin, os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "stdio rpc closed:", err)
	}
}
