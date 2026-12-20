//! Off-thread background runtime owning `CoreClient`, `DesktopUpdater`, `TrayController`,
//! and platform-specific reliability hosts (Windows `Win32SessionEndWatcher` +
//! `UserSessionSysProxy` + `LightweightController`; Linux `XdgAutostartManager` +
//! `LinuxUpdateApplier`; macOS `MacOsPlatformStub` seam).

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

#[cfg(target_os = "windows")]
use hacbox_core_client::SystemProxyCheck;
use hacbox_core_client::{
    CoreClient, CoreClientConfig, CoreEvent, CoreState, StateSnapshot,
    decode_state_snapshot_envelope,
};
use hacbox_platform::{
    AppPaths, AutostartHost, PlatformKind, PlatformServices, UpdateApplier, UpdateApplyOutcome,
    default_platform_services,
};
#[cfg(target_os = "windows")]
use hacbox_platform::{SessionEndHost, SystemProxyHost};
use hacbox_ui::{ToastTone, decode_qr_first_from_bytes};
use hacbox_updater::{AutoCheckTrigger, CheckOptions, DesktopUpdater, DesktopUpdaterConfig};
use hacbox_win_runtime::{
    LightweightAction, LightweightController, LightweightMode, LightweightResult,
    WindowsNativeUpdateApplier,
};
#[cfg(target_os = "windows")]
use hacbox_win_runtime::{UserSessionSysProxy, Win32SessionEndWatcher};
use rune::AppHandle;
use serde_json::Value;

use crate::app_state::{ActiveModal, HacAppState, LaunchOptions, NavPage, QrCameraPhase};
use crate::commands::{AppCommand, CommandBus};
use crate::tray::TrayController;

/// Pure decision gate for whether synchronous shutdown should clear the Windows WinINet proxy.
/// Returns `false` when detaching into `LightweightMode::Core` (detached core owns the live proxy)
/// or when running under an isolated `--data-dir` test session.
pub const fn should_clear_proxy_on_shutdown(
    detached_for_core_mode: bool,
    isolated_run: bool,
) -> bool {
    !detached_for_core_mode && !isolated_run
}

/// Resolves `PlatformServices` applying optional `--data-dir` override for isolated runs.
pub fn resolve_runtime_services(launch: &LaunchOptions) -> PlatformServices {
    let is_packaged = !cfg!(debug_assertions);
    let mut services = default_platform_services(is_packaged);
    if let Some(ref custom_data_dir) = launch.data_dir_override {
        let _ = std::fs::create_dir_all(custom_data_dir);
        services.paths.data_dir = custom_data_dir.clone();
        services.paths.user_data_dir = custom_data_dir.clone();
        services.paths.updates_dir = custom_data_dir.join("updates");
    }
    let _ = std::fs::create_dir_all(&services.paths.data_dir);
    let _ = std::fs::create_dir_all(&services.paths.updates_dir);
    services
}

/// Shared handle to the background runtime so OS hooks (`on_quit`, `WM_ENDSESSION`)
/// can trigger synchronous, idempotent shutdown cleanly from any thread.
pub struct RuntimeController {
    app_handle: AppHandle<HacAppState>,
    bus: CommandBus,
    core: Arc<CoreClient>,
    updater: Arc<DesktopUpdater>,
    tray: Arc<TrayController>,
    autostart: Arc<dyn AutostartHost>,
    paths: AppPaths,
    #[cfg(target_os = "windows")]
    sys_proxy: Arc<UserSessionSysProxy>,
    #[cfg(target_os = "windows")]
    session_watcher: Arc<Win32SessionEndWatcher>,
    lightweight: Arc<Mutex<LightweightController>>,
    started_at: Instant,
    isolated_run: bool,
    latest_snapshot: Arc<Mutex<Option<StateSnapshot>>>,
    shutdown_started: AtomicBool,
    detached_for_core_mode: AtomicBool,
    startup_autoconnect_done: AtomicBool,
    last_synced_start_minimized: Mutex<Option<bool>>,
    apps_seq: AtomicU64,
    procs_seq: AtomicU64,
    bundles_seq: AtomicU64,
    syncing_tools: Arc<Mutex<std::collections::HashSet<String>>>,
    qr_camera_gen: AtomicU64,
    qr_camera_stop: Mutex<Option<Arc<AtomicBool>>>,
}

