pub mod agent;
pub mod client;
pub mod endpoint;
pub mod guard;
pub mod methods;
pub mod models;
pub mod stderr_ring;

pub use client::{
    CoreClient, CoreClientConfig, CoreClientError, CoreResult, decode_backup_export_envelope,
    decode_policy_list_envelope, decode_state_snapshot_envelope,
};
pub use endpoint::{
    CachedBinaryHash, FreshnessReason, ServiceEndpointFile, ServiceEndpointFreshnessInput,
    ServiceEndpointFreshnessResult, binary_info_cached, is_service_endpoint_fresh,
    parse_loopback_port, sha256_file,
};
pub use guard::{
    SnapshotVersionGuard, VersionedPayloadMeta, extract_snapshot_meta, extract_status_meta,
};
pub use methods::{
    CoreEvent, CoreTransportMode, DEFAULT_RPC_TIMEOUT_MS, LONG_RUNNING_RPC_TIMEOUT_MS,
    UrlTestResultPayload, default_timeout_ms, is_reserved_desktop_method, rpc_method,
};
pub use models::*;
pub use stderr_ring::{MAX_RECENT_LOGS, MAX_STDERR_LOGS, StderrLogRing};
