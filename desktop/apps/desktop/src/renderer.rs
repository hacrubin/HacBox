//! Launch renderer resolution (`RUNE_CPU_FIRST`, `--renderer`, 1-byte `renderer-boot` marker)
//! and crash-safe GPU startup recovery (`renderer-gpu-probe`), ported 1:1 from OpenCode Desktop.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Mutex, OnceLock};

use rune::{CpuFirst, FontSmoothing, PrewarmEffects, RenderTier, RendererKind};

/// User-selectable rendering engine preference (`Settings › Appearance › Rendering Engine`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum RendererMode {
    /// Instant CPU Frame 1 with automatic background handover to native hardware GPU
    /// (DX12 on Windows, Vulkan/GLES on Linux, Metal on macOS).
    #[default]
    Auto,
    /// CPU Frame 1 with background handover to GPU including software/fallback GPU adapters,
    /// guarded by the crash-safe `renderer-gpu-probe` recovery state machine.
    Gpu,
    /// Stay strictly on Rune's pure-CPU `CpuPainter` (`0` GPU initialization).
    Cpu,
}

impl RendererMode {
    pub const ALL: [Self; 3] = [Self::Auto, Self::Gpu, Self::Cpu];

    pub const fn as_code(self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::Gpu => "gpu",
            Self::Cpu => "cpu",
        }
    }

    pub const fn index(self) -> usize {
        match self {
            Self::Auto => 0,
            Self::Gpu => 1,
            Self::Cpu => 2,
        }
    }

    pub const fn from_index(idx: usize) -> Self {
        match idx {
            1 => Self::Gpu,
            2 => Self::Cpu,
            _ => Self::Auto,
        }
    }

    /// Maps this preference to Rune's CPU-first startup and handover policy (`App::cpu_first`).
    pub const fn cpu_first(self) -> CpuFirst {
        match self {
            Self::Auto => CpuFirst::Auto,
            Self::Gpu => CpuFirst::Gpu,
            Self::Cpu => CpuFirst::Only,
        }
    }

    /// Parses a `--renderer auto|gpu|cpu` CLI flag value (case-insensitive).
    pub fn parse_flag(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.eq_ignore_ascii_case("auto") {
            Some(Self::Auto)
        } else if trimmed.eq_ignore_ascii_case("gpu") {
            Some(Self::Gpu)
        } else if trimmed.eq_ignore_ascii_case("cpu") {
            Some(Self::Cpu)
        } else {
            None
        }
    }

    /// Parses a `RUNE_CPU_FIRST` environment override (`"auto"`, `"gpu"`/`"prefer-gpu"`,
    /// `"0"`/`"off"`, `"only"`), matching Rune's `CpuFirst::parse_env`.
    pub fn from_cpu_first_env(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed == "0"
            || trimmed.eq_ignore_ascii_case("off")
            || trimmed.eq_ignore_ascii_case("gpu")
            || trimmed.eq_ignore_ascii_case("prefer-gpu")
        {
            Some(Self::Gpu)
        } else if trimmed.eq_ignore_ascii_case("only") {
            Some(Self::Cpu)
        } else if trimmed.eq_ignore_ascii_case("auto") {
            Some(Self::Auto)
        } else {
            None
        }
    }

    const fn encode_byte(self) -> u8 {
        match self {
            Self::Auto => b'a',
            Self::Gpu => b'g',
            Self::Cpu => b'c',
        }
    }

    const fn decode_byte(byte: u8) -> Option<Self> {
        match byte {
            b'a' => Some(Self::Auto),
            b'g' => Some(Self::Gpu),
            b'c' => Some(Self::Cpu),
            _ => None,
        }
    }
}

/// External session override forcing a renderer mode independent of saved settings.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RendererOverride {
    /// Forced by `RUNE_CPU_FIRST`.
    Env(RendererMode),
    /// Forced by `--renderer`.
    Flag(RendererMode),
}

