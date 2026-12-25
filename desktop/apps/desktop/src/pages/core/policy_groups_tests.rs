use super::*;
use std::sync::mpsc;
use std::time::{Duration, Instant};

use crate::app_state::LaunchOptions;
use crate::commands::CommandBus;
use hacbox_core_client::ProxyGroup;
use hacbox_ui::{PaletteId, ResolvedAppearance};
use rune::{Env, Runtime};

fn fixture(profile_count: i64, group_count: i64) -> (HacAppState, mpsc::Receiver<AppCommand>) {
    let (tx, rx) = mpsc::channel();
    let mut state = HacAppState::new(
        CommandBus::new(tx),
        LaunchOptions::default(),
        String::new(),
        String::new(),
    );
    state.groups.push(ProxyGroup {
        id: 1,
        ..Default::default()
    });
    state.profiles = (1..=profile_count)
        .map(|id| ProxyProfile {
            id,
            group_id: 1,
            name: format!("Node-{id}"),
            protocol: "VLESS".into(),
            latency_ms: -1,
            ..Default::default()
        })
        .collect();
    state.policy_groups = (1..=group_count)
        .map(|id| PolicyGroup {
            id,
            tag: format!("Pool{id}"),
            group_type: "selector".into(),
            include_all_nodes: true,
            source_group_ids: vec![-1],
            include_regex: "^Node-".into(),
            exclude_regex: "-retired$".into(),
            ..Default::default()
        })
        .collect();
    (state, rx)
}

fn resolve(state: &HacAppState) -> Rc<Projection> {
    let scope = Scope::new(state);
    state
        .policy_projection
        .resolve(state, scope, scope.version(state))
}

fn members(state: &HacAppState) -> Vec<String> {
    let projection = resolve(state);
    assert_eq!(projection.sections.len(), 1);
    let section = &projection.sections[0];
    (0..section.count(state))
        .map(|index| section.member(state, index).unwrap().to_string())
        .collect()
}

#[test]
fn editor_preserves_node_scope_across_subscriptions() {
    use hacbox_core_client::RoutingRule;

    let (mut state, _rx) = fixture(2, 1);
    state.groups.push(ProxyGroup {
        id: 2,
        ..Default::default()
    });
    state.profiles[1].group_id = 2;
    let rules = [
        RoutingRule {
            id: 1,
            outbound: "Pool1".into(),
            ..Default::default()
        },
        RoutingRule {
            id: 2,
            outbound: "Pool1".into(),
            origin_group_id: Some(2),
            ..Default::default()
        },
    ];
    for (scope, ids, dynamic, expected) in [
        ("current_sub", vec![-1], true, vec!["node_1"]),
        ("all", vec![], true, vec!["node_1", "node_2"]),
        ("sub", vec![2], false, vec!["node_2"]),
        ("sub", vec![-1, 2], true, vec!["node_1", "node_2"]),
        ("manual", vec![], false, vec![]),
    ] {
        let group = &mut state.policy_groups[0];
        group.include_all_nodes = dynamic;
        group.source_group_ids = ids;
        let draft = PolicyGroupDraft::from_policy_group(group, &rules);
        assert_eq!(draft.node_source, scope);
        assert_eq!(draft.bound_rule_ids, [1]);
        (group.include_all_nodes, group.source_group_ids) = draft.sources().unwrap();
        assert_eq!(members(&state), expected);
    }
    let draft = PolicyGroupDraft {
        node_source: "sub".into(),
        include_all_nodes: true,
        ..Default::default()
    };
    assert!(draft.sources().is_none());

    state.policy_groups[0].member_refs = vec!["Node-2".into(), "node_2".into(), "node:1".into()];
    assert_eq!(members(&state), ["node_1"]);
}

