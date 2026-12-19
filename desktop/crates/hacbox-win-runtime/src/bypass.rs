use std::collections::HashSet;

use hacbox_core_client::{RoutingRule, StateSnapshot};

const MAX_BYPASS_ENTRIES: usize = 64;

/// Resolves the active ordered routing rule list for the snapshot's selected profile/group.
/// Exact Rust port of `resolveActiveScopedRules` in `desktop/src/main/sysproxy.ts`.
pub fn resolve_active_scoped_rules(snap: &StateSnapshot) -> Vec<RoutingRule> {
    let all = &snap.rules;
    if all.is_empty() {
        return Vec::new();
    }
    let settings = &snap.settings;
    let groups = &snap.groups;
    let profiles = &snap.profiles;
    let routing_profiles = snap.routing_profiles.as_deref().unwrap_or(&[]);

    let mut active_group_id: i64 = 0;
    if settings.selected_profile_id != 0
        && let Some(sel) = profiles
            .iter()
            .find(|p| p.id == settings.selected_profile_id)
        && sel.group_id != 0
        && groups.iter().any(|g| g.id == sel.group_id)
    {
        active_group_id = sel.group_id;
    }
    if active_group_id == 0
        && settings.selected_group_id != 0
        && groups.iter().any(|g| g.id == settings.selected_group_id)
    {
        active_group_id = settings.selected_group_id;
    }
    if active_group_id == 0
        && let Some(first) = groups.first()
    {
        active_group_id = first.id;
    }

    let active_group = groups.iter().find(|g| g.id == active_group_id);
    if settings.policy_groups_enabled.unwrap_or(false)
        && let Some(group) = active_group
        && group
            .import_mode
            .as_deref()
            .unwrap_or("")
            .eq_ignore_ascii_case("FULL_CONFIG")
    {
        let owned: Vec<RoutingRule> = all
            .iter()
            .filter(|r| r.origin_group_id.unwrap_or(0) == group.id)
            .cloned()
            .collect();
        if !owned.is_empty() {
            return owned;
        }
    }

    let known_profile_ids: HashSet<&str> = routing_profiles
        .iter()
        .map(|rp| rp.id.trim())
        .filter(|id| !id.is_empty())
        .collect();
    let bound_id = active_group
        .and_then(|g| g.routing_profile_id.as_deref())
        .map(str::trim)
        .unwrap_or("");
    let global_id = settings
        .active_routing_profile_id
        .as_deref()
        .map(str::trim)
        .unwrap_or("");

    let target_profile_id = if !bound_id.is_empty()
        && (known_profile_ids.is_empty() || known_profile_ids.contains(bound_id))
    {
        bound_id
    } else if !global_id.is_empty()
        && (known_profile_ids.is_empty() || known_profile_ids.contains(global_id))
    {
        global_id
    } else {
        "default"
    };

    let mut scoped: Vec<RoutingRule> = all
        .iter()
        .filter(|r| {
            let pid = r
                .profile_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("default");
            r.origin_group_id.unwrap_or(0) == 0 && pid == target_profile_id
        })
        .cloned()
        .collect();
    scoped.sort_by(|a, b| {
        a.order_index
            .cmp(&b.order_index)
            .then_with(|| a.id.cmp(&b.id))
    });
    scoped
}

fn has_non_domain_matchers(r: &RoutingRule) -> bool {
    !r.rule_sets.trim().is_empty()
        || !r.ports.trim().is_empty()
        || !r.network.trim().is_empty()
        || !r.ip_cidrs.trim().is_empty()
        || !r.packages.as_deref().unwrap_or("").trim().is_empty()
        || !r.process_names.trim().is_empty()
        || !r.process_paths.trim().is_empty()
        || !r.process_path_regexes.trim().is_empty()
}

fn split_tokens(raw: &str) -> Vec<&str> {
    raw.split([',', ';', '\r', '\n'])
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect()
}

