pub mod autostart;
pub mod heap;
pub mod service;
pub mod sysproxy_watch;
pub mod tray_host;
pub mod updater_apply;

pub use autostart::{
    AUTOSTART_FILENAME, XdgAutostartManager, escape_freedesktop_exec_arg,
    render_autostart_desktop_entry, resolve_autostart_executable, resolve_xdg_autostart_dir,
    validate_desktop_value,
};
pub use heap::{DEFAULT_GLIBC_ARENA_MAX, bound_glibc_arenas, should_bound_glibc_arenas};
pub use service::{
    LINUX_INSTALLED_BIN_PATH, LINUX_INSTALLED_DIR, LINUX_SERVICE_NAME, LINUX_SERVICE_SOCKET_PATH,
    LINUX_UNIT_PATH, LinuxEndpointTransport, LinuxPrivilegeEnvironment, LinuxPrivilegeHint,
    evaluate_linux_privilege_hint, select_linux_endpoint_transport,
};
pub use sysproxy_watch::{LinuxSystemProxyWatcher, is_kde_proxy_config_filename};
pub use tray_host::{
    LinuxDesktopEnvironment, TrayHostDiagnostic, detect_desktop_environment, evaluate_sni_tray_host,
};
pub use updater_apply::{
    LinuxInstallKind, LinuxUpdateActionPlan, LinuxUpdateApplier, build_appimage_swap_script,
    detect_linux_install_kind, is_safe_archive_entry_path, plan_linux_update_apply,
    preferred_linux_asset_keys, select_linux_asset_keys,
};