#[test]
fn legacy_runtime_names_do_not_target_an_ambiguous_profile() {
    let (mut state, _rx) = fixture(2, 1);
    state.set_runtime_groups(vec![OutboundGroupSnapshot {
        tag: "Pool1".into(),
        all: vec!["Node-1".into()],
        ..Default::default()
    }]);
    assert_eq!(resolve(&state).profile(&state, "Node-1").unwrap().id, 1);
    state.profiles[1].name = "Node-1".into();
    assert!(resolve(&state).profile(&state, "Node-1").is_none());
    assert_eq!(resolve(&state).profile(&state, "node_2").unwrap().id, 2);
}

#[test]
fn offline_projection_matches_active_subscription_and_dynamic_filters() {
    let (mut state, _rx) = fixture(7, 1);
    state.groups.push(ProxyGroup {
        id: 2,
        import_mode: Some("FULL_CONFIG".into()),
        ..Default::default()
    });
    state.profiles[0].order_index = 1;
    state.profiles[2].group_id = 2;
    state.profiles[2].name = "Renamed".into();
    state.profiles[2]
        .config
        .extra
        .insert("sourceName".into(), "Node-3".into());
    state.profiles[3].protocol = "CUSTOM".into();
    state.profiles[4].name = "Node-5-retired".into();
    state.profiles[5].name = "Other".into();
    state.profiles[6].group_id = 2;
    state.policy_groups[0].member_refs = vec![
        "DIRECT".into(),
        "node:2".into(),
        "node:2".into(),
        "node:4".into(),
    ];
    assert_eq!(members(&state), ["direct", "node_2", "node_1"]);
    state.settings.selected_profile_id = 3;
    // A full subscription without owned selectors falls back to global ones.
    assert_eq!(members(&state), ["direct", "node_2", "node_7"]);
    state.policy_groups.push(PolicyGroup {
        id: 2,
        origin_group_id: Some(2),
        tag: "Pool1".into(),
        member_refs: vec![],
        ..state.policy_groups[0].clone()
    });
    assert_eq!(members(&state), ["node_3", "node_7"]);
    state.policy_groups[1].source_group_ids = vec![1];
    state.policy_groups[1].include_all_nodes = false;
    assert_eq!(members(&state), ["node_2", "node_1"]);
    state.policy_groups[1].exclude_regex = "[".into();
    assert!(members(&state).is_empty());
    state.settings.selected_profile_id = 1;
    assert_eq!(members(&state), ["direct", "node_2", "node_1"]);
}

#[test]
fn traffic_does_not_change_policy_versions_but_selection_and_latency_do() {
    let (mut state, _rx) = fixture(2, 1);
    let scope = Scope::new(&state);
    let projection = resolve(&state);
    let version = display_version(&state, scope);
    state.profiles[0].tx_bytes += 512;
    state.profiles[0].rx_bytes += 256;
    state.groups[0].upload_bytes += 512;
    state.groups[0].download_bytes += 256;
    state.stats.uplink_rate += 400;
    state.stats.downlink_rate += 200;
    assert_eq!(version, display_version(&state, scope));
    assert!(Rc::ptr_eq(&projection, &resolve(&state)));
    state.profiles[0].latency_ms = 10;
    assert_ne!(version, display_version(&state, scope));
    assert!(Rc::ptr_eq(&projection, &resolve(&state)));
    let mut group = OutboundGroupSnapshot {
        tag: "Pool1".into(),
        all: vec!["node_1".into()],
        ..Default::default()
    };
    state.set_runtime_groups(vec![group.clone()]);
    let runtime = resolve(&state);
    assert!(!Rc::ptr_eq(&runtime, &projection));
    let version = display_version(&state, scope);
    group.selected = "node_1".into();
    state.set_runtime_groups(vec![group.clone()]);
    let selected = display_version(&state, scope);
    assert_ne!(version, selected);
    group.chain = vec!["node_1".into()];
    state.set_runtime_groups(vec![group.clone()]);
    let chain = display_version(&state, scope);
    assert_ne!(selected, chain);
    group.delays = Some([("node_1".into(), 20)].into());
    state.set_runtime_groups(vec![group.clone()]);
    let delayed = display_version(&state, scope);
    assert_ne!(chain, delayed);
    state.apply_policy_latencies(&[(1, 56)].into());
    assert_eq!(state.runtime_groups.latest("node_1"), Some(56));
    assert_ne!(delayed, display_version(&state, scope));
    state.set_runtime_groups(vec![group]);
    assert_eq!(state.runtime_groups.latest("node_1"), None);
    assert_eq!(delayed, display_version(&state, scope));
    assert!(Rc::ptr_eq(&runtime, &resolve(&state)));
    state.profiles[0].name = "New".into();
    assert!(!Rc::ptr_eq(&runtime, &resolve(&state)));
}