impl RendererOverride {
    pub const fn mode(self) -> RendererMode {
        match self {
            Self::Env(m) | Self::Flag(m) => m,
        }
    }
}

const BOOT_MARKER_FILE: &str = "renderer-boot";
const GPU_PROBE_FILE: &str = "renderer-gpu-probe";

/// Explicit startup-probe state machine guarding saved `RendererMode::Gpu` (`CpuFirst::Gpu`)
/// launches against driver/init crashes before GPU handover (or permanent CPU fallback) settles.
#[repr(u8)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum ProbeState {
    #[default]
    Inactive = 0,
    Armed = 1,
    Recovered = 2,
    Cleared = 3,
}

impl ProbeState {
    const fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Armed,
            2 => Self::Recovered,
            3 => Self::Cleared,
            _ => Self::Inactive,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ProbeEvent {
    LaunchSavedGpu { previous_marker_present: bool },
    ArmFailed,
    SettledFrameDrawn,
    OrderlyQuit,
    RecoverySynced,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ProbeEffect {
    None,
    ArmMarker,
    RecoverToAuto,
    ClearMarker,
}

fn step_probe(state: &mut ProbeState, event: ProbeEvent) -> ProbeEffect {
    match (*state, event) {
        (
            ProbeState::Inactive,
            ProbeEvent::LaunchSavedGpu {
                previous_marker_present: false,
            },
        ) => {
            *state = ProbeState::Armed;
            ProbeEffect::ArmMarker
        }
        (
            ProbeState::Inactive,
            ProbeEvent::LaunchSavedGpu {
                previous_marker_present: true,
            },
        ) => {
            *state = ProbeState::Recovered;
            ProbeEffect::RecoverToAuto
        }
        (ProbeState::Armed, ProbeEvent::ArmFailed) => {
            *state = ProbeState::Inactive;
            ProbeEffect::None
        }
        (ProbeState::Armed, ProbeEvent::SettledFrameDrawn | ProbeEvent::OrderlyQuit) => {
            *state = ProbeState::Cleared;
            ProbeEffect::ClearMarker
        }
        (ProbeState::Recovered, ProbeEvent::RecoverySynced) => {
            *state = ProbeState::Cleared;
            ProbeEffect::ClearMarker
        }
        _ => ProbeEffect::None,
    }
}

/// Directory-scoped renderer persistence + crash-safe GPU probe engine (isolated & unit-testable).
#[derive(Debug)]
pub struct RendererStore {
    data_dir: PathBuf,
    env_override: Option<RendererMode>,
    cli_override: Option<RendererMode>,
    saved_mode: RendererMode,
    launch_mode: RendererMode,
    probe: ProbeState,
    recovered_notice: bool,
}

impl RendererStore {
    /// Resolves launch renderer mode once at startup using OpenCode precedence:
    /// `RUNE_CPU_FIRST` > `--renderer` > 1-byte `renderer-boot` marker (with crash-safe GPU probe).
    pub fn resolve(
        data_dir: PathBuf,
        env_override: Option<RendererMode>,
        cli_override: Option<RendererMode>,
        attended: bool,
    ) -> Self {
        let mut store = Self {
            data_dir,
            env_override,
            cli_override,
            saved_mode: RendererMode::Auto,
            launch_mode: RendererMode::Auto,
            probe: ProbeState::Inactive,
            recovered_notice: false,
        };

        let disk_saved = store.read_boot_marker().unwrap_or(RendererMode::Auto);
        store.saved_mode = disk_saved;

        if let Some(flag_mode) = cli_override {
            store.launch_mode = flag_mode;
            return store;
        }

        if disk_saved == RendererMode::Gpu && env_override.is_none() && attended {
            store.launch_mode = store.on_launch_saved_gpu();
        } else {
            store.launch_mode = disk_saved;
        }

        store
    }

    pub fn active_override(&self) -> Option<RendererOverride> {
        self.env_override
            .map(RendererOverride::Env)
            .or_else(|| self.cli_override.map(RendererOverride::Flag))
    }

    pub fn saved_mode(&self) -> RendererMode {
        self.saved_mode
    }

    pub fn launch_mode(&self) -> RendererMode {
        self.launch_mode
    }

    pub fn effective_launch_mode(&self) -> RendererMode {
        self.env_override.unwrap_or(self.launch_mode)
    }

    pub fn probe_state(&self) -> ProbeState {
        self.probe
    }

    pub fn recovered_notice(&self) -> bool {
        self.recovered_notice
    }

    fn boot_marker_path(&self) -> PathBuf {
        self.data_dir.join(BOOT_MARKER_FILE)
    }

    fn gpu_probe_path(&self) -> PathBuf {
        self.data_dir.join(GPU_PROBE_FILE)
    }

    fn read_boot_marker(&self) -> Option<RendererMode> {
        let path = self.boot_marker_path();
        let meta = std::fs::symlink_metadata(&path).ok()?;
        if meta.file_type().is_symlink() || !meta.is_file() || meta.len() != 1 {
            return None;
        }
        let bytes = std::fs::read(&path).ok()?;
        RendererMode::decode_byte(*bytes.first()?)
    }

    fn write_boot_marker_atomic(&self, mode: RendererMode) -> bool {
        let path = self.boot_marker_path();
        let byte = mode.encode_byte();
        if let Ok(meta) = std::fs::symlink_metadata(&path) {
            if meta.file_type().is_symlink() {
                return false;
            }
            if meta.is_file()
                && meta.len() == 1
                && std::fs::read(&path).is_ok_and(|b| b.as_slice() == [byte].as_slice())
            {
                return true;
            }
        }
        if let Some(parent) = path.parent()
            && std::fs::create_dir_all(parent).is_err()
        {
            return false;
        }
        let mut tmp = path.as_os_str().to_os_string();
        tmp.push(format!(".{}.tmp", std::process::id()));
        let tmp = PathBuf::from(tmp);
        if std::fs::write(&tmp, [byte]).is_ok() {
            if std::fs::rename(&tmp, &path).is_ok() {
                return true;
            }
            // Windows `std::fs::rename` does not overwrite an existing target on all filesystems
            // or antivirus scans; safely replace after checking symlink metadata above.
            if std::fs::remove_file(&path).is_ok() && std::fs::rename(&tmp, &path).is_ok() {
                return true;
            }
            let _ = std::fs::remove_file(&tmp);
        } else {
            let _ = std::fs::remove_file(&tmp);
        }
        false
    }

    fn probe_marker_exists(&self) -> bool {
        let path = self.gpu_probe_path();
        std::fs::symlink_metadata(&path).is_ok_and(|m| !m.file_type().is_symlink() && m.is_file())
    }

    fn write_probe_marker(&self) -> bool {
        let path = self.gpu_probe_path();
        if let Some(parent) = path.parent()
            && std::fs::create_dir_all(parent).is_err()
        {
            return false;
        }
        // `create_new(true)` uses O_CREAT|O_EXCL so an existing symlink is never followed.
        std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .is_ok()
    }

    fn remove_probe_marker(&self) {
        let _ = std::fs::remove_file(self.gpu_probe_path());
    }

    fn on_launch_saved_gpu(&mut self) -> RendererMode {
        let previous_marker_present = self.probe_marker_exists();
        let effect = step_probe(
            &mut self.probe,
            ProbeEvent::LaunchSavedGpu {
                previous_marker_present,
            },
        );
        match effect {
            ProbeEffect::ArmMarker => {
                if self.write_probe_marker() {
                    RendererMode::Gpu
                } else {
                    let _ = step_probe(&mut self.probe, ProbeEvent::ArmFailed);
                    eprintln!(
                        "[hacbox-desktop] renderer: could not arm GPU startup guard; falling back to Auto"
                    );
                    RendererMode::Auto
                }
            }
            ProbeEffect::RecoverToAuto => {
                eprintln!(
                    "[hacbox-desktop] renderer: previous GPU launch did not settle; recovering to Auto"
                );
                self.recovered_notice = true;
                self.saved_mode = RendererMode::Auto;
                self.try_finalize_recovery();
                RendererMode::Auto
            }
            ProbeEffect::None | ProbeEffect::ClearMarker => RendererMode::Gpu,
        }
    }

    fn try_finalize_recovery(&mut self) {
        if self.probe != ProbeState::Recovered {
            return;
        }
        if self.write_boot_marker_atomic(RendererMode::Auto)
            && step_probe(&mut self.probe, ProbeEvent::RecoverySynced) == ProbeEffect::ClearMarker
        {
            self.remove_probe_marker();
        }
    }

    /// Confirms that a frame presented cleanly; clears an armed GPU probe once GPU draws or
    /// `render_tier` settles (including permanent `RenderTier::SoftwareCpu` fallback).
    pub fn confirm_frame(
        &mut self,
        active_renderer: RendererKind,
        render_tier: Option<RenderTier>,
    ) {
        match self.probe {
            ProbeState::Armed => {
                if active_renderer.is_cpu() && render_tier.is_none() {
                    return;
                }
                if step_probe(&mut self.probe, ProbeEvent::SettledFrameDrawn)
                    == ProbeEffect::ClearMarker
                {
                    self.remove_probe_marker();
                }
            }
            ProbeState::Recovered => {
                self.try_finalize_recovery();
            }
            ProbeState::Inactive | ProbeState::Cleared => {}
        }
    }

    /// Disarms an armed GPU startup guard on orderly quit so quitting during background GPU init
    /// is never misclassified as a crash on the next launch.
    pub fn disarm_on_quit(&mut self) {
        if self.probe == ProbeState::Armed
            && step_probe(&mut self.probe, ProbeEvent::OrderlyQuit) == ProbeEffect::ClearMarker
        {
            self.remove_probe_marker();
        }
    }

    /// Persists the chosen renderer mode atomically to `renderer-boot` for the next launch.
    pub fn save_preference(&mut self, mode: RendererMode) -> bool {
        let ok = self.write_boot_marker_atomic(mode);
        if ok {
            self.saved_mode = mode;
            if mode != RendererMode::Gpu {
                self.recovered_notice = false;
                if self.probe == ProbeState::Recovered {
                    let _ = step_probe(&mut self.probe, ProbeEvent::RecoverySynced);
                    self.remove_probe_marker();
                }
            }
        }
        ok
    }
}

static STORE: OnceLock<Mutex<RendererStore>> = OnceLock::new();
static PROBE_FAST: AtomicU8 = AtomicU8::new(ProbeState::Inactive as u8);
static RECOVERED_FAST: AtomicBool = AtomicBool::new(false);

fn env_renderer_override() -> Option<RendererMode> {
    static ENV_OVERRIDE: OnceLock<Option<RendererMode>> = OnceLock::new();
    *ENV_OVERRIDE.get_or_init(|| {
        std::env::var_os("RUNE_CPU_FIRST")
            .and_then(|v| v.into_string().ok())
            .as_deref()
            .and_then(RendererMode::from_cpu_first_env)
    })
}

/// Initializes process-wide launch renderer resolution from `data_dir` and CLI `--renderer`.
/// Must be called once before [`launch_cpu_first`] in `main()`.
pub fn init(data_dir: &Path, cli_override: Option<RendererMode>, attended: bool) {
    let store = RendererStore::resolve(
        data_dir.to_path_buf(),
        env_renderer_override(),
        cli_override,
        attended,
    );
    PROBE_FAST.store(store.probe_state() as u8, Ordering::Release);
    RECOVERED_FAST.store(store.recovered_notice(), Ordering::Release);
    let _ = STORE.set(Mutex::new(store));
}

pub fn renderer_override() -> Option<RendererOverride> {
    if let Some(lock) = STORE.get() {
        lock.lock().unwrap().active_override()
    } else {
        env_renderer_override().map(RendererOverride::Env)
    }
}

pub fn saved_renderer() -> RendererMode {
    STORE
        .get()
        .map(|l| l.lock().unwrap().saved_mode())
        .unwrap_or(RendererMode::Auto)
}

pub fn launch_renderer() -> RendererMode {
    STORE
        .get()
        .map(|l| l.lock().unwrap().launch_mode())
        .unwrap_or(RendererMode::Auto)
}

pub fn effective_launch_renderer() -> RendererMode {
    STORE
        .get()
        .map(|l| l.lock().unwrap().effective_launch_mode())
        .unwrap_or_else(|| env_renderer_override().unwrap_or(RendererMode::Auto))
}

pub fn recovered_notice() -> bool {
    RECOVERED_FAST.load(Ordering::Acquire)
}

/// Rune's `App::cpu_first` startup policy (default `CpuFirst::Auto`).
pub fn launch_cpu_first() -> CpuFirst {
    launch_renderer().cpu_first()
}

/// Lazy effect PSO compilation (`PrewarmEffects::NONE`) so unused blur/isolation shaders never
/// bloat driver heap at launch.
pub const fn launch_prewarm_effects() -> PrewarmEffects {
    PrewarmEffects::NONE
}

/// Selects the sharpest OS-native Rune [`FontSmoothing`] mode for each desktop target:
///
/// - **Windows**: [`FontSmoothing::ClearType`] — native DirectWrite `CLEARTYPE_3x1` with
///   `DWRITE_GRID_FIT_MODE_ENABLED`, Microsoft's 5-tap LCD FIR filter, Skia per-channel gamma,
///   and hardware dual-source blending (`DUAL_SOURCE_BLENDING`, backed by precompiled SPIR-V on
///   Windows Vulkan and precompiled DXBC on DX12). Automatically honours per-monitor
///   `IDWriteFactory::CreateMonitorRenderingParams` (`RGB`, auto-swapped `BGR`, or `Flat` ->
///   grayscale `DirectWrite`), draws grayscale inside translucent/opacity layers, and falls back
///   cleanly to native `DirectWrite` grayscale on CPU-first Frame 1 / `CpuPainter` (`0 NeedsGpu`)
///   or GPUs without dual-source blending.
/// - **Linux**: [`FontSmoothing::Hinted`] — FreeType-compatible light vertical stem/blue-zone
///   autohinting (`rune-font/autohint`, covering both TrueType `glyf` such as bundled Inter and
///   OpenType `CFF`/`CFF2` such as `Noto Sans CJK` / `Source Han Sans`) with whole-pixel pens and
///   Linux Chromium Skia gamma, matching Linux Chromium without subpixel color fringing on
///   Wayland/X11/GLES/fractional DPI.
/// - **macOS** (future seam): [`FontSmoothing::On`] — native CoreText font smoothing.
pub const fn launch_font_smoothing() -> FontSmoothing {
    #[cfg(target_os = "windows")]
    {
        FontSmoothing::ClearType
    }
    #[cfg(target_os = "macos")]
    {
        FontSmoothing::On
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        FontSmoothing::Hinted
    }
}

/// Fast-path `on_frame_drawn` confirmation hook (1ns atomic no-op once settled).
pub fn confirm_renderer_frame(active_renderer: RendererKind, render_tier: Option<RenderTier>) {
    let cur = ProbeState::from_u8(PROBE_FAST.load(Ordering::Acquire));
    if !matches!(cur, ProbeState::Armed | ProbeState::Recovered) {
        return;
    }
    if cur == ProbeState::Armed && active_renderer.is_cpu() && render_tier.is_none() {
        return;
    }
    if let Some(lock) = STORE.get() {
        let mut guard = lock.lock().unwrap();
        guard.confirm_frame(active_renderer, render_tier);
        PROBE_FAST.store(guard.probe_state() as u8, Ordering::Release);
    }
}

/// Clears an armed GPU probe on orderly quit so clean shutdown during GPU warmup never triggers
/// false recovery on the next launch.
pub fn disarm_gpu_probe_on_quit() {
    if ProbeState::from_u8(PROBE_FAST.load(Ordering::Acquire)) != ProbeState::Armed {
        return;
    }
    if let Some(lock) = STORE.get() {
        let mut guard = lock.lock().unwrap();
        guard.disarm_on_quit();
        PROBE_FAST.store(guard.probe_state() as u8, Ordering::Release);
    }
}

/// Persists a user-selected renderer mode to the 1-byte `renderer-boot` marker for next launch.
pub fn save_renderer_preference(mode: RendererMode) -> bool {
    if let Some(lock) = STORE.get() {
        let mut guard = lock.lock().unwrap();
        let ok = guard.save_preference(mode);
        PROBE_FAST.store(guard.probe_state() as u8, Ordering::Release);
        RECOVERED_FAST.store(guard.recovered_notice(), Ordering::Release);
        ok
    } else {
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicU64;

    fn temp_dir(tag: &str) -> PathBuf {
        static SEQ: AtomicU64 = AtomicU64::new(0);
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "hacbox-renderer-test-{}-{}-{tag}",
            std::process::id(),
            id
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn parses_cli_flags_and_env_values_matching_rune() {
        assert_eq!(RendererMode::parse_flag("auto"), Some(RendererMode::Auto));
        assert_eq!(RendererMode::parse_flag(" GPU "), Some(RendererMode::Gpu));
        assert_eq!(RendererMode::parse_flag("Cpu"), Some(RendererMode::Cpu));
        assert_eq!(RendererMode::parse_flag("vulkan"), None);

        assert_eq!(
            RendererMode::from_cpu_first_env("0"),
            Some(RendererMode::Gpu)
        );
        assert_eq!(
            RendererMode::from_cpu_first_env("off"),
            Some(RendererMode::Gpu)
        );
        assert_eq!(
            RendererMode::from_cpu_first_env("prefer-gpu"),
            Some(RendererMode::Gpu)
        );
        assert_eq!(
            RendererMode::from_cpu_first_env("only"),
            Some(RendererMode::Cpu)
        );
        assert_eq!(
            RendererMode::from_cpu_first_env("auto"),
            Some(RendererMode::Auto)
        );
        assert_eq!(RendererMode::from_cpu_first_env("invalid"), None);

        assert_eq!(RendererMode::Auto.cpu_first(), CpuFirst::Auto);
        assert_eq!(RendererMode::Gpu.cpu_first(), CpuFirst::Gpu);
        assert_eq!(RendererMode::Cpu.cpu_first(), CpuFirst::Only);
    }

    #[test]
    fn precedence_env_over_cli_over_saved_marker() {
        let dir = temp_dir("precedence");
        let mut s = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(s.launch_mode(), RendererMode::Auto);
        assert!(s.save_preference(RendererMode::Cpu));
        assert_eq!(std::fs::read(dir.join(BOOT_MARKER_FILE)).unwrap(), b"c");

        let from_disk = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(from_disk.saved_mode(), RendererMode::Cpu);
        assert_eq!(from_disk.launch_mode(), RendererMode::Cpu);
        assert_eq!(from_disk.active_override(), None);

        let cli = RendererStore::resolve(dir.clone(), None, Some(RendererMode::Gpu), true);
        assert_eq!(cli.launch_mode(), RendererMode::Gpu);
        assert_eq!(
            cli.active_override(),
            Some(RendererOverride::Flag(RendererMode::Gpu))
        );

        let env_wins = RendererStore::resolve(
            dir.clone(),
            Some(RendererMode::Auto),
            Some(RendererMode::Gpu),
            true,
        );
        assert_eq!(
            env_wins.active_override(),
            Some(RendererOverride::Env(RendererMode::Auto))
        );
        assert_eq!(env_wins.effective_launch_mode(), RendererMode::Auto);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn gpu_probe_arms_settles_disarms_and_recovers_after_crash() {
        let dir = temp_dir("probe");
        let mut init = RendererStore::resolve(dir.clone(), None, None, true);
        assert!(init.save_preference(RendererMode::Gpu));

        // 1. Clean saved-GPU launch arms probe, ignores transient CPU Frame 1, clears on GPU frame.
        let mut launch1 = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(launch1.launch_mode(), RendererMode::Gpu);
        assert_eq!(launch1.probe_state(), ProbeState::Armed);
        assert!(dir.join(GPU_PROBE_FILE).exists());

        launch1.confirm_frame(RendererKind::Cpu, None);
        assert_eq!(launch1.probe_state(), ProbeState::Armed);
        assert!(dir.join(GPU_PROBE_FILE).exists());

        launch1.confirm_frame(RendererKind::Gpu, Some(RenderTier::HardwareGpu));
        assert_eq!(launch1.probe_state(), ProbeState::Cleared);
        assert!(!dir.join(GPU_PROBE_FILE).exists());

        // 2. Permanent SoftwareCpu settle also clears probe without falsely triggering recovery.
        let mut launch2 = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(launch2.probe_state(), ProbeState::Armed);
        launch2.confirm_frame(RendererKind::Cpu, Some(RenderTier::SoftwareCpu));
        assert_eq!(launch2.probe_state(), ProbeState::Cleared);
        assert!(!dir.join(GPU_PROBE_FILE).exists());

        // 3. Clean quit (including WM_ENDSESSION while minimized/warming up) disarms marker
        // cleanly and is strictly idempotent on repeated calls.
        let mut launch3 = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(launch3.probe_state(), ProbeState::Armed);
        launch3.disarm_on_quit();
        assert_eq!(launch3.probe_state(), ProbeState::Cleared);
        assert!(!dir.join(GPU_PROBE_FILE).exists());
        launch3.disarm_on_quit();
        assert_eq!(launch3.probe_state(), ProbeState::Cleared);
        assert!(!dir.join(GPU_PROBE_FILE).exists());
        disarm_gpu_probe_on_quit();
        disarm_gpu_probe_on_quit();

        // 4. Crash simulation: leave `renderer-gpu-probe` on disk -> next launch auto-recovers to Auto!
        let crashed = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(crashed.probe_state(), ProbeState::Armed);
        assert!(dir.join(GPU_PROBE_FILE).exists());
        drop(crashed);

        let recovered = RendererStore::resolve(dir.clone(), None, None, true);
        assert_eq!(recovered.launch_mode(), RendererMode::Auto);
        assert_eq!(recovered.saved_mode(), RendererMode::Auto);
        assert!(recovered.recovered_notice());
        assert_eq!(recovered.probe_state(), ProbeState::Cleared);
        assert!(!dir.join(GPU_PROBE_FILE).exists());
        assert_eq!(std::fs::read(dir.join(BOOT_MARKER_FILE)).unwrap(), b"a");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn launch_font_smoothing_matches_target_platform() {
        let mode = launch_font_smoothing();
        #[cfg(target_os = "windows")]
        assert_eq!(mode, FontSmoothing::ClearType);
        #[cfg(target_os = "macos")]
        assert_eq!(mode, FontSmoothing::On);
        #[cfg(not(any(target_os = "windows", target_os = "macos")))]
        assert_eq!(mode, FontSmoothing::Hinted);
    }
}
