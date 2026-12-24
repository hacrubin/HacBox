//! OS-native Unix-seconds to system-local calendar conversion.
//!
//! Isolated in `hacbox-platform` so `hacbox-ui` stays `#![forbid(unsafe_code)]` with zero
//! external date/time crate dependencies.

/// Converts Unix epoch seconds to the OS system-local `(year, month, day, hour, minute, second)`.
/// Returns `None` on out-of-range values or unsupported platforms (callers fall back to UTC).
#[cfg(windows)]
pub fn os_local_calendar_from_unix_secs(total_secs: i64) -> Option<(i64, u32, u32, u32, u32, u32)> {
    #[repr(C)]
    #[derive(Clone, Copy)]
    struct FileTime {
        dw_low_date_time: u32,
        dw_high_date_time: u32,
    }
    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    struct SystemTime {
        w_year: u16,
        w_month: u16,
        w_day_of_week: u16,
        w_day: u16,
        w_hour: u16,
        w_minute: u16,
        w_second: u16,
        w_milliseconds: u16,
    }
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn FileTimeToSystemTime(
            lp_file_time: *const FileTime,
            lp_system_time: *mut SystemTime,
        ) -> i32;
        fn SystemTimeToTzSpecificLocalTime(
            lp_time_zone_information: *const core::ffi::c_void,
            lp_universal_time: *const SystemTime,
            lp_local_time: *mut SystemTime,
        ) -> i32;
    }

    // Windows FILETIME epoch starts 1601-01-01 (11,644,473,600 seconds before 1970-01-01).
    let win_secs = total_secs.checked_add(11_644_473_600)?;
    if win_secs < 0 {
        return None;
    }
    let ticks = (win_secs as u64).checked_mul(10_000_000)?;
    let ft = FileTime {
        dw_low_date_time: ticks as u32,
        dw_high_date_time: (ticks >> 32) as u32,
    };
    let mut utc_st = SystemTime::default();
    let mut local_st = SystemTime::default();
    // SAFETY: Valid stack pointers to POD Win32 structs; NULL tz selects current system timezone.
    let ok = unsafe {
        FileTimeToSystemTime(&ft, &mut utc_st) != 0
            && SystemTimeToTzSpecificLocalTime(core::ptr::null(), &utc_st, &mut local_st) != 0
    };
    if !ok {
        return None;
    }
    Some((
        local_st.w_year as i64,
        local_st.w_month as u32,
        local_st.w_day as u32,
        local_st.w_hour as u32,
        local_st.w_minute as u32,
        local_st.w_second as u32,
    ))
}

/// Converts Unix epoch seconds to the OS system-local `(year, month, day, hour, minute, second)`.
/// Returns `None` on out-of-range values or unsupported platforms (callers fall back to UTC).
#[cfg(all(unix, target_pointer_width = "64"))]
pub fn os_local_calendar_from_unix_secs(total_secs: i64) -> Option<(i64, u32, u32, u32, u32, u32)> {
    // POSIX `struct tm` always begins with 6 `c_int` fields (`tm_sec..tm_year`).
    // Oversize buffer to 96 bytes (8-byte aligned) so glibc/musl/macOS/BSD extensions fit safely.
    #[repr(C, align(8))]
    struct RawTm {
        tm_sec: core::ffi::c_int,
        tm_min: core::ffi::c_int,
        tm_hour: core::ffi::c_int,
        tm_mday: core::ffi::c_int,
        tm_mon: core::ffi::c_int,
        tm_year: core::ffi::c_int,
        _rest: [u64; 9],
    }
    unsafe extern "C" {
        fn localtime_r(timep: *const i64, result: *mut RawTm) -> *mut RawTm;
    }
    let mut tm = RawTm {
        tm_sec: 0,
        tm_min: 0,
        tm_hour: 0,
        tm_mday: 0,
        tm_mon: 0,
        tm_year: 0,
        _rest: [0; 9],
    };
    // SAFETY: `total_secs` and `tm` are valid aligned stack values; `localtime_r` is thread-safe.
    let ptr = unsafe { localtime_r(&total_secs, &mut tm) };
    if ptr.is_null() {
        return None;
    }
    Some((
        1900 + tm.tm_year as i64,
        (tm.tm_mon + 1) as u32,
        tm.tm_mday as u32,
        tm.tm_hour as u32,
        tm.tm_min as u32,
        tm.tm_sec.clamp(0, 59) as u32,
    ))
}

/// Fallback for non-Windows or non-64-bit Unix targets.
#[cfg(not(any(windows, all(unix, target_pointer_width = "64"))))]
pub fn os_local_calendar_from_unix_secs(
    _total_secs: i64,
) -> Option<(i64, u32, u32, u32, u32, u32)> {
    None
}

#[cfg(test)]
mod tests {
    use super::os_local_calendar_from_unix_secs;

    #[test]
    fn converts_modern_unix_seconds_to_valid_local_calendar() {
        // 2026-12-24 08:30:45 UTC -> valid local date in 2026-12-23..2026-12-25.
        let (y, m, d, h, min, s) =
            os_local_calendar_from_unix_secs(1_798_101_045).expect("OS local calendar");
        assert_eq!(y, 2026);
        assert_eq!(m, 12);
        assert!((23..=25).contains(&d), "unexpected local day {d}");
        assert!(h < 24 && min < 60 && s == 45);
    }
}