fn view(state: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
    let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
    let mut layer = Vec::new();
    let body = view_policy_groups(state, &theme, state.strings(), cx, &mut layer);
    rune_kit::root(
        col()
            .key("policy-test-root")
            .w_full()
            .h_full()
            .padding(16.0)
            .fill(theme.tokens.page)
            .child(body),
        layer,
    )
}

fn assert_keyed(rt: &Runtime<HacAppState>) {
    let warnings = rt.key_warnings().unwrap();
    assert!(warnings.is_empty(), "{warnings:?}");
}

fn click(rt: &mut Runtime<HacAppState>, key: &str) {
    let (x, y) = rt.find(key).unwrap_or_else(|| panic!("missing {key}"));
    rt.pointer_down(x, y);
    rt.pointer_up(x, y);
    rt.frame(0.05);
    assert_keyed(rt);
}

#[test]
fn offline_group_probe_follows_only_scoped_filtered_leaves() {
    let (mut state, rx) = fixture(5, 3);
    state.groups[0].import_mode = Some("FULL_CONFIG".into());
    state.groups.push(ProxyGroup {
        id: 2,
        ..Default::default()
    });
    state.profiles[3].group_id = 2;
    state.profiles[4].protocol = "CUSTOM".into();
    for group in &mut state.policy_groups {
        group.origin_group_id = Some(1);
    }
    state.policy_groups[0].include_regex = "^Node-1$".into();
    state.policy_groups[0].member_refs = vec!["pg:Pool2".into(), "direct".into()];
    state.policy_groups[1].hidden = true;
    state.policy_groups[1].exclude_regex = "-3$".into();
    state.policy_groups[1].member_refs = vec!["pg:Pool1".into(), "block".into()];
    state.policy_groups[2].include_regex = "^missing".into();
    state.policy_groups.push(PolicyGroup {
        id: 4,
        tag: "Pool2".into(),
        member_refs: vec!["node:4".into()],
        ..Default::default()
    });
    let mut rt = Runtime::new(state, view, (1200.0, 760.0), Env::new(false, 1.0));
    rt.enable_key_warnings();
    rt.frame(0.0);
    click(&mut rt, "pg-test-Pool3");
    assert!(matches!(
        rx.try_recv(),
        Ok(AppCommand::ScheduleToastDismiss { .. })
    ));
    assert!(rx.try_recv().is_err());
    assert!(rt.state.testing_groups.is_empty());
    click(&mut rt, "pg-test-Pool1");
    assert!(
        matches!(rx.try_recv(), Ok(AppCommand::TestPolicyGroup { offline_ids: Some(ids), .. }) if ids == [1, 2])
    );
    assert_eq!(rt.state.testing_profile_ids, HashSet::from([1, 2]));
    assert!(rt.find("pg-testing-Pool1").is_some());
    assert!(rt.find("pg-spin-Pool1-1").is_some());
    assert_keyed(&rt);
}