/// Extracts the semicolon-delimited `--sysproxy-bypass` argument from a `StateSnapshot`.
/// Exact Rust port of `extractDirectBypassArg` in `desktop/src/main/sysproxy.ts`.
pub fn extract_direct_bypass_arg(snap: &StateSnapshot) -> String {
    let mode = if snap.settings.outbound_mode.trim().is_empty() {
        "RULE"
    } else {
        snap.settings.outbound_mode.trim()
    };
    if !mode.eq_ignore_ascii_case("RULE") {
        return String::new();
    }
    if let Some(effective) = snap.effective_sys_proxy_bypass.as_ref() {
        return effective
            .iter()
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join(";");
    }

    let rules = resolve_active_scoped_rules(snap);
    if rules.is_empty() {
        return String::new();
    }

    let mut shadowed_exact: HashSet<String> = HashSet::new();
    let mut shadowed_suffixes: Vec<String> = Vec::new();
    let mut shadowed_keywords: Vec<String> = Vec::new();

    let is_shadowed =
        |host: &str, exact: &HashSet<String>, suffixes: &[String], keywords: &[String]| -> bool {
            let h = host.trim().trim_start_matches('.').to_ascii_lowercase();
            if h.is_empty() {
                return true;
            }
            if exact.contains(&h) {
                return true;
            }
            for sfx in suffixes {
                if h == *sfx || h.ends_with(&format!(".{sfx}")) {
                    return true;
                }
            }
            for kw in keywords {
                if h.contains(kw.as_str()) {
                    return true;
                }
            }
            false
        };

    let mut seen: HashSet<String> = HashSet::new();
    let mut out: Vec<String> = Vec::new();
    let mut add = |raw: &str| {
        let clean = raw.trim().trim_start_matches('.');
        if clean.is_empty() {
            return;
        }
        let key = clean.to_ascii_lowercase();
        if seen.contains(&key) || out.len() >= MAX_BYPASS_ENTRIES {
            return;
        }
        seen.insert(key);
        out.push(clean.to_string());
    };

    for r in &rules {
        if !r.enabled {
            continue;
        }
        if !r.outbound.trim().eq_ignore_ascii_case("direct") {
            if has_non_domain_matchers(r) {
                break;
            }
            for d in split_tokens(&r.domains) {
                let clean = d.trim_start_matches('.').to_ascii_lowercase();
                if !clean.is_empty() {
                    shadowed_exact.insert(clean);
                }
            }
            for s in split_tokens(&r.domain_suffixes) {
                let clean = s.trim_start_matches('.').to_ascii_lowercase();
                if !clean.is_empty() {
                    shadowed_suffixes.push(clean);
                }
            }
            for kw in split_tokens(&r.domain_keywords) {
                let clean = kw.to_ascii_lowercase();
                if !clean.is_empty() {
                    shadowed_keywords.push(clean);
                }
            }
            continue;
        }
        if r.origin_group_id.unwrap_or(0) != 0 || has_non_domain_matchers(r) {
            continue;
        }
        for d in split_tokens(&r.domains) {
            let clean = d.trim_start_matches('.');
            if !clean.is_empty()
                && !is_shadowed(
                    clean,
                    &shadowed_exact,
                    &shadowed_suffixes,
                    &shadowed_keywords,
                )
            {
                add(clean);
            }
        }
        for s in split_tokens(&r.domain_suffixes) {
            let clean = s.trim_start_matches('.');
            if clean.is_empty()
                || is_shadowed(
                    clean,
                    &shadowed_exact,
                    &shadowed_suffixes,
                    &shadowed_keywords,
                )
            {
                continue;
            }
            if !shadowed_keywords.is_empty() {
                continue;
            }
            let lc = clean.to_ascii_lowercase();
            let sub_shadowed = shadowed_exact
                .iter()
                .any(|ex| ex == &lc || ex.ends_with(&format!(".{lc}")))
                || shadowed_suffixes
                    .iter()
                    .any(|sfx| sfx == &lc || sfx.ends_with(&format!(".{lc}")));
            if !sub_shadowed {
                add(clean);
                add(&format!("*.{clean}"));
            }
        }
    }

    out.join(";")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prefers_effective_sysproxy_bypass_in_rule_mode() {
        let mut snap = StateSnapshot::default();
        snap.settings.outbound_mode = "RULE".into();
        snap.effective_sys_proxy_bypass =
            Some(vec![" local.example ".into(), "intranet.corp".into()]);
        assert_eq!(
            extract_direct_bypass_arg(&snap),
            "local.example;intranet.corp"
        );

        snap.settings.outbound_mode = "GLOBAL".into();
        assert_eq!(extract_direct_bypass_arg(&snap), "");
    }

    #[test]
    fn stops_on_earlier_non_direct_matcher_and_shadows_domains() {
        let mut snap = StateSnapshot::default();
        snap.settings.outbound_mode = "RULE".into();
        snap.rules = vec![
            RoutingRule {
                id: 1,
                enabled: true,
                order_index: 1,
                domains: "blocked.example.com".into(),
                outbound: "proxy".into(),
                ..Default::default()
            },
            RoutingRule {
                id: 2,
                enabled: true,
                order_index: 2,
                domains: "blocked.example.com,ok.example.com".into(),
                domain_suffixes: ".safe.local".into(),
                outbound: "direct".into(),
                ..Default::default()
            },
            RoutingRule {
                id: 3,
                enabled: true,
                order_index: 3,
                rule_sets: "geosite-geolocation-!cn".into(),
                outbound: "proxy".into(),
                ..Default::default()
            },
            RoutingRule {
                id: 4,
                enabled: true,
                order_index: 4,
                domains: "after-barrier.example.com".into(),
                outbound: "direct".into(),
                ..Default::default()
            },
        ];
        assert_eq!(
            extract_direct_bypass_arg(&snap),
            "ok.example.com;safe.local;*.safe.local"
        );
    }
}
