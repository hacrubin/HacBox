use std::time::{SystemTime, UNIX_EPOCH};

use crate::models::{CoreLogEntry, CoreStatsSnapshot, compare_log_entries};

pub const MAX_STDERR_LOGS: usize = 200;
pub const MAX_RECENT_LOGS: usize = 1000;

/// Fixed-capacity O(1) circular buffer for `[core]` stderr diagnostic lines.
///
/// Assigns negative decrementing IDs (`-1`, `-2`, ...) so stderr lines never collide
/// with Go LogHub's positive IDs or same-millisecond chunks.
#[derive(Debug, Clone)]
pub struct StderrLogRing {
    buf: Vec<Option<CoreLogEntry>>,
    head: usize,
    count: usize,
    seq: i64,
}

impl Default for StderrLogRing {
    fn default() -> Self {
        Self::new()
    }
}

impl StderrLogRing {
    pub fn new() -> Self {
        Self {
            buf: vec![None; MAX_STDERR_LOGS],
            head: 0,
            count: 0,
            seq: 0,
        }
    }

    pub fn len(&self) -> usize {
        self.count
    }

    pub fn is_empty(&self) -> bool {
        self.count == 0
    }

    /// Current watermark (`seq`) captured before an async `logs/clear` RPC so entries
    /// arriving while `logs/clear` is in flight are preserved.
    pub fn watermark(&self) -> i64 {
        self.seq
    }

    pub fn record(&mut self, message: impl Into<String>) -> CoreLogEntry {
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        self.record_at(message, now_ms)
    }

    pub fn record_at(&mut self, message: impl Into<String>, timestamp_ms: i64) -> CoreLogEntry {
        self.seq -= 1;
        let entry = CoreLogEntry {
            id: self.seq,
            timestamp_ms,
            level: 3,
            message: message.into(),
        };
        if self.count < MAX_STDERR_LOGS {
            let idx = (self.head + self.count) % MAX_STDERR_LOGS;
            self.buf[idx] = Some(entry.clone());
            self.count += 1;
        } else {
            self.buf[self.head] = Some(entry.clone());
            self.head = (self.head + 1) % MAX_STDERR_LOGS;
        }
        entry
    }

    pub fn snapshot(&self) -> Vec<CoreLogEntry> {
        let mut out = Vec::with_capacity(self.count);
        for i in 0..self.count {
            if let Some(entry) = &self.buf[(self.head + i) % MAX_STDERR_LOGS] {
                out.push(entry.clone());
            }
        }
        out
    }

    /// Discards entries recorded before or at `watermark`, keeping entries strictly below
    /// `watermark` (since negative IDs decrement: `-3 < -2` means `-3` arrived later).
    pub fn clear_up_to(&mut self, watermark: i64) {
        if self.count == 0 {
            return;
        }
        let mut kept = Vec::new();
        for i in 0..self.count {
            if let Some(entry) = self.buf[(self.head + i) % MAX_STDERR_LOGS].take()
                && entry.id < watermark
            {
                kept.push(entry);
            }
        }
        self.head = 0;
        self.count = 0;
        for entry in kept {
            self.buf[self.count] = Some(entry);
            self.count += 1;
        }
    }

    pub fn merge_with_core_logs(&self, core_logs: Vec<CoreLogEntry>) -> Vec<CoreLogEntry> {
        if self.count == 0 {
            return core_logs;
        }
        let mut merged = core_logs;
        merged.extend(self.snapshot());
        merged.sort_by(compare_log_entries);
        if merged.len() > MAX_RECENT_LOGS {
            merged.drain(0..(merged.len() - MAX_RECENT_LOGS));
        }
        merged
    }

    pub fn augment_stats(&self, stats: &mut CoreStatsSnapshot) {
        if self.count > 0
            && let Some(c) = stats.log_count
        {
            stats.log_count = Some((c + self.count).min(MAX_RECENT_LOGS));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_buffer_wraps_and_preserves_order_and_watermark() {
        let mut ring = StderrLogRing::new();
        for i in 0..250 {
            ring.record_at(format!("msg-{i}"), 1000 + i);
        }
        assert_eq!(ring.len(), MAX_STDERR_LOGS);
        let snap = ring.snapshot();
        assert_eq!(snap.first().unwrap().message, "msg-50");
        assert_eq!(snap.last().unwrap().message, "msg-249");
        assert_eq!(snap.last().unwrap().id, -250);

        let wm = ring.watermark();
        ring.record_at("after-clear", 2000);
        ring.clear_up_to(wm);
        let after = ring.snapshot();
        assert_eq!(after.len(), 1);
        assert_eq!(after[0].message, "after-clear");
    }

    #[test]
    fn deterministic_same_ms_ordering_between_core_and_stderr() {
        let mut ring = StderrLogRing::new();
        ring.record_at("stderr-1", 1000); // id -1
        ring.record_at("stderr-2", 1000); // id -2
        let core = vec![
            CoreLogEntry {
                id: 2,
                timestamp_ms: 1000,
                level: 2,
                message: "core-2".into(),
            },
            CoreLogEntry {
                id: 1,
                timestamp_ms: 1000,
                level: 2,
                message: "core-1".into(),
            },
        ];
        let merged = ring.merge_with_core_logs(core);
        let msgs: Vec<&str> = merged.iter().map(|e| e.message.as_str()).collect();
        assert_eq!(msgs, vec!["core-1", "core-2", "stderr-1", "stderr-2"]);
    }
}