#[test]
fn offline_titlebar_probe_uses_the_first_visible_policy_group() {
    let (mut state, rx) = fixture(3, 3);
    state.page = crate::app_state::NavPage::PolicyGroups;
    state.settings.policy_groups_enabled = Some(true);
    state.groups.push(ProxyGroup {
        id: 2,
        ..Default::default()
    });
    state.profiles[2].group_id = 2;
    state.policy_groups[0].hidden = true;
    state.policy_groups[1].order_index = 3;
    state.policy_groups[2].order_index = 1;
    state.policy_groups[2].include_regex = "^Node-2$".into();
    state.policy_groups[2].member_refs = vec!["node:3".into()];
    let mut rt = Runtime::new(
        state,
        crate::view_shell,
        (1200.0, 760.0),
        Env::new(false, 1.0),
    );
    rt.enable_key_warnings();
    rt.frame(0.0);
    click(&mut rt, "titlebar-proxies-test-all");
    assert!(matches!(rx.try_recv(), Ok(AppCommand::TestPolicyGroup {
        group_tag, offline_ids: Some(ids), ..
    }) if group_tag == "Pool3" && ids == [3, 2]));
    assert!(rt.find("pg-testing-Pool3").is_some());
    assert_eq!(rt.state.testing_profile_ids, HashSet::from([2, 3]));
    assert!(rx.try_recv().is_err());
}

#[test]
fn accordion_keeps_each_subscription_expansion_and_explicit_collapse() {
    let (mut state, _) = fixture(2, 2);
    state.groups[0].import_mode = Some("FULL_CONFIG".into());
    state.groups.push(ProxyGroup {
        id: 2,
        import_mode: Some("FULL_CONFIG".into()),
        ..Default::default()
    });
    state.profiles[1].group_id = 2;
    state.policy_groups[0].origin_group_id = Some(1);
    state.policy_groups[1].origin_group_id = Some(2);
    state.settings.selected_profile_id = 1;
    let mut rt = Runtime::new(state, view, (1200.0, 760.0), Env::new(false, 1.0));
    rt.enable_key_warnings();
    rt.frame(0.0);
    click(&mut rt, "pg-hdr-Pool1");
    assert!(rt.find("pg-cand-Pool1-node_1").is_none());
    rt.update(|s, _| s.settings.selected_profile_id = 2);
    rt.frame(0.05);
    assert!(rt.find("pg-cand-Pool2-node_2").is_some());
    rt.update(|s, _| s.policy_groups[1].tag = "Pool1".into());
    rt.frame(0.05);
    assert!(rt.find("pg-cand-Pool1-node_2").is_some());
    rt.update(|s, _| s.settings.selected_profile_id = 1);
    rt.frame(0.05);
    assert!(rt.find("pg-cand-Pool1-node_1").is_none());
    assert_keyed(&rt);
}

#[test]
fn light_candidate_uses_the_same_surface_as_the_header() {
    let (state, _) = fixture(2, 1);
    let mut rt = Runtime::new(state, view, (1200.0, 760.0), Env::new(false, 1.0));
    rt.frame(0.0);
    let mut surface = |key: &str| {
        let mut colors = std::collections::HashMap::new();
        let bytes = rt
            .capture_subtree_pixels(key)
            .expect("CPU card capture")
            .rgba();
        for pixel in bytes.as_chunks::<4>().0.iter().filter(|p| p[3] == 255) {
            *colors
                .entry([pixel[0], pixel[1], pixel[2]])
                .or_insert(0usize) += 1;
        }
        colors
            .into_iter()
            .max_by_key(|(_, count)| *count)
            .unwrap()
            .0
    };
    assert_eq!(surface("pg-cand-Pool1-node_2"), surface("pg-card-Pool1"));
}

