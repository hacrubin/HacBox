//! Linux/glibc C-library heap arena bounding modeled 1:1 on OpenCode's
//! `shell/memory_reclaim/linux_purge.rs`.
//!
//! Bounds glibc's per-thread C-library arenas to `4` at startup before worker threads spawn
//! (preventing 30+ app/GPU/GLib/fontconfig threads from allocating unbounded 64 MiB arenas),
//! while respecting explicit user `MALLOC_ARENA_MAX` or `GLIBC_TUNABLES` overrides.

/// Maximum glibc C-library arenas configured when the caller did not specify an explicit override.
pub const DEFAULT_GLIBC_ARENA_MAX: i32 = 4;

/// Pure decision predicate for whether [`bound_glibc_arenas`] should call `mallopt(M_ARENA_MAX, 4)`.
///
/// Returns `false` if the user explicitly provided `MALLOC_ARENA_MAX` or configured
/// `glibc.malloc.arena_max` inside `GLIBC_TUNABLES`.
pub fn should_bound_glibc_arenas(
    malloc_arena_max: Option<&str>,
    glibc_tunables: Option<&str>,
) -> bool {
    if malloc_arena_max.is_some() {
        return false;
    }
    if glibc_tunables.is_some_and(|v| v.contains("glibc.malloc.arena_max")) {
        return false;
    }
    true
}

/// Bounds glibc's per-thread C-library arenas at startup on Linux/glibc before worker threads
/// spawn, unless the caller explicitly configured `MALLOC_ARENA_MAX` or `GLIBC_TUNABLES`.
///
/// No-op on non-Linux or non-glibc targets.
#[cfg(all(target_os = "linux", target_env = "gnu"))]
pub fn bound_glibc_arenas() {
    let arena_max = std::env::var("MALLOC_ARENA_MAX").ok();
    let tunables = std::env::var("GLIBC_TUNABLES").ok();
    if !should_bound_glibc_arenas(arena_max.as_deref(), tunables.as_deref()) {
        return;
    }
    // SAFETY: `mallopt(M_ARENA_MAX, 4)` is a standard glibc tuning call invoked once at startup
    // before worker threads spawn; failure is harmless and ignored.
    unsafe {
        let _ = libc::mallopt(libc::M_ARENA_MAX, DEFAULT_GLIBC_ARENA_MAX);
    }
}

/// No-op on non-Linux or non-glibc targets.
#[cfg(not(all(target_os = "linux", target_env = "gnu")))]
pub fn bound_glibc_arenas() {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn glibc_arena_bounding_respects_user_env_overrides() {
        assert!(should_bound_glibc_arenas(None, None));
        assert!(should_bound_glibc_arenas(
            None,
            Some("glibc.malloc.trim_threshold=131072")
        ));
        assert!(!should_bound_glibc_arenas(Some("2"), None));
        assert!(!should_bound_glibc_arenas(Some(""), None));
        assert!(!should_bound_glibc_arenas(
            None,
            Some("glibc.malloc.arena_max=8:glibc.malloc.mmap_threshold=131072")
        ));
        // Must stay safe to invoke on all platforms (no-op off Linux/glibc)
        bound_glibc_arenas();
    }
}
