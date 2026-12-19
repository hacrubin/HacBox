use std::collections::{HashSet, VecDeque};

use crate::models::{CoreStatus, StateSnapshot};

const MAX_RETIRED_INSTANCES: usize = 32;

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct VersionedPayloadMeta {
    pub revision: i64,
    pub instance_id: String,
}

pub fn extract_status_meta(status: Option<&CoreStatus>) -> VersionedPayloadMeta {
    let revision = status
        .and_then(|s| s.status_revision)
        .filter(|&r| r > 0)
        .unwrap_or(0);
    let instance_id = status
        .and_then(|s| s.server_instance_id.as_deref())
        .unwrap_or("")
        .to_string();
    VersionedPayloadMeta {
        revision,
        instance_id,
    }
}

pub fn extract_snapshot_meta(snapshot: Option<&StateSnapshot>) -> VersionedPayloadMeta {
    let snap_rev = snapshot
        .and_then(|s| s.snapshot_revision)
        .filter(|&r| r > 0)
        .unwrap_or(0);
    let status_rev = snapshot
        .and_then(|s| s.status.status_revision)
        .filter(|&r| r > 0)
        .unwrap_or(0);
    let revision = snap_rev.max(status_rev);
    let instance_id = snapshot
        .and_then(|s| {
            s.server_instance_id
                .as_deref()
                .filter(|id| !id.is_empty())
                .or_else(|| {
                    s.status
                        .server_instance_id
                        .as_deref()
                        .filter(|id| !id.is_empty())
                })
        })
        .unwrap_or("")
        .to_string();
    VersionedPayloadMeta {
        revision,
        instance_id,
    }
}

/// Exact monotonic version & daemon-instance guard matching `desktop/src/shared/types.ts`.
///
/// Prevents out-of-order snapshots, pre-transition unversioned bootstraps, and late
/// packets from retired daemon instances from regressing UI/tray state, while preserving
/// transient reconnects (`A -> B -> A`) where the original service instance returns.
#[derive(Debug, Clone, Default)]
pub struct SnapshotVersionGuard {
    last_revision: i64,
    has_seen_versioned: bool,
    last_instance_id: String,
    previous_instance_id: String,
    retired_order: VecDeque<String>,
    retired_set: HashSet<String>,
}

impl SnapshotVersionGuard {
    pub fn new() -> Self {
        Self::default()
    }

    fn retire_instance(&mut self, instance_id: &str) {
        if instance_id.is_empty() {
            return;
        }
        if self.retired_set.insert(instance_id.to_string()) {
            self.retired_order.push_back(instance_id.to_string());
        }
        while self.retired_set.len() > MAX_RETIRED_INSTANCES {
            if let Some(oldest) = self.retired_order.pop_front() {
                self.retired_set.remove(&oldest);
            } else {
                break;
            }
        }
    }

    /// Resets revision state across transport reconnects without permanently retiring
    /// `last_instance_id` (the same Windows/Linux background service may still be alive
    /// after a transient fallback). Only retires `previous_instance_id` once a DIFFERENT
    /// `instance_id` proves replacement on the new connection.
    pub fn reset(&mut self) {
        if !self.last_instance_id.is_empty() {
            self.previous_instance_id = std::mem::take(&mut self.last_instance_id);
        }
        self.retired_set.clear();
        self.retired_order.clear();
        self.last_revision = 0;
        self.has_seen_versioned = false;
    }

    pub fn accept(&mut self, meta: &VersionedPayloadMeta) -> bool {
        let revision = meta.revision;
        let instance_id = meta.instance_id.as_str();

        if !instance_id.is_empty() && self.retired_set.contains(instance_id) {
            return false;
        }
        if !instance_id.is_empty() && !self.previous_instance_id.is_empty() {
            let prev = std::mem::take(&mut self.previous_instance_id);
            if instance_id != prev {
                self.retire_instance(&prev);
            }
        }
        if !instance_id.is_empty()
            && !self.last_instance_id.is_empty()
            && instance_id != self.last_instance_id
        {
            let old = std::mem::take(&mut self.last_instance_id);
            self.retire_instance(&old);
            self.last_instance_id = instance_id.to_string();
            self.last_revision = revision;
            self.has_seen_versioned = revision > 0;
            return true;
        }
        if !instance_id.is_empty() && self.last_instance_id.is_empty() {
            self.last_instance_id = instance_id.to_string();
        }
        if revision <= 0 {
            return !self.has_seen_versioned;
        }
        if self.has_seen_versioned && revision < self.last_revision {
            return false;
        }
        self.has_seen_versioned = true;
        if revision > self.last_revision {
            self.last_revision = revision;
        }
        true
    }

    pub fn accept_status(&mut self, status: Option<&CoreStatus>) -> bool {
        self.accept(&extract_status_meta(status))
    }

    pub fn accept_snapshot(&mut self, snapshot: Option<&StateSnapshot>) -> bool {
        self.accept(&extract_snapshot_meta(snapshot))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_stale_revisions_and_unversioned_after_versioned() {
        let mut g = SnapshotVersionGuard::new();
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 0,
            instance_id: String::new(),
        }));
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 5,
            instance_id: "inst-a".into(),
        }));
        assert!(!g.accept(&VersionedPayloadMeta {
            revision: 4,
            instance_id: "inst-a".into(),
        }));
        assert!(!g.accept(&VersionedPayloadMeta {
            revision: 0,
            instance_id: "inst-a".into(),
        }));
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 5,
            instance_id: "inst-a".into(),
        }));
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 6,
            instance_id: "inst-a".into(),
        }));
    }

    #[test]
    fn retires_replaced_instance_but_allows_transient_reconnect_a_b_a() {
        let mut g = SnapshotVersionGuard::new();
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 10,
            instance_id: "inst-a".into(),
        }));
        // Switch on live connection retires inst-a
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 1,
            instance_id: "inst-b".into(),
        }));
        assert!(!g.accept(&VersionedPayloadMeta {
            revision: 11,
            instance_id: "inst-a".into(),
        }));

        // After reconnect reset, returning to inst-a is allowed again
        g.reset();
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 12,
            instance_id: "inst-a".into(),
        }));
        // And inst-b (previous_instance_id) is now retired once inst-a proved replacement
        assert!(!g.accept(&VersionedPayloadMeta {
            revision: 2,
            instance_id: "inst-b".into(),
        }));
    }

    #[test]
    fn evicts_oldest_retired_instance_beyond_cap() {
        let mut g = SnapshotVersionGuard::new();
        assert!(g.accept(&VersionedPayloadMeta {
            revision: 1,
            instance_id: "inst-0".into(),
        }));
        for i in 1..=35 {
            assert!(g.accept(&VersionedPayloadMeta {
                revision: 1,
                instance_id: format!("inst-{i}"),
            }));
        }
        // inst-0 was evicted beyond MAX_RETIRED_INSTANCES (32), while inst-34 is still retired
        assert!(!g.accept(&VersionedPayloadMeta {
            revision: 2,
            instance_id: "inst-34".into(),
        }));
    }
}