#[test]
fn virtual_headers_menus_empty_state_and_canonical_node_selection() {
    let (mut state, rx) = fixture(2, 2);
    state.groups[0].import_mode = Some("FULL_CONFIG".into());
    state.policy_groups[0].origin_group_id = Some(1);
    state.policy_groups[1].origin_group_id = Some(1);
    state.policy_groups[1].include_regex = "^missing".into();
    let mut rt = Runtime::new(state, view, (1200.0, 760.0), Env::new(false, 1.0));
    rt.enable_key_warnings();
    rt.frame(0.0);
    assert_keyed(&rt);
    click(&mut rt, "pg-hdr-Pool2");
    assert!(rt.find("pg-empty-Pool2").is_some());
    click(&mut rt, "pg-hdr-Pool2");
    assert!(rt.find("pg-empty-Pool2").is_none());
    click(&mut rt, "pg-cand-Pool1-node_1");
    assert!(
        matches!(rx.try_recv(), Ok(AppCommand::SelectGroupMember {ref group_tag, ref target_tag, sub_group_id: 1}) if group_tag == "Pool1" && target_tag == "node_1")
    );
    rt.update(|s, _| s.policy_groups[0].selected = "node:1".into());
    rt.frame(0.05);
    assert_keyed(&rt);
    assert!(rt.find("pg-selected-Pool1-node_1").is_some());
    click(&mut rt, "pg-cand-more-Pool1-1");
    click(&mut rt, "pg-cand-test-1");
    assert!(matches!(rx.try_recv(), Ok(AppCommand::TestNode(1))));
    assert!(rt.find("pg-spin-Pool1-1").is_some());
    click(&mut rt, "pg-more-Pool1");
    assert!(rt.find("pg-menu-edit-1").is_some());
    click(&mut rt, "pg-menu-test-Pool1");
    assert!(matches!(
        rx.try_recv(),
        Ok(AppCommand::TestPolicyGroup { offline_ids: Some(ids), .. }) if ids == [1, 2]
    ));
    assert!(rt.find("pg-testing-Pool1").is_some());
    assert!(rt.find("pg-group-spin-Pool1").is_some());
    rt.capture_subtree_pixels("policy-test-root")
        .expect("CpuFirst::Only while testing");
    rt.update(|s, _| {
        s.testing_groups.clear();
        s.testing_profile_ids.clear();
        s.policy_groups[0].selected = "node:2".into();
    });
    rt.frame(0.05);
    assert_keyed(&rt);
    assert!(rt.find("pg-test-Pool1").is_some());
    assert!(rt.find("pg-spin-Pool1-1").is_none());
    click(&mut rt, "pg-hdr-Pool1");
    assert!(rt.find("pg-cand-Pool1-node_1").is_none());
    click(&mut rt, "pg-hdr-Pool1");
    assert!(rt.find("pg-cand-Pool1-node_1").is_some());
    rt.capture_subtree_pixels("policy-test-root")
        .expect("CpuFirst::Only during expansion");
}

fn mounted(rt: &Runtime<HacAppState>) -> (usize, usize) {
    let elements = rt.elements();
    let cards = elements
        .iter()
        .filter(|e| {
            e.key
                .as_deref()
                .is_some_and(|k| k.starts_with("pg-cand-Pool"))
        })
        .count();
    assert!((1..200).contains(&cards), "mounted {cards} cards");
    assert!(elements.len() < 3000, "mounted {} elements", elements.len());
    (cards, elements.len())
}

#[test]
fn policy_grid_1500_nodes_by_20_groups_mounts_only_visible_rows() {
    for online in [false, true] {
        check_large_grid(online);
    }
}