impl RuntimeController {
    pub fn start(
        app_handle: AppHandle<HacAppState>,
        bus: CommandBus,
        rx: Receiver<AppCommand>,
        services: PlatformServices,
        launch: LaunchOptions,
    ) -> Arc<Self> {
        let paths = services.paths.clone();
        let tray = TrayController::start(app_handle.clone(), bus.clone());

        let core = CoreClient::new(CoreClientConfig {
            data_dir: paths.data_dir.clone(),
            ruleset_dir: paths.ruleset_dir.clone(),
            core_binary_path: paths.core_binary_path.clone(),
            platform: services.platform,
            auto_reconnect: true,
        });

        #[cfg(target_os = "windows")]
        let sys_proxy = {
            let core_bin = paths.core_binary_path.clone();
            let data_dir = paths.data_dir.clone();
            let handle_cb = app_handle.clone();
            let tray_cb = Arc::clone(&tray);
            UserSessionSysProxy::new(
                Arc::new(move || core_bin.clone()),
                Some(data_dir),
                Some(Arc::new(move |check: SystemProxyCheck| {
                    tray_cb.update_sys_proxy_check(check);
                    handle_cb.update(move |st, _| {
                        st.sys_proxy_status = check;
                    });
                })),
            )
        };

        let autostart: Arc<dyn AutostartHost> = build_platform_autostart(&services);
        let applier: Option<Arc<dyn UpdateApplier>> = build_platform_applier();

        let latest_snapshot: Arc<Mutex<Option<StateSnapshot>>> = Arc::new(Mutex::new(None));
        let snap_for_proxy = Arc::clone(&latest_snapshot);
        let get_proxy_port = Arc::new(move || -> Result<u16, String> {
            let guard = snap_for_proxy.lock().unwrap();
            if let Some(snap) = guard.as_ref()
                && snap.status.state == CoreState::Running
                && !snap
                    .settings
                    .outbound_mode
                    .trim()
                    .eq_ignore_ascii_case("DIRECT")
            {
                return Ok(if snap.settings.mixed_port > 0 {
                    snap.settings.mixed_port
                } else {
                    2080
                });
            }
            Ok(0)
        });

        let mut upd_cfg = DesktopUpdaterConfig::from_app_paths(
            crate::resolved_app_version(),
            &paths,
            get_proxy_port,
            applier,
        );
        if services.platform == PlatformKind::Linux {
            let install_kind = hacbox_linux_runtime::detect_linux_install_kind(
                std::env::var("APPIMAGE").ok().as_deref(),
                &paths.executable_path,
            );
            upd_cfg.preferred_update_asset_keys = hacbox_linux_runtime::preferred_linux_asset_keys(
                install_kind,
                services.target.arch(),
            );
        }
        let handle_upd = app_handle.clone();
        let tray_upd = Arc::clone(&tray);
        upd_cfg.on_state_change = Some(Arc::new(move |upd_state| {
            tray_upd.update_from_updater(&upd_state);
            handle_upd.update(move |st, _| {
                st.update_state = upd_state;
            });
        }));
        let bus_quit = bus.clone();
        upd_cfg.on_quit_for_update = Some(Arc::new(move || {
            let _ = bus_quit.send(AppCommand::QuitApp);
        }));
        let updater = DesktopUpdater::new(upd_cfg);

        #[cfg(target_os = "windows")]
        let session_watcher = Arc::new(Win32SessionEndWatcher::new());

        let isolated_run = launch.is_isolated_test_run();
        let started_hidden = launch.start_minimized && !launch.force_show;

        let mut lw_ctrl = LightweightController::new();
        if started_hidden {
            let _ = lw_ctrl.set_hidden(true, 0);
        }

        let controller = Arc::new(Self {
            app_handle: app_handle.clone(),
            bus: bus.clone(),
            core: Arc::clone(&core),
            updater: Arc::clone(&updater),
            tray: Arc::clone(&tray),
            autostart,
            paths,
            #[cfg(target_os = "windows")]
            sys_proxy: Arc::clone(&sys_proxy),
            #[cfg(target_os = "windows")]
            session_watcher: Arc::clone(&session_watcher),
            lightweight: Arc::new(Mutex::new(lw_ctrl)),
            started_at: Instant::now(),
            isolated_run,
            latest_snapshot,
            shutdown_started: AtomicBool::new(false),
            detached_for_core_mode: AtomicBool::new(false),
            startup_autoconnect_done: AtomicBool::new(false),
            last_synced_start_minimized: Mutex::new(None),
            apps_seq: AtomicU64::new(0),
            procs_seq: AtomicU64::new(0),
            bundles_seq: AtomicU64::new(0),
            syncing_tools: Arc::new(Mutex::new(std::collections::HashSet::new())),
            qr_camera_gen: AtomicU64::new(0),
            qr_camera_stop: Mutex::new(None),
        });

        // Start dedicated Win32 WM_QUERYENDSESSION / WM_ENDSESSION watcher (non-destructive query,
        // synchronous proxy clear + core shutdown on confirmed session end).
        #[cfg(target_os = "windows")]
        {
            let ctrl_end = Arc::clone(&controller);
            if let Err(err) = session_watcher.start(Arc::new(move || {
                ctrl_end.shutdown_sync();
            })) {
                eprintln!("[hacbox-desktop] failed to start Win32 SessionEndWatcher: {err}");
            }
            // Run provisional startup stale proxy recovery asynchronously (feeding completion
            // back into SysProxyEngine so `active` never wedges) unless running isolated.
            if !isolated_run {
                sys_proxy.recover_stale_async();
            }
        }
        #[cfg(not(target_os = "windows"))]
        let _ = &launch;

        // Wire core daemon push notifications -> UI state + Tray + Windows sysproxy.
        let ctrl_ev = Arc::clone(&controller);
        core.on_event(Arc::new(move |ev| {
            ctrl_ev.handle_core_event(ev);
        }));

        // Initial autostart + update state sync to UI.
        let autostart_val = controller.autostart.is_enabled().unwrap_or(false);
        let init_upd = controller.updater.get_state();
        app_handle.update(move |st, _| {
            st.autostart_enabled = autostart_val;
            st.update_state = init_upd;
        });

        // Spawn background command loop.
        let ctrl_worker = Arc::clone(&controller);
        thread::Builder::new()
            .name("hacbox-runtime-worker".into())
            .spawn(move || {
                ctrl_worker.initial_bootstrap();
                while let Ok(cmd) = rx.recv() {
                    if ctrl_worker.shutdown_started.load(Ordering::Acquire) {
                        break;
                    }
                    ctrl_worker.handle_command(cmd);
                }
            })
            .expect("failed to spawn hacbox-runtime-worker");

        // Spawn startup + 24h periodic silent update checker (skipped during isolated tests).
        if !launch.is_isolated_test_run() {
            let bus_upd = bus;
            thread::Builder::new()
                .name("hacbox-update-scheduler".into())
                .spawn(move || {
                    thread::sleep(Duration::from_millis(2_500));
                    let _ = bus_upd.send(AppCommand::CheckUpdates {
                        silent: true,
                        trigger: AutoCheckTrigger::Startup,
                    });
                    loop {
                        thread::sleep(Duration::from_secs(24 * 60 * 60));
                        let _ = bus_upd.send(AppCommand::CheckUpdates {
                            silent: true,
                            trigger: AutoCheckTrigger::Periodic,
                        });
                    }
                })
                .ok();
        }

        controller
    }

    fn initial_bootstrap(self: &Arc<Self>) {
        match self.core.connect() {
            Ok(mode) => {
                self.app_handle.update(move |st, _| {
                    st.core_connected = true;
                    st.core_mode = mode;
                    st.core_error = None;
                });
                match self.core.get_state() {
                    Ok(snap) => {
                        let should_auto_connect = !self.isolated_run
                            && snap.settings.auto_connect
                            && snap.status.state == CoreState::Stopped
                            && !self.startup_autoconnect_done.swap(true, Ordering::AcqRel);
                        self.publish_snapshot(snap);
                        if should_auto_connect {
                            let _ = self.bus.send(AppCommand::Connect);
                        }
                    }
                    Err(err) => {
                        let msg = format!("state/get failed: {err}");
                        eprintln!("[hacbox-desktop] {msg}");
                        self.app_handle.update(move |st, _| {
                            st.core_error = Some(msg);
                        });
                    }
                }
            }
            Err(err) => {
                let msg = err.to_string();
                self.app_handle.update(move |st, _| {
                    st.core_connected = false;
                    st.core_error = Some(msg);
                });
            }
        }
        #[cfg(target_os = "linux")]
        {
            let env = hacbox_linux_runtime::LinuxPrivilegeEnvironment::probe();
            self.app_handle.update(move |st, _| {
                st.tools.linux_priv_env = Some(env);
            });
        }
    }

    fn publish_snapshot(self: &Arc<Self>, snap: StateSnapshot) {
        let running = snap.status.state == CoreState::Running;
        let was_proxy_ready = {
            let guard = self.latest_snapshot.lock().unwrap();
            guard.as_ref().is_some_and(|prev| {
                prev.status.state == CoreState::Running
                    && !prev.settings.outbound_mode.eq_ignore_ascii_case("DIRECT")
            })
        };
        let now_proxy_ready =
            running && !snap.settings.outbound_mode.eq_ignore_ascii_case("DIRECT");

        *self.latest_snapshot.lock().unwrap() = Some(snap.clone());
        self.tray.update_from_core(&snap);

        #[cfg(target_os = "windows")]
        if !self.isolated_run {
            self.sys_proxy.sync_from_snapshot(&snap);
        }

        // Keep OS login autostart `--silent` flag synchronized with `settings.start_minimized`.
        if !self.isolated_run {
            let want_silent = snap.settings.start_minimized;
            let changed = {
                let mut prev = self.last_synced_start_minimized.lock().unwrap();
                let diff = *prev != Some(want_silent);
                *prev = Some(want_silent);
                diff
            };
            if changed && self.autostart.is_enabled().unwrap_or(false) {
                let _ = self.autostart.set_enabled_with_silent(true, want_silent);
            }
        }

        let now_ms = self.started_at.elapsed().as_millis() as u64;
        let lw_action = self
            .lightweight
            .lock()
            .unwrap()
            .configure(&snap.settings, running, now_ms);
        if let Some(action) = lw_action {
            self.schedule_lightweight_action(action);
        }

        let theme_mode = snap.settings.theme_mode.clone();
        let snap_for_ui = snap;
        self.app_handle
            .set_color_scheme(if theme_mode.eq_ignore_ascii_case("DARK") {
                rune::ColorScheme::Dark
            } else if theme_mode.eq_ignore_ascii_case("LIGHT") {
                rune::ColorScheme::Light
            } else {
                rune::ColorScheme::System
            });
        self.app_handle.update(move |st, _| {
            st.apply_snapshot(snap_for_ui);
        });

        // Trigger proxy_connected silent update check once proxy transitions to available.
        if !self.isolated_run && !was_proxy_ready && now_proxy_ready {
            let bus = self.bus.clone();
            thread::spawn(move || {
                thread::sleep(Duration::from_secs(3));
                let _ = bus.send(AppCommand::CheckUpdates {
                    silent: true,
                    trigger: AutoCheckTrigger::ProxyConnected,
                });
            });
        }
    }

