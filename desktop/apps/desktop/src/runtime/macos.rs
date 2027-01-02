use super::*;
use crate::commands::{MacNetworkAction, mac_network_in_use};

impl RuntimeController {
    pub(super) fn manage_mac_network(self: &Arc<Self>, action: MacNetworkAction) {
        if self.isolated_run {
            self.app_handle.update(|st, _| {
                st.push_toast(ToastTone::Warning, st.strings().macos_isolated);
            });
            return;
        }
        if self.mac_network_busy.swap(true, Ordering::AcqRel) {
            return;
        }
        let this = Arc::clone(self);
        thread::spawn(move || {
            if let Err(err) = this.change_mac_registration(action) {
                this.toast(ToastTone::Error, err);
            }
            this.mac_network_busy.store(false, Ordering::Release);
        });
    }

    fn change_mac_registration(self: &Arc<Self>, action: MacNetworkAction) -> Result<(), String> {
        let install = action != MacNetworkAction::Remove;
        let before = self.core.get_state().map_err(|e| e.to_string())?;
        if mac_network_in_use(&before.status) {
            self.app_handle.update(move |st, _| {
                let s = st.strings();
                st.push_toast(ToastTone::Warning, s.macos_network_in_use);
            });
            return Ok(());
        }
        let operation = if install {
            self.core
                .privilege_install()
                .map(|_| ())
                .map_err(|e| e.to_string())
        } else {
            self.core.privilege_uninstall().map_err(|e| e.to_string())
        };
        if self.shutdown_started.load(Ordering::Acquire) {
            return Ok(());
        }
        // Registration can partly succeed before approval. Refresh both the
        // settings view and tray, including on cancellation or timeout.
        let refreshed = self
            .core
            .refresh_privilege_status()
            .and_then(|_| self.core.get_state());
        if let Ok(snap) = &refreshed {
            self.publish_snapshot(snap.clone());
        }
        operation?;
        let after = refreshed.map_err(|e| e.to_string())?;
        let ready = after.privilege.tun_ready;
        if install && !ready {
            self.app_handle.update(move |st, _| {
                let s = st.strings();
                st.push_toast(ToastTone::Warning, s.macos_network_repair_hint);
            });
        } else if matches!(
            action,
            MacNetworkAction::Enable | MacNetworkAction::ApplyPreset
        ) && ready
            && before.settings.win_bridge_enabled == after.settings.win_bridge_enabled
            && before.settings.tun_enabled == after.settings.tun_enabled
            && before.settings.system_proxy_enabled == after.settings.system_proxy_enabled
            && before.server_instance_id == after.server_instance_id
        {
            // Respect a different mode chosen while the OS dialog was open.
            self.bus.send(if action == MacNetworkAction::ApplyPreset {
                let mut settings = after.settings;
                settings.system_proxy_enabled = false;
                settings.tun_enabled = true;
                settings.win_bridge_enabled = false;
                AppCommand::SaveSettings {
                    settings: Box::new(settings),
                    fields: vec![
                        "systemProxyEnabled".into(),
                        "tunEnabled".into(),
                        "winBridgeEnabled".into(),
                    ],
                    reload_if_running: true,
                }
            } else {
                AppCommand::SetProxyMode {
                    mode: ProxyMode::Tun,
                    enabled: true,
                    auto_connect: false,
                    disconnect_if_last: false,
                }
            });
        }
        Ok(())
    }
}