fn check_large_grid(online: bool) {
    let (mut state, rx) = fixture(1500, 20);
    if online {
        state.status.state = hacbox_core_client::CoreState::Running;
        let all: Vec<_> = state
            .profiles
            .iter()
            .map(|p| format!("node_{}", p.id))
            .collect();
        state.set_runtime_groups(
            state
                .policy_groups
                .iter()
                .map(|g| OutboundGroupSnapshot {
                    tag: g.tag.clone(),
                    selected: all[0].clone(),
                    resolved: all[0].clone(),
                    selectable: true,
                    delays: Some(all.iter().map(|t| (t.clone(), 42)).collect()),
                    all: all.clone(),
                    ..Default::default()
                })
                .collect(),
        );
    }
    state.expanded_policy_groups.insert(
        0,
        state
            .policy_groups
            .iter()
            .map(|pg| pg.tag.clone())
            .collect(),
    );
    state.testing_profile_ids.insert(1);
    let mut rt = Runtime::new(state, view, (1200.0, 760.0), Env::new(false, 1.0));
    rt.enable_key_warnings();
    rt.set_wheel_glide(false);
    let start = Instant::now();
    rt.frame(0.0);
    let first = start.elapsed();
    assert_keyed(&rt);
    let initial = mounted(&rt);
    assert!(rt.find("pg-spin-Pool1-1").is_some());
    rt.capture_subtree_pixels("policy-test-root")
        .expect("CpuFirst::Only");
    rt.update(|s, _| {
        s.profiles[0].tx_bytes += 100;
        s.profiles[0].rx_bytes += 20;
    });
    rt.frame(0.04);
    assert_keyed(&rt);
    if online {
        rt.update(|s, _| {
            s.testing_profile_ids.clear();
            s.apply_policy_latencies(&[(1, 33)].into());
        });
        rt.frame(0.04);
        assert_keyed(&rt);
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.key.as_deref() == Some("pg-delay-Pool1-node_1")
                    && e.text.as_deref().is_some_and(|t| t.contains("33")))
        );
    }
    let max = rt.scroll_max_f64("policy-groups-scroll").unwrap().1;
    assert!(max > 500_000.0, "expected 30,000 cards, max scroll {max}");
    let mut worst = initial;
    let mut samples = Vec::new();
    for _ in 0..12 {
        let start = Instant::now();
        rt.wheel(540.0, 320.0, -512.0);
        rt.frame(1.0 / 60.0);
        samples.push(start.elapsed());
        assert_keyed(&rt);
        let (cards, elements) = mounted(&rt);
        worst = (worst.0.max(cards), worst.1.max(elements));
    }
    let offset = rt.scroll_offset_f64("policy-groups-scroll").unwrap().1;
    assert!(offset > 1500.0, "wheel did not scroll: {offset}");
    assert!(rt.find("pg-cand-Pool1-node_1").is_none());
    rt.update(|_, tx| tx.scroll_to_bottom_instant("policy-groups-scroll"));
    rt.frame(1.0 / 60.0);
    assert_keyed(&rt);
    let (cards, elements) = mounted(&rt);
    worst = (worst.0.max(cards), worst.1.max(elements));
    click(&mut rt, "pg-cand-Pool20-node_1500");
    assert!(
        matches!(rx.try_recv(), Ok(AppCommand::SelectGroupMember { ref group_tag, ref target_tag, .. })
        if group_tag == "Pool20" && target_tag == "node_1500")
    );
    rt.capture_subtree_pixels("policy-test-root")
        .expect("CpuFirst::Only after scroll");
    samples.sort();
    let median = samples[samples.len() / 2];
    println!(
        "pg bench 1500x20 online={online} first={first:?} scroll median={median:?} initial={initial:?} max={worst:?} offset={offset}"
    );
    // Bound pathological regressions without pinning CI to a particular CPU.
    assert!(first < Duration::from_secs(10));
    assert!(median < Duration::from_secs(1));
}