    fn handle_core_event(self: &Arc<Self>, event: CoreEvent) {
        match event {
            CoreEvent::StateSync(snap) => {
                self.publish_snapshot(*snap);
            }
            CoreEvent::CoreState(status) => {
                #[cfg(target_os = "windows")]
                if !self.isolated_run {
                    self.sys_proxy.observe_core_status(&status);
                }
                self.app_handle.update(move |st, _| {
                    st.apply_status(status);
                });
            }
            CoreEvent::Stats(stats) => {
                self.app_handle.update(move |st, _| {
                    st.apply_stats(stats);
                });
            }
            CoreEvent::Log(entry) | CoreEvent::StderrLog(entry) => {
                self.app_handle.update(move |st, _| {
                    // Always append to live buffer; when paused, UI reads `frozen_logs`
                    // so resuming immediately catches up with zero dropped lines.
                    st.logs.push(entry);
                });
            }
            CoreEvent::UrlTestResult(payload) => {
                self.app_handle.update(move |st, _| {
                    st.apply_url_test_result(&payload);
                });
            }
            CoreEvent::EgressIp(info) => {
                self.app_handle.update(move |st, _| {
                    st.egress_loading = false;
                    st.egress_ip = Some(*info);
                });
            }
            CoreEvent::TailscaleStatus(ts) => {
                self.app_handle.update(move |st, _| {
                    st.tailscale_status = *ts;
                });
            }
            CoreEvent::NetworkResumed(_) => {
                let this = Arc::clone(self);
                thread::spawn(move || {
                    if let Ok(snap) = this.core.get_state() {
                        #[cfg(target_os = "windows")]
                        if !this.isolated_run {
                            this.sys_proxy.force_resync(&snap);
                        }
                        this.publish_snapshot(snap);
                    }
                });
            }
            CoreEvent::CoreReconnected { mode } => {
                let this = Arc::clone(self);
                self.app_handle.update(move |st, _| {
                    st.snapshot_guard.reset();
                    st.core_connected = true;
                    st.core_mode = mode;
                    st.core_error = None;
                });
                thread::spawn(move || match this.core.get_state() {
                    Ok(snap) => this.publish_snapshot(snap),
                    Err(err) => {
                        eprintln!("[hacbox-desktop] reconnect state/get failed: {err}");
                    }
                });
            }
            CoreEvent::CoreDisconnected { message } => {
                #[cfg(target_os = "windows")]
                if !self.isolated_run {
                    self.sys_proxy.cancel_pending();
                }
                self.app_handle.update(move |st, _| {
                    st.core_connected = false;
                    st.core_error = Some(message);
                });
            }
            CoreEvent::Custom { .. } => {}
        }
    }

    fn schedule_lightweight_action(self: &Arc<Self>, action: LightweightAction) {
        if let LightweightAction::ScheduleTimer {
            generation,
            delay_ms,
            mode,
            next_backoff_ms,
        } = action
        {
            let this = Arc::clone(self);
            thread::spawn(move || {
                if delay_ms > 0 {
                    thread::sleep(Duration::from_millis(delay_ms));
                }
                let fired = this.lightweight.lock().unwrap().on_timer_fired(generation);
                if fired.is_none() {
                    return;
                }
                let res = this.try_enter_lightweight(mode);
                let now_ms = this.started_at.elapsed().as_millis() as u64;
                let follow = this.lightweight.lock().unwrap().on_enter_finished(
                    generation,
                    res,
                    now_ms,
                    next_backoff_ms,
                );
                if let Some(next_act) = follow {
                    this.schedule_lightweight_action(next_act);
                }
            });
        }
    }

    fn try_enter_lightweight(self: &Arc<Self>, mode: LightweightMode) -> LightweightResult {
        if self.updater.is_package_busy() {
            return LightweightResult::Busy;
        }
        match mode {
            LightweightMode::Tray => {
                // Closing window under `keep_running + release_gpu_when_closed` drops GPU (~9.5 MB RAM).
                self.app_handle.close();
                LightweightResult::Done
            }
            LightweightMode::Core => {
                let snap = self.latest_snapshot.lock().unwrap().clone();
                #[cfg(target_os = "windows")]
                if !self.isolated_run
                    && let Some(ref s) = snap
                    && !self.sys_proxy.ready_for_background(s)
                {
                    return LightweightResult::Blocked;
                }
                #[cfg(not(target_os = "windows"))]
                let _ = snap;
                if !self.core.prepare_background() {
                    return LightweightResult::Blocked;
                }
                if !self.core.detach_background() {
                    self.core.cancel_background();
                    return LightweightResult::Blocked;
                }
                // Mark handoff BEFORE quitting so `shutdown_sync()` in `main()` does NOT
                // wipe the active WinINet system proxy or stop the detached core daemon!
                self.detached_for_core_mode.store(true, Ordering::Release);
                #[cfg(target_os = "windows")]
                self.session_watcher.stop();
                self.tray.destroy();
                self.app_handle.quit();
                LightweightResult::Done
            }
        }
    }

    fn toast(&self, tone: ToastTone, msg: impl Into<String>) {
        let text = msg.into();
        self.app_handle.update(move |st, _| {
            st.push_toast(tone, text);
        });
    }