#[test]
fn header_is_full_height_clickable_and_omits_chain_arrow_and_aligns_cards() {
    let (mut state, rx) = fixture(2, 0);
    state.status.state = hacbox_core_client::CoreState::Running;
    state.profiles[0].name = "[东京] VMess".into();
    state.profiles[0].protocol = "VMESS".into();
    state.profiles[1].name = "[美国] SS".into();
    state.profiles[1].protocol = "SHADOWSOCKS".into();
    state.profiles[1].latency_ms = 0; // timeout
    state.set_runtime_groups(vec![
        OutboundGroupSnapshot {
            tag: "主选择".into(),
            group_type: "selector".into(),
            selected: "自动优选".into(),
            resolved: "node_1".into(),
            chain: vec!["自动优选".into(), "node_1".into()],
            delay_ms: 120,
            selectable: true,
            all: vec!["自动优选".into(), "node_1".into(), "node_2".into()],
            delays: Some([("node_1".into(), 120), ("node_2".into(), 0)].into()),
        },
        OutboundGroupSnapshot {
            tag: "自动优选".into(),
            group_type: "urltest".into(),
            selected: "node_1".into(),
            resolved: "node_1".into(),
            chain: vec!["node_1".into()],
            delay_ms: 120,
            selectable: false,
            all: vec!["node_1".into(), "node_2".into()],
            delays: Some([("node_1".into(), 120), ("node_2".into(), 0)].into()),
        },
    ]);

    let mut rt = Runtime::new(state, view, (1200.0, 760.0), Env::new(false, 1.0));
    rt.enable_key_warnings();
    rt.frame(0.0);
    assert_keyed(&rt);

    // Item 3: Header subtitle shows ONLY direct selection ("自动优选"), zero "→" arrows!
    let chain_el = rt
        .elements()
        .into_iter()
        .find(|e| e.key.as_deref() == Some("pg-chain-主选择"))
        .expect("pg-chain-主选择");
    assert_eq!(chain_el.text.as_deref(), Some("自动优选"));
    assert!(!chain_el.text.unwrap_or_default().contains('→'));

    // Item 2: Header trigger covers full 58px height and left padding — top-edge & bottom-edge clicks work on 1st click!
    let hdr_rect = rt
        .elements()
        .into_iter()
        .find(|e| e.key.as_deref() == Some("pg-hdr-自动优选"))
        .expect("pg-hdr-自动优选")
        .rect;
    assert!(
        hdr_rect[3] >= HEADER_H - 1.0,
        "header trigger height must fill HEADER_H ({HEADER_H}), got {}",
        hdr_rect[3]
    );
    // Click near top-left edge (x + 6, y + 4) — previously dead zone!
    rt.pointer_down(hdr_rect[0] + 6.0, hdr_rect[1] + 4.0);
    rt.pointer_up(hdr_rect[0] + 6.0, hdr_rect[1] + 4.0);
    rt.frame(0.05);
    assert!(rt.find("pg-cand-自动优选-node_1").is_some());
    // Click near bottom edge (x + 6, y + height - 4) to collapse on 1st click!
    rt.pointer_down(hdr_rect[0] + 6.0, hdr_rect[1] + hdr_rect[3] - 4.0);
    rt.pointer_up(hdr_rect[0] + 6.0, hdr_rect[1] + hdr_rect[3] - 4.0);
    rt.frame(0.05);
    assert!(rt.find("pg-cand-自动优选-node_1").is_none());

    // Item 5a: Single-node latency button on policy candidate card triggers TestNode
    click(&mut rt, "pg-ping-主选择-1");
    assert!(matches!(rx.try_recv(), Ok(AppCommand::TestNode(1))));
    // Timeout latency uses muted text_faint (NOT bright red)
    let theme = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
    let (_, timeout_color) = candidate_latency_display(&theme, 0, false, "超时", true);
    assert_eq!(timeout_color, theme.tokens.text_faint);
}