    fn handle_command(self: &Arc<Self>, cmd: AppCommand) {
        match cmd {
            AppCommand::ReconnectCore => {
                if let Err(err) = self.core.reconnect() {
                    self.toast(ToastTone::Error, err.to_string());
                } else {
                    match self.core.get_state() {
                        Ok(snap) => self.publish_snapshot(snap),
                        Err(e) => {
                            eprintln!("[hacbox-desktop] reconnect state/get failed: {e}");
                            self.toast(ToastTone::Error, e.to_string());
                        }
                    }
                }
            }
            AppCommand::RefreshState => match self.core.get_state() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => {
                    eprintln!("[hacbox-desktop] refresh state/get failed: {e}");
                    self.toast(ToastTone::Error, e.to_string());
                }
            },
            AppCommand::Connect => match self.core.core_start() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::Disconnect => match self.core.core_stop() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ToggleConnect => {
                let is_running = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .is_some_and(|s| s.status.state == CoreState::Running);
                let res = if is_running {
                    self.core.core_stop()
                } else {
                    self.core.core_start()
                };
                match res {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::ReloadCore => match self.core.core_reload() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ResetNetwork => {
                if let Err(e) = self.core.core_reset_network() {
                    self.toast(ToastTone::Error, e.to_string());
                }
            }
            AppCommand::PowerEvent { event, source } => {
                let is_resume = event == "resume" || event == "unlock";
                let _ = self.core.core_power_event(&event, &source);
                if is_resume {
                    if let Ok(snap) = self.core.get_state() {
                        #[cfg(target_os = "windows")]
                        if !self.isolated_run {
                            self.sys_proxy.force_resync(&snap);
                        }
                        self.publish_snapshot(snap);
                    }
                    let bus = self.bus.clone();
                    thread::spawn(move || {
                        thread::sleep(Duration::from_secs(3));
                        let _ = bus.send(AppCommand::CheckUpdates {
                            silent: true,
                            trigger: AutoCheckTrigger::Resume,
                        });
                    });
                }
            }
            AppCommand::CheckConfig { config_json } => {
                match self.core.core_check_config(&config_json) {
                    Ok(_) => self.toast(ToastTone::Success, "Configuration valid"),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::PreviewConfig { override_json } => {
                match self.core.core_preview_config(override_json.as_deref()) {
                    Ok(resp) => {
                        let pretty = if resp.config_json.trim().is_empty() {
                            String::new()
                        } else if let Ok(parsed) = serde_json::from_str::<Value>(&resp.config_json)
                        {
                            serde_json::to_string_pretty(&parsed)
                                .unwrap_or_else(|_| resp.config_json.clone())
                        } else {
                            resp.config_json.clone()
                        };
                        let valid = resp.valid;
                        let warnings = resp.warnings;
                        let err_opt = (!resp.error.trim().is_empty()).then(|| resp.error.clone());
                        self.app_handle.update(move |st, _| match st.modal {
                            crate::app_state::ActiveModal::OverridesEditor(ref mut d) => {
                                d.preview_output = (!pretty.is_empty()).then_some(pretty);
                                d.preview_valid = valid;
                                d.preview_warnings = warnings;
                                d.check_error = err_opt;
                                d.preview_open = true;
                            }
                            crate::app_state::ActiveModal::ConfigPreview(ref mut d) => {
                                d.json = pretty;
                                d.valid = valid;
                                d.warnings = warnings;
                                d.error = err_opt;
                                d.loading = false;
                            }
                            _ => {}
                        });
                    }
                    Err(e) => {
                        let err = e.to_string();
                        self.app_handle.update(move |st, _| match st.modal {
                            crate::app_state::ActiveModal::OverridesEditor(ref mut d) => {
                                d.check_error = Some(err);
                                d.preview_valid = false;
                                d.preview_open = true;
                            }
                            crate::app_state::ActiveModal::ConfigPreview(ref mut d) => {
                                d.error = Some(err);
                                d.valid = false;
                                d.loading = false;
                            }
                            _ => {}
                        });
                    }
                }
            }

            // Nodes & Groups
            AppCommand::SelectNode(id) => match self.core.profile_select(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ActivateGroup(id) => match self.core.group_activate(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SaveNode(profile) => match self.core.profile_save(&profile) {
                Ok(val) => self.maybe_publish_nested_state(&val),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteNode(id) => match self.core.profile_delete(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ClearLatencies(gid) => match self.core.profiles_clear_latencies(gid) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ResetProfileTraffic => match self.core.profiles_reset_traffic() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteTimedOut(gid) => match self.core.profiles_delete_timed_out(gid) {
                Ok(val) => self.maybe_publish_nested_state(&val),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeduplicateNodes(gid) => match self.core.profiles_deduplicate(gid) {
                Ok(val) => self.maybe_publish_nested_state(&val),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::BatchExportNodes(gid) => match self.core.profiles_export_links(gid) {
                Ok(val) => {
                    if let Some(links) = val.get("links").and_then(Value::as_str)
                        && !links.is_empty()
                    {
                        let text = links.to_string();
                        self.app_handle.update(move |st, tx| {
                            tx.copy(text);
                            st.push_toast(ToastTone::Success, st.strings().copied);
                        });
                    } else {
                        self.app_handle.update(|st, _| {
                            st.push_toast(ToastTone::Warning, st.strings().export_no_nodes);
                        });
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ExportSingleNode(pid) => match self.core.profile_export_link(pid) {
                Ok(val) => {
                    if let Some(link) = val
                        .get("link")
                        .and_then(Value::as_str)
                        .or_else(|| val.as_str())
                        && !link.is_empty()
                    {
                        let text = link.to_string();
                        self.app_handle.update(move |st, tx| {
                            tx.copy(text);
                            st.push_toast(ToastTone::Success, st.strings().copied);
                        });
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportLinks {
                text,
                group_id,
                group_name,
            } => match self.core.import_text(&text, group_id, &group_name) {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                    self.app_handle.update(|st, _| {
                        if matches!(st.modal, crate::app_state::ActiveModal::QrImport(_)) {
                            st.close_modal();
                        }
                    });
                }
                Err(e) => {
                    let msg = e.to_string();
                    self.app_handle.update(move |st, _| {
                        if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                            d.stage = None;
                            d.error = Some(msg);
                        } else {
                            st.push_toast(ToastTone::Error, msg);
                        }
                    });
                }
            },
            AppCommand::ImportQrImageBytes {
                png_bytes,
                group_id,
            } => match decode_qr_first_from_bytes(&png_bytes) {
                Ok(decoded) => match self.core.import_text(&decoded, group_id, "") {
                    Ok(val) => {
                        self.maybe_publish_nested_state(&val);
                        if let Ok(snap) = self.core.get_state() {
                            self.publish_snapshot(snap);
                        }
                        self.app_handle.update(|st, _| {
                            if matches!(st.modal, crate::app_state::ActiveModal::QrImport(_)) {
                                st.close_modal();
                            }
                        });
                    }
                    Err(e) => {
                        let msg = e.to_string();
                        self.app_handle.update(move |st, _| {
                            if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                                d.stage = None;
                                d.error = Some(msg);
                            } else {
                                st.push_toast(ToastTone::Error, msg);
                            }
                        });
                    }
                },
                Err(e) => {
                    let msg = format!("QR decode failed: {e}");
                    self.app_handle.update(move |st, _| {
                        if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                            d.stage = None;
                            d.error = Some(msg);
                        } else {
                            st.push_toast(ToastTone::Warning, msg);
                        }
                    });
                }
            },
            AppCommand::ImportQrImageFile { path, group_id } => match std::fs::read(&path) {
                Ok(bytes) => {
                    let _ = self.bus.send(AppCommand::ImportQrImageBytes {
                        png_bytes: bytes,
                        group_id,
                    });
                }
                Err(e) => {
                    let msg = format!("Failed to read image: {e}");
                    self.app_handle.update(move |st, _| {
                        if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                            d.stage = None;
                            d.error = Some(msg);
                        } else {
                            st.push_toast(ToastTone::Error, msg);
                        }
                    });
                }
            },
            AppCommand::StartQrCameraScan { group_id } => {
                self.start_qr_camera_scan(group_id);
            }
            AppCommand::StopQrCameraScan => {
                self.stop_qr_camera_scan();
            }
            AppCommand::AddSubscription {
                url,
                name,
                import_mode,
                user_agent,
                auto_update,
                interval_hr,
            } => match self.core.subscription_add(
                &url,
                &name,
                &import_mode,
                &user_agent,
                Some(auto_update),
                interval_hr,
            ) {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportRawSubscription {
                name,
                content,
                import_mode,
            } => match self
                .core
                .subscription_import_raw(&name, &content, &import_mode)
            {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::UpdateSubscription(gid) => match self.core.subscription_refresh(gid) {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::UpdateAllSubscriptions => match self.core.subscription_refresh_all() {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SaveGroup(group) => match self.core.group_save(&group) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteGroup(gid) => match self.core.group_delete(gid) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },

            // URL Tests (spawn off worker so UI stays responsive during long batch tests)
            AppCommand::TestNode(pid) => {
                self.spawn_url_test(vec![pid]);
            }
            AppCommand::TestNodes(pids) => {
                self.spawn_url_test(pids);
            }
            AppCommand::TestAllNodes(gid) => {
                let ids: Vec<i64> = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| {
                        s.profiles
                            .iter()
                            .filter(|p| gid <= 0 || p.group_id == gid)
                            .map(|p| p.id)
                            .collect()
                    })
                    .unwrap_or_default();
                if !ids.is_empty() {
                    self.spawn_url_test(ids);
                }
            }
            AppCommand::CancelUrlTests => {
                let _ = self.core.urltest_cancel();
                self.app_handle.update(|st, _| {
                    st.testing_profile_ids.clear();
                    st.testing_groups.clear();
                });
            }

            // Policy Groups
            AppCommand::RefreshPolicyGroups => match self.core.policy_list() {
                Ok(resp) => {
                    let runtime_groups = if resp.runtime_groups.is_empty() {
                        self.core.policy_runtime_groups().unwrap_or_default()
                    } else {
                        resp.runtime_groups
                    };
                    let policy_groups = resp.policy_groups;
                    self.app_handle.update(move |st, _| {
                        st.policy_groups = policy_groups;
                        st.runtime_groups = runtime_groups;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SavePolicyGroup(group) => match self.core.policy_save(&group) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeletePolicyGroup(id) => match self.core.policy_delete(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ReorderPolicyGroups(ids) => match self.core.policy_reorder(&ids) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ApplyDefaultPolicyGroups { language } => {
                match self.core.policy_apply_template(&language) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::SelectGroupMember {
                group_tag,
                target_tag,
                sub_group_id,
            } => match self
                .core
                .policy_select(&group_tag, &target_tag, sub_group_id)
            {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TestPolicyGroup {
                group_tag,
                timeout_ms,
            } => {
                let this = Arc::clone(self);
                let tag_ui = group_tag.clone();
                self.app_handle.update(move |st, _| {
                    st.testing_groups.insert(tag_ui);
                });
                thread::spawn(move || {
                    let res = this.core.policy_test_group(&group_tag, timeout_ms);
                    let tag_done = group_tag.clone();
                    this.app_handle.update(move |st, _| {
                        st.testing_groups.remove(&tag_done);
                    });
                    match res {
                        Ok(val) => this.maybe_publish_nested_state(&val),
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }

            // Routing & RuleSets
            AppCommand::SaveRoutingRule(rule) => match self.core.rule_save(&rule) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteRoutingRule(id) => match self.core.rule_delete(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ToggleRoutingRule { rule_id, enabled } => {
                let found = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .and_then(|s| s.rules.iter().find(|r| r.id == rule_id).cloned());
                if let Some(mut rule) = found {
                    rule.enabled = enabled;
                    match self.core.rule_save(&rule) {
                        Ok(snap) => self.publish_snapshot(snap),
                        Err(e) => self.toast(ToastTone::Error, e.to_string()),
                    }
                }
            }
            AppCommand::ResetDefaultRules { profile_id } => {
                match self.core.rule_reset_defaults(&profile_id) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::SaveRoutingProfile {
                profile,
                seed_default_rules,
            } => match self.core.routing_profile_save(&profile, seed_default_rules) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DuplicateRoutingProfile { source_id, name } => {
                match self.core.routing_profile_duplicate(&source_id, &name) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::DeleteRoutingProfile(id) => match self.core.routing_profile_delete(&id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SelectRoutingProfile(id) => match self.core.routing_profile_select(&id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::RefreshRuleSets => match self.core.ruleset_list() {
                Ok(list) => {
                    self.app_handle.update(move |st, _| {
                        st.rule_sets = list;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SaveRuleSet(entry) => match self.core.ruleset_save(&entry) {
                Ok(_) => {
                    let _ = self.bus.send(AppCommand::RefreshRuleSets);
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::UpdateRuleSet(tag) => match self.core.ruleset_update(&tag) {
                Ok(_) => {
                    let _ = self.bus.send(AppCommand::RefreshRuleSets);
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteRuleSet(tag) => match self.core.ruleset_delete(&tag) {
                Ok(_) => {
                    let _ = self.bus.send(AppCommand::RefreshRuleSets);
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::UpdateAllRuleSets => {
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.ruleset_update_all() {
                    Ok(_) => {
                        if let Ok(list) = this.core.ruleset_list() {
                            this.app_handle.update(move |st, _| {
                                st.rule_sets = list;
                            });
                        }
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }

            // Apps, Bundles & Concurrent-Safe Local CLI Tool Sync
            AppCommand::RefreshInstalledApps { force } => {
                let seq = self.apps_seq.fetch_add(1, Ordering::AcqRel) + 1;
                self.app_handle.update(|st, _| st.apps_loading = true);
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.apps_installed(Some(force)) {
                    Ok(apps) => {
                        this.app_handle.update(move |st, _| {
                            st.apply_installed_apps(seq, apps);
                        });
                    }
                    Err(e) => {
                        this.app_handle.update(|st, _| st.apps_loading = false);
                        this.toast(ToastTone::Error, e.to_string());
                    }
                });
            }
            AppCommand::RefreshRunningProcesses => {
                let seq = self.procs_seq.fetch_add(1, Ordering::AcqRel) + 1;
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.apps_running() {
                    Ok(procs) => {
                        this.app_handle.update(move |st, _| {
                            st.apply_running_processes(seq, procs);
                        });
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }
            AppCommand::RefreshAppBundles { force, scope } => {
                let seq = self.bundles_seq.fetch_add(1, Ordering::AcqRel) + 1;
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.apps_bundles(force, &scope) {
                    Ok(bundles) => {
                        this.app_handle.update(move |st, _| {
                            st.apply_app_bundles(seq, bundles);
                        });
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }
            AppCommand::SyncLocalTool { id, enable, scope } => {
                let acquired = self.syncing_tools.lock().unwrap().insert(id.clone());
                if !acquired {
                    return;
                }
                let id_ui = id.clone();
                self.app_handle.update(move |st, _| {
                    st.begin_tool_sync(&id_ui);
                });
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.apps_sync_local_tool(&id, enable, &scope);
                    this.syncing_tools.lock().unwrap().remove(&id);
                    let id_done = id.clone();
                    this.app_handle.update(move |st, _| {
                        st.finish_tool_sync(&id_done);
                    });
                    match res {
                        Ok(_) => {
                            let _ = this.bus.send(AppCommand::RefreshAppBundles {
                                force: false,
                                scope,
                            });
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }
            AppCommand::SaveAppProxy {
                enabled,
                bypass_mode,
                entries,
                bundles,
            } => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.per_app_enabled = enabled;
                settings.per_app_bypass_mode = bypass_mode;
                settings.per_app_entries = entries.clone();
                settings.tun_app_bundles = bundles.clone();
                let fields: &[&str] = if bypass_mode {
                    settings.per_app_bypass_entries = Some(entries);
                    settings.tun_bypass_bundles = Some(bundles);
                    &[
                        "perAppEnabled",
                        "perAppBypassMode",
                        "perAppBypassEntries",
                        "tunBypassBundles",
                        "perAppEntries",
                        "tunAppBundles",
                    ]
                } else {
                    settings.per_app_proxy_entries = Some(entries);
                    settings.tun_proxy_bundles = Some(bundles);
                    &[
                        "perAppEnabled",
                        "perAppBypassMode",
                        "perAppProxyEntries",
                        "tunProxyBundles",
                        "perAppEntries",
                        "tunAppBundles",
                    ]
                };
                match self
                    .core
                    .settings_update(&settings, Some(fields), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::SaveWinBridge {
                enabled,
                entries,
                bundles,
            } => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.win_bridge_enabled = enabled;
                settings.win_bridge_entries = entries;
                settings.win_bridge_bundles = bundles;
                match self.core.settings_update(
                    &settings,
                    Some(&["winBridgeEnabled", "winBridgeEntries", "winBridgeBundles"]),
                    None,
                    true,
                ) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }

            // Traffic, Connections, Logs & Egress
            AppCommand::RefreshTrafficStats { range } => match self.core.traffic_stats(&range) {
                Ok(stats) => {
                    self.app_handle.update(move |st, _| {
                        st.traffic_range = range;
                        st.traffic_stats = stats;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ResetTrafficStats { include_profiles } => {
                match self.core.traffic_reset(include_profiles) {
                    Ok(_) => {
                        let _ = self.bus.send(AppCommand::RefreshTrafficStats {
                            range: "day".into(),
                        });
                    }
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::RefreshConnections => match self.core.connections_list() {
                Ok(conns) => {
                    self.app_handle.update(move |st, _| {
                        st.connections = conns;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::CloseConnection(id) => {
                if let Err(e) = self.core.connections_close(&id) {
                    self.toast(ToastTone::Error, e.to_string());
                } else {
                    let _ = self.bus.send(AppCommand::RefreshConnections);
                }
            }
            AppCommand::CloseAllConnections => {
                if let Err(e) = self.core.connections_close_all() {
                    self.toast(ToastTone::Error, e.to_string());
                } else {
                    let _ = self.bus.send(AppCommand::RefreshConnections);
                }
            }
            AppCommand::SetLogStream(enabled) => {
                let _ = self.core.logs_set_stream(enabled);
            }
            AppCommand::RefreshRecentLogs => match self.core.logs_recent() {
                Ok(logs) => {
                    self.app_handle.update(move |st, _| {
                        st.logs.replace_all(logs);
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ClearLogs => {
                if let Err(e) = self.core.logs_clear() {
                    self.toast(ToastTone::Error, e.to_string());
                } else {
                    self.app_handle.update(|st, _| st.logs.clear());
                }
            }
            AppCommand::InspectEgress { outbound_tag } => {
                self.app_handle.update(|st, _| st.egress_loading = true);
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.egress_inspect(&outbound_tag) {
                    Ok(info) => {
                        this.app_handle.update(move |st, _| {
                            st.egress_loading = false;
                            st.egress_ip = Some(info);
                        });
                    }
                    Err(e) => {
                        this.app_handle.update(|st, _| st.egress_loading = false);
                        this.toast(ToastTone::Error, e.to_string());
                    }
                });
            }

            // Tailscale
            AppCommand::RefreshTailscale => match self.core.tailscale_status() {
                Ok(ts) => {
                    self.app_handle.update(move |st, _| {
                        st.tailscale_status = ts;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TailscaleLogin { config } => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.tailscale = Some(config);
                match self
                    .core
                    .settings_update(&settings, Some(&["tailscale"]), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::TailscaleLogout => match self.core.tailscale_logout() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TailscaleSetExitNode {
                stable_id,
                exit_node,
            } => match self.core.tailscale_set_exit_node(&stable_id, &exit_node) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TailscalePing {
                peer_ip,
                timeout_ms,
            } => {
                let this = Arc::clone(self);
                thread::spawn(
                    move || match this.core.tailscale_ping(&peer_ip, timeout_ms) {
                        Ok(res) => {
                            this.app_handle.update(move |st, _| {
                                st.tailscale_pings.insert(peer_ip, res);
                            });
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    },
                );
            }

            // Cloud Sync & Backup
            AppCommand::CloudSyncTest => self.run_cloud_sync(|c| c.sync_test().map(|_| ())),
            AppCommand::CloudSyncInspect => {
                self.app_handle.update(|st, _| st.cloud_sync_busy = true);
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.sync_inspect();
                    this.app_handle.update(|st, _| st.cloud_sync_busy = false);
                    match res {
                        Ok(meta) => {
                            this.app_handle.update(move |st, _| {
                                st.cloud_remote_meta = Some(meta);
                                if st.tools.sync_pending_restore_prompt {
                                    st.tools.sync_pending_restore_prompt = false;
                                    st.open_cloud_sync_editor(
                                        crate::app_state::CloudSyncEditorKind::RestoreConfirm,
                                    );
                                }
                            });
                        }
                        Err(e) => {
                            this.app_handle.update(|st, _| {
                                st.tools.sync_pending_restore_prompt = false;
                            });
                            this.toast(ToastTone::Error, e.to_string());
                        }
                    }
                });
            }
            AppCommand::CloudSyncUpload => self.run_cloud_sync(|c| c.sync_push().map(|_| ())),
            AppCommand::CloudSyncDownload => {
                let this = Arc::clone(self);
                self.app_handle.update(|st, _| st.cloud_sync_busy = true);
                thread::spawn(move || {
                    let res = this.core.sync_pull();
                    this.app_handle.update(|st, _| st.cloud_sync_busy = false);
                    match res {
                        Ok(val) => {
                            this.maybe_publish_nested_state(&val);
                            if let Ok(snap) = this.core.get_state() {
                                this.publish_snapshot(snap);
                            }
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }
            AppCommand::ExportBackup => match self.core.backup_export() {
                Ok(raw_json) => {
                    self.app_handle.update(move |st, tx| {
                        tx.copy(raw_json);
                        st.push_toast(ToastTone::Success, st.strings().copied);
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportBackup { json } => match self.core.backup_import(&json) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },

            // Settings, Modes & Privileges
            AppCommand::SaveSettings {
                settings,
                fields,
                reload_if_running,
            } => {
                let field_refs: Vec<&str> = fields.iter().map(String::as_str).collect();
                let fields_opt = if field_refs.is_empty() {
                    None
                } else {
                    Some(field_refs.as_slice())
                };
                match self
                    .core
                    .settings_update(&settings, fields_opt, None, reload_if_running)
                {
                    Ok(snap) => {
                        self.publish_snapshot(snap);
                        self.app_handle.update(|st, _| {
                            if matches!(
                                st.modal,
                                crate::app_state::ActiveModal::ControllerEditor(_)
                            ) {
                                st.close_modal();
                            }
                        });
                    }
                    Err(e) => {
                        let raw = e.to_string();
                        self.app_handle.update(move |st, _| {
                            if let crate::app_state::ActiveModal::ControllerEditor(ref mut d) =
                                st.modal
                            {
                                d.error = Some(raw);
                            } else {
                                st.push_toast(ToastTone::Error, raw);
                            }
                        });
                    }
                }
            }
            AppCommand::SetOutboundMode(mode) => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.outbound_mode = mode;
                match self
                    .core
                    .settings_update(&settings, Some(&["outboundMode"]), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::ToggleSystemProxy => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.system_proxy_enabled = !settings.system_proxy_enabled;
                match self.core.settings_update(
                    &settings,
                    Some(&["systemProxyEnabled"]),
                    None,
                    true,
                ) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::ToggleTun => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.tun_enabled = !settings.tun_enabled;
                match self
                    .core
                    .settings_update(&settings, Some(&["tunEnabled"]), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::ToggleWinBridge => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.win_bridge_enabled = !settings.win_bridge_enabled;
                match self
                    .core
                    .settings_update(&settings, Some(&["winBridgeEnabled"]), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::InstallService => {
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.privilege_install() {
                    Ok(priv_status) => {
                        this.app_handle
                            .update(move |st, _| st.privilege = priv_status);
                        let _ = this.core.reconnect();
                        if let Ok(snap) = this.core.get_state() {
                            this.publish_snapshot(snap);
                        }
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }
            AppCommand::UninstallService => {
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.privilege_uninstall() {
                    Ok(priv_status) => {
                        this.app_handle
                            .update(move |st, _| st.privilege = priv_status);
                        let _ = this.core.reconnect();
                        if let Ok(snap) = this.core.get_state() {
                            this.publish_snapshot(snap);
                        }
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }
            AppCommand::RefreshPrivilegeStatus => {
                if let Ok(priv_status) = self.core.privilege_status() {
                    self.app_handle
                        .update(move |st, _| st.privilege = priv_status);
                }
            }
            AppCommand::SetAutostart(enabled) => {
                let silent = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .is_some_and(|s| s.settings.start_minimized);
                match self.autostart.set_enabled_with_silent(enabled, silent) {
                    Ok(actual) => {
                        *self.last_synced_start_minimized.lock().unwrap() = Some(silent);
                        self.app_handle.update(move |st, _| {
                            st.autostart_enabled = actual;
                        });
                    }
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }

            // Desktop Updater
            AppCommand::CheckUpdates { silent, trigger } => {
                let upd = Arc::clone(&self.updater);
                let latest = Arc::clone(&self.latest_snapshot);
                thread::spawn(move || {
                    let can_auto = if silent {
                        Some(Arc::new(move || {
                            latest
                                .lock()
                                .unwrap()
                                .as_ref()
                                .and_then(|s| s.settings.auto_check_update)
                                .unwrap_or(true)
                        }) as hacbox_updater::CanAutoCheckFn)
                    } else {
                        None
                    };
                    let _ = upd.check(CheckOptions {
                        silent,
                        trigger,
                        can_auto_check: can_auto,
                    });
                });
            }
            AppCommand::DownloadUpdate => {
                let upd = Arc::clone(&self.updater);
                thread::spawn(move || {
                    let _ = upd.download();
                });
            }
            AppCommand::PauseUpdate => {
                let _ = self.updater.pause();
            }
            AppCommand::CancelUpdate => {
                let _ = self.updater.cancel();
            }
            AppCommand::ApplyUpdate => {
                let this = Arc::clone(self);
                thread::spawn(move || match this.updater.install_and_restart() {
                    Ok(UpdateApplyOutcome::RestartRequired) => {}
                    Ok(UpdateApplyOutcome::ManualInstallRequired {
                        package_path,
                        reason,
                    }) => {
                        let _ = rune::reveal_path(&package_path);
                        this.toast(ToastTone::Info, reason);
                    }
                    Err(msg) => this.toast(ToastTone::Error, msg),
                });
            }
            AppCommand::DismissUpdateVersion(ver) => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.dismissed_update_version = Some(ver);
                if let Ok(snap) = self.core.settings_update(
                    &settings,
                    Some(&["dismissedUpdateVersion"]),
                    None,
                    false,
                ) {
                    self.publish_snapshot(snap);
                }
            }

            // External URLs, Sing-Box Dashboard & Shell Lifecycle
            AppCommand::OpenSingBoxDashboard => {
                let url = {
                    let guard = self.latest_snapshot.lock().unwrap();
                    guard.as_ref().and_then(|snap| {
                        if snap.status.state == CoreState::Running
                            && snap.status.native_dashboard_ready == Some(true)
                        {
                            let port = snap.status.active_native_port.unwrap_or(0);
                            if port >= 1024 {
                                return Some(format!("http://127.0.0.1:{port}/dashboard/"));
                            }
                        }
                        None
                    })
                };
                if let Some(u) = url {
                    self.open_external_url_safe(&u);
                } else {
                    self.toast(
                        ToastTone::Warning,
                        "Sing-Box Dashboard is not active on localhost",
                    );
                }
            }
            AppCommand::OpenExternalUrl(url) => {
                self.open_external_url_safe(&url);
            }
            AppCommand::OpenDataDir => {
                if let Err(e) = rune::open_path(&self.paths.data_dir) {
                    self.toast(ToastTone::Error, format!("Failed to open data dir: {e}"));
                }
            }
            AppCommand::WindowVisibilityChanged(visible) => {
                let now_ms = self.started_at.elapsed().as_millis() as u64;
                let action = self
                    .lightweight
                    .lock()
                    .unwrap()
                    .set_hidden(!visible, now_ms);
                if let Some(act) = action {
                    self.schedule_lightweight_action(act);
                }
                if visible && self.started_at.elapsed() >= Duration::from_secs(5) {
                    let _ = self.bus.send(AppCommand::CheckUpdates {
                        silent: true,
                        trigger: AutoCheckTrigger::Foreground,
                    });
                }
            }
            AppCommand::ShowMainWindow => {
                self.app_handle.open();
            }
            AppCommand::HideToTray => {
                self.app_handle.close();
            }
            AppCommand::QuitApp => {
                self.shutdown_sync();
                self.app_handle.quit();
            }
        }
    }

    fn spawn_url_test(self: &Arc<Self>, ids: Vec<i64>) {
        let ids_ui = ids.clone();
        self.app_handle.update(move |st, _| {
            for id in ids_ui {
                st.testing_profile_ids.insert(id);
            }
        });
        let this = Arc::clone(self);
        thread::spawn(move || {
            let res = this.core.urltest_batch(&ids);
            this.app_handle.update(move |st, _| {
                for id in ids {
                    st.testing_profile_ids.remove(&id);
                }
            });
            if let Err(e) = res {
                this.toast(ToastTone::Error, e.to_string());
            }
        });
    }

    fn run_cloud_sync<F>(self: &Arc<Self>, op: F)
    where
        F: FnOnce(&Arc<CoreClient>) -> hacbox_core_client::CoreResult<()> + Send + 'static,
    {
        self.app_handle.update(|st, _| st.cloud_sync_busy = true);
        let this = Arc::clone(self);
        thread::spawn(move || {
            let res = op(&this.core);
            this.app_handle.update(|st, _| st.cloud_sync_busy = false);
            match res {
                Ok(()) => this.toast(ToastTone::Success, "Cloud sync completed"),
                Err(e) => this.toast(ToastTone::Error, e.to_string()),
            }
        });
    }

    fn maybe_publish_nested_state(self: &Arc<Self>, val: &Value) {
        if let Ok(snap) = decode_state_snapshot_envelope(val.clone()) {
            self.publish_snapshot(snap);
        }
    }

    fn open_external_url_safe(&self, raw: &str) {
        let trimmed = raw.trim();
        if !(trimmed.starts_with("https://") || trimmed.starts_with("http://")) {
            return;
        }
        let url = trimmed.to_string();
        self.app_handle.update(move |st, tx| {
            let _ = tx.open_url_then(&url, |s: &mut HacAppState, res, _| {
                if let Err(e) = res {
                    s.push_toast(ToastTone::Error, format!("Failed to open URL: {e}"));
                }
            });
            let _ = st;
        });
    }

    fn stop_qr_camera_scan(&self) {
        self.qr_camera_gen.fetch_add(1, Ordering::AcqRel);
        if let Ok(mut guard) = self.qr_camera_stop.lock()
            && let Some(flag) = guard.take()
        {
            flag.store(true, Ordering::Release);
        }
    }

    fn start_qr_camera_scan(self: &Arc<Self>, group_id: i64) {
        self.stop_qr_camera_scan();
        let session = self.qr_camera_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let stop = Arc::new(AtomicBool::new(false));
        if let Ok(mut guard) = self.qr_camera_stop.lock() {
            *guard = Some(Arc::clone(&stop));
        }

        self.app_handle.update(move |st, _| {
            st.qr_camera_preview = None;
            if let ActiveModal::QrImport(ref mut d) = st.modal {
                d.camera_session = session;
                d.camera_phase = QrCameraPhase::Opening;
                d.camera_error = None;
            }
        });

        let this = Arc::clone(self);
        thread::Builder::new()
            .name("hacbox-qr-camera".into())
            .spawn(move || {
                this.run_qr_camera_worker(group_id, session, stop);
            })
            .ok();
    }

    fn run_qr_camera_worker(self: &Arc<Self>, group_id: i64, session: u64, stop: Arc<AtomicBool>) {
        #[cfg(not(any(target_os = "windows", target_os = "linux")))]
        {
            let _ = (group_id, stop);
            self.app_handle.update(move |st, _| {
                if let ActiveModal::QrImport(ref mut d) = st.modal
                    && d.camera_session == session
                {
                    d.camera_phase = QrCameraPhase::Unavailable;
                }
            });
        }

        #[cfg(any(target_os = "windows", target_os = "linux"))]
        {
            if rune::Camera::devices().is_empty() {
                self.app_handle.update(move |st, _| {
                    if let ActiveModal::QrImport(ref mut d) = st.modal
                        && d.camera_session == session
                    {
                        d.camera_phase = QrCameraPhase::Unavailable;
                    }
                });
                return;
            }

            let camera =
                match rune::Camera::start(rune::CameraConfig::new().size(1280, 720).fps(15)) {
                    Ok(cam) => cam,
                    Err(err) => {
                        let (phase, msg) = match err {
                            rune::CameraError::PermissionDenied(m) => {
                                (QrCameraPhase::PermissionDenied, Some(m))
                            }
                            rune::CameraError::DeviceNotFound(m)
                            | rune::CameraError::Unsupported(m) => {
                                (QrCameraPhase::Unavailable, Some(m))
                            }
                            other => (QrCameraPhase::Error, Some(other.to_string())),
                        };
                        self.app_handle.update(move |st, _| {
                            if let ActiveModal::QrImport(ref mut d) = st.modal
                                && d.camera_session == session
                            {
                                d.camera_phase = phase;
                                d.camera_error = msg;
                            }
                        });
                        return;
                    }
                };

            let mut tick: u32 = 0;
            while !stop.load(Ordering::Acquire)
                && !self.shutdown_started.load(Ordering::Acquire)
                && self.qr_camera_gen.load(Ordering::Acquire) == session
            {
                thread::sleep(Duration::from_millis(100));
                if stop.load(Ordering::Acquire)
                    || self.qr_camera_gen.load(Ordering::Acquire) != session
                {
                    break;
                }

                if let Some(frame) = camera.surface().latest_video_frame()
                    && let Some((preview, lw, lh, luma)) =
                        hacbox_ui::video_frame_to_preview_and_luma(&frame, 420)
                {
                    self.app_handle.update(move |st, _| {
                        if let ActiveModal::QrImport(ref mut d) = st.modal
                            && d.camera_session == session
                            && d.tab == 1
                        {
                            d.camera_phase = QrCameraPhase::Streaming;
                            d.camera_error = None;
                            st.qr_camera_preview = Some(preview);
                        }
                    });

                    tick = tick.wrapping_add(1);
                    if tick.is_multiple_of(2)
                        && let Ok(decoded) = hacbox_ui::decode_qr_luma(lw, lh, &luma)
                        && let Some(first) = decoded
                            .into_iter()
                            .map(|s| s.trim().to_string())
                            .find(|s| !s.is_empty())
                    {
                        camera.stop();
                        stop.store(true, Ordering::Release);
                        self.app_handle.update(move |st, _| {
                            st.qr_camera_preview = None;
                            if let ActiveModal::QrImport(ref mut d) = st.modal
                                && d.camera_session == session
                            {
                                d.camera_phase = QrCameraPhase::Idle;
                                d.stage = Some("importing".to_string());
                            }
                        });
                        let _ = self.bus.send(AppCommand::ImportLinks {
                            text: first,
                            group_id,
                            group_name: String::new(),
                        });
                        return;
                    }
                } else if camera.is_stopped() {
                    let err_msg = camera.last_error().map(|e| e.to_string());
                    self.app_handle.update(move |st, _| {
                        if let ActiveModal::QrImport(ref mut d) = st.modal
                            && d.camera_session == session
                        {
                            d.camera_phase = QrCameraPhase::Error;
                            d.camera_error = err_msg;
                        }
                    });
                    break;
                }
            }

            camera.stop();
        }
    }

    /// Idempotent synchronous shutdown invoked on `QuitApp`, `App::on_quit`, and
    /// Win32 `WM_ENDSESSION` (`wParam != 0`).
    pub fn shutdown_sync(&self) {
        if self.shutdown_started.swap(true, Ordering::AcqRel) {
            return;
        }
        self.stop_qr_camera_scan();
        let detached = self.detached_for_core_mode.load(Ordering::Acquire);
        #[cfg(target_os = "windows")]
        {
            // Clear WinINet synchronously BEFORE any async RPC or process teardown so OS
            // shutdown/logoff can never leave a stale local proxy behind — EXCEPT when
            // detaching into `LightweightMode::Core` or running under `--data-dir` isolation!
            if should_clear_proxy_on_shutdown(detached, self.isolated_run) {
                self.sys_proxy.clear_sync();
            }
            self.session_watcher.stop();
        }
        self.tray.destroy();
        if !detached {
            self.core.shutdown();
        }
    }

    pub fn navigate_from_external(&self, page: NavPage) {
        self.app_handle.update(move |st, _| {
            st.navigate(page);
        });
        self.app_handle.open();
    }
}

fn build_platform_autostart(services: &PlatformServices) -> Arc<dyn AutostartHost> {
    #[cfg(target_os = "linux")]
    {
        if let Ok(mgr) = hacbox_linux_runtime::XdgAutostartManager::from_env(false) {
            return Arc::new(mgr);
        }
    }
    Arc::clone(&services.autostart)
}

fn build_platform_applier() -> Option<Arc<dyn UpdateApplier>> {
    match PlatformKind::current() {
        PlatformKind::Windows => Some(Arc::new(WindowsNativeUpdateApplier::default())),
        PlatformKind::Linux => Some(Arc::new(
            hacbox_linux_runtime::LinuxUpdateApplier::from_env(),
        )),
        PlatformKind::MacOS => Some(Arc::new(
            hacbox_platform::macos::MacOsPlatformStub::default(),
        )),
    }
}