#[test]
fn policy_and_node_modals_render_visible_checkbox_labels_and_group_picker() {
    use crate::app_state::NodeEditorDraft;
    use hacbox_core_client::RoutingRule;

    let (mut state, _rx) = fixture(2, 1);
    state.page = crate::app_state::NavPage::PolicyGroups;
    state.groups[0].name = "Own".into();
    state.groups.push(ProxyGroup {
        id: 2,
        name: "Backup".into(),
        ..Default::default()
    });
    state.profiles[0].name = "🇸🇬 [新加坡] VLESS".into();
    state.rules = vec![
        RoutingRule {
            id: 10,
            name: "国内直连".into(),
            rule_sets: "geosite-cn".into(),
            outbound: "direct".into(),
            ..Default::default()
        },
        RoutingRule {
            id: 11,
            name: "AI 规则".into(),
            domains: "openai.com".into(),
            outbound: "pg:🇲🇽 AI 服务".into(),
            ..Default::default()
        },
    ];
    let mut draft = PolicyGroupDraft::from_policy_group(&state.policy_groups[0], &state.rules);
    draft.sub_view = 2; // Bind Routing Rules
    state.open_policy_group_editor(draft);

    let mut rt = Runtime::new(
        state,
        crate::view_shell,
        (1200.0, 760.0),
        Env::new(false, 1.0),
    );
    rt.enable_key_warnings();
    rt.frame(0.0);

    // Item 4: Rule names, match previews, and localized outbound labels are visibly rendered!
    let texts: Vec<String> = rt.elements().into_iter().filter_map(|e| e.text).collect();
    assert!(
        texts.iter().any(|t| t == "国内直连"),
        "missing rule name '国内直连' in {texts:?}"
    );
    assert!(
        texts.iter().any(|t| t == "AI 规则"),
        "missing rule name 'AI 规则' in {texts:?}"
    );
    assert!(
        texts.iter().any(|t| t == "AI 服务"),
        "expected clean outbound pill 'AI 服务', got {texts:?}"
    );
    assert!(
        !texts.iter().any(|t| t.starts_with("pg:") || t == "direct"),
        "raw outbound tokens leaked into UI: {texts:?}"
    );
    // Clicking the whole row toggles bound_rule_ids
    click(&mut rt, "modal-pg-bind-rule-10");
    if let crate::app_state::ActiveModal::PolicyGroupEditor(ref d) = rt.state.modal {
        assert!(d.bound_rule_ids.contains(&10));
    } else {
        panic!("expected PolicyGroupEditor modal");
    }

    // Sub-view 1: Select/Pinned Nodes renders visible node names!
    rt.update(|s, _| {
        if let crate::app_state::ActiveModal::PolicyGroupEditor(ref mut d) = s.modal {
            d.sub_view = 1;
        }
    });
    rt.frame(0.05);
    assert!(
        rt.elements()
            .iter()
            .any(|e| e.text.as_deref() == Some("[新加坡] VLESS"))
    );
    assert!(
        rt.elements()
            .iter()
            .any(|e| e.key.as_deref() == Some("modal-pg-pick-node-1")
                && e.label.as_deref() == Some("🇸🇬 [新加坡] VLESS"))
    );
    click(&mut rt, "modal-pg-pick-node-1");
    if let crate::app_state::ActiveModal::PolicyGroupEditor(ref d) = rt.state.modal {
        assert!(d.member_refs.contains(&"node:1".to_string()));
    }

    // Item 6: NodeEditor modal exposes Target Group selector
    rt.update(|s, _| {
        s.open_node_editor(NodeEditorDraft {
            group_id: 1,
            protocol: "VLESS".into(),
            server_port: "443".into(),
            ..Default::default()
        });
    });
    rt.frame(0.05);
    assert!(rt.find("modal-node-group-select").is_some());
}

#[test]
fn policy_draft_round_trips_mcp_members_and_does_not_rebind_generic_routes() {
    use hacbox_core_client::RoutingRule;
    let pg = PolicyGroup {
        id: 7,
        tag: "PROXY".into(),
        member_refs: ["DIRECT", "direct", "REJECT", "Block", "pg:Pool"]
            .map(str::to_owned)
            .to_vec(),
        ..Default::default()
    };
    let rules: Vec<_> = ["PROXY", "pg:PROXY", "node:42"]
        .into_iter()
        .enumerate()
        .map(|(i, r)| RoutingRule {
            id: i as i64 + 1,
            outbound: r.into(),
            ..Default::default()
        })
        .collect();
    let mut draft = PolicyGroupDraft::from_policy_group(&pg, &rules);
    assert_eq!(draft.member_refs, ["direct", "block", "pg:Pool"]);
    assert_eq!(draft.bound_rule_ids, [2]);
    assert!(draft.rule_edits().is_empty());
    draft.bound_rule_ids = vec![1];
    let edits = draft.rule_edits();
    assert_eq!(edits.len(), 2);
    assert!(edits[0].bind);
    assert_eq!(edits[0].expected_outbound, "PROXY");
    assert_eq!(edits[0].profile_id, "default");
    assert!(!edits[1].bind);
    draft.member_refs.clear();
    assert!(!draft.can_save());
}
