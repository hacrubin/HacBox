//! The virtual row closures retain indices and tags only. Selections, timings and
//! testing state are read from the current snapshot when a row enters the viewport.
use std::cell::{OnceCell, RefCell};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::hash::{DefaultHasher, Hash, Hasher};
use std::ops::Deref;
use std::rc::Rc;

use hacbox_core_client::{OutboundGroupSnapshot, PolicyGroup, ProxyProfile};
use regex::Regex;

use crate::app_state::HacAppState;

/// Runtime snapshots are immutable. Hash the expanded member and delay tables
/// only on the first paint of a new snapshot, never on a scroll or stats tick.
#[derive(Default)]
pub(crate) struct RuntimeGroups {
    groups: Vec<OutboundGroupSnapshot>,
    versions: OnceCell<(u64, u64)>,
    // Probes arrive ahead of the next snapshot and supersede its old delays.
    pending: BTreeMap<i64, i64>,
}

impl From<Vec<OutboundGroupSnapshot>> for RuntimeGroups {
    fn from(groups: Vec<OutboundGroupSnapshot>) -> Self {
        Self {
            groups,
            ..Default::default()
        }
    }
}

impl Deref for RuntimeGroups {
    type Target = [OutboundGroupSnapshot];

    fn deref(&self) -> &Self::Target {
        &self.groups
    }
}

impl RuntimeGroups {
    fn versions(&self) -> (u64, u64) {
        *self.versions.get_or_init(|| {
            let mut members = DefaultHasher::new();
            let mut display = DefaultHasher::new();
            for rt in &self.groups {
                rt.tag.hash(&mut members);
                rt.all.hash(&mut members);
                rt.group_type.hash(&mut display);
                rt.selected.hash(&mut display);
                rt.resolved.hash(&mut display);
                rt.chain.hash(&mut display);
                rt.selectable.hash(&mut display);
                rt.delay_ms.hash(&mut display);
                rt.delays.hash(&mut display);
            }
            (members.finish(), display.finish())
        })
    }

    pub(super) fn hash_display(&self, h: &mut DefaultHasher) {
        self.versions().1.hash(h);
        self.pending.hash(h);
    }

    pub(super) fn latest(&self, tag: &str) -> Option<i64> {
        self.pending.get(&node_id(tag)?).copied()
    }

    pub(crate) fn update_delays(&mut self, latencies: &HashMap<i64, i64>) {
        if !self.is_empty() {
            self.pending.extend(latencies);
        }
    }
}

#[derive(Default)]
pub(crate) struct PolicyProjectionCache(RefCell<Option<(u64, Rc<Projection>)>>);

impl PolicyProjectionCache {
    pub(super) fn resolve(
        &self,
        state: &HacAppState,
        scope: Scope,
        version: u64,
    ) -> Rc<Projection> {
        if let Some((prev, projection)) = &*self.0.borrow()
            && *prev == version
        {
            return Rc::clone(projection);
        }
        let result = Rc::new(Projection::new(state, scope));
        self.0.replace(Some((version, Rc::clone(&result))));
        result
    }
}

#[derive(Clone, Copy, Hash)]
pub(super) struct Scope {
    active: i64,
    pub(super) origin: i64,
}

impl Scope {
    pub(super) fn new(state: &HacAppState) -> Self {
        let active = state.active_outbound_group_id();
        Self {
            active,
            origin: state.policy_origin_for_group(active).unwrap_or_default(),
        }
    }

    pub(super) fn contains(self, pg: &PolicyGroup) -> bool {
        pg.origin_group_id.unwrap_or(0) == self.origin
    }

    /// Hash the order and membership separately from paint-only data. Moving a
    /// row changes its index hint, even if the set of visible keys is unchanged.
    pub(super) fn version(self, state: &HacAppState) -> u64 {
        let mut h = DefaultHasher::new();
        self.hash(&mut h);
        for (idx, pg) in state
            .policy_groups
            .iter()
            .enumerate()
            .filter(|(_, g)| self.contains(g))
        {
            idx.hash(&mut h);
            pg.id.hash(&mut h);
            pg.tag.hash(&mut h);
            pg.order_index.hash(&mut h);
            pg.hidden.hash(&mut h);
            pg.member_refs.hash(&mut h);
            pg.include_all_nodes.hash(&mut h);
            pg.source_group_ids.hash(&mut h);
            pg.include_regex.hash(&mut h);
            pg.exclude_regex.hash(&mut h);
        }
        state.runtime_groups.versions().0.hash(&mut h);
        for p in &state.profiles {
            p.id.hash(&mut h);
            p.group_id.hash(&mut h);
            p.order_index.hash(&mut h);
            p.name.hash(&mut h);
            protocol(p).hash(&mut h);
            if self.origin > 0 {
                source_name(p).hash(&mut h);
            }
        }
        h.finish()
    }
}

pub(super) fn protocol(p: &ProxyProfile) -> &str {
    if p.protocol.trim().is_empty() {
        p.config.protocol.trim()
    } else {
        p.protocol.trim()
    }
}

fn source_name(p: &ProxyProfile) -> &str {
    p.config
        .extra
        .get("sourceName")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(&p.name)
}

pub(super) fn node_id(tag: &str) -> Option<i64> {
    tag.strip_prefix("node_")
        .or_else(|| tag.strip_prefix("node:"))?
        .trim()
        .parse()
        .ok()
}

pub(super) fn group_ref(tag: &str) -> &str {
    tag.strip_prefix("pg:").unwrap_or(tag).trim()
}

pub(super) struct Section {
    pub tag: String,
    config: Option<usize>,
    runtime: Option<usize>,
    // A node shared across several groups retains a single canonical tag.
    offline: Vec<Rc<str>>,
}

impl Section {
    pub fn config<'a>(&self, state: &'a HacAppState) -> Option<&'a PolicyGroup> {
        self.config
            .and_then(|i| state.policy_groups.get(i))
            .filter(|g| g.tag == self.tag)
    }

    pub fn runtime<'a>(&self, state: &'a HacAppState) -> Option<&'a OutboundGroupSnapshot> {
        self.runtime
            .and_then(|i| state.runtime_groups.get(i))
            .filter(|g| g.tag == self.tag)
    }

    pub fn count(&self, state: &HacAppState) -> usize {
        self.runtime(state)
            .map_or(self.offline.len(), |g| g.all.len())
    }

    pub fn member<'a>(&'a self, state: &'a HacAppState, index: usize) -> Option<&'a str> {
        if let Some(rt) = self.runtime(state) {
            rt.all.get(index).map(String::as_str)
        } else {
            self.offline.get(index).map(AsRef::as_ref)
        }
    }
}

pub(super) struct Projection {
    pub origin: i64,
    pub sections: Vec<Section>,
    pub tags: HashSet<String>,
    profiles_by_id: HashMap<i64, usize>,
    profiles_by_name: HashMap<String, Option<usize>>,
}

impl Projection {
    pub fn profile<'a>(&self, state: &'a HacAppState, member: &str) -> Option<&'a ProxyProfile> {
        let idx = match node_id(member) {
            Some(id) => *self.profiles_by_id.get(&id)?,
            None => self.profiles_by_name.get(member).copied().flatten()?,
        };
        state.profiles.get(idx)
    }

    /// Resolve only leaves reachable from the requested group, including hidden
    /// children. The common case reuses the cached offline member lists.
    pub(super) fn offline_probe_ids(
        &self,
        state: &HacAppState,
        scope: Scope,
        root: &str,
    ) -> Vec<i64> {
        let groups: HashMap<_, _> = state
            .policy_groups
            .iter()
            .filter(|g| scope.contains(g))
            .map(|g| (g.tag.as_str(), g))
            .collect();
        let sections: HashMap<_, _> = self.sections.iter().map(|s| (s.tag.as_str(), s)).collect();
        let mut pending = vec![root];
        let mut expanded = HashSet::new();
        let mut seen = HashSet::new();
        let mut ids = Vec::new();
        let mut fallback = None;
        while let Some(tag) = pending.pop() {
            let Some(group) = groups.get(tag) else {
                continue;
            };
            if !expanded.insert(group.tag.as_str()) {
                continue;
            }
            let computed;
            let members = if let Some(section) = sections.get(tag)
                && section.runtime.is_none()
            {
                &section.offline
            } else {
                computed = fallback
                    .get_or_insert_with(|| OfflineNodes::new(state))
                    .members(group, scope, self, state);
                &computed
            };
            for member in members {
                if let Some(child) = groups.get(member.as_ref()) {
                    pending.push(child.tag.as_str());
                } else if let Some(id) = node_id(member)
                    && seen.insert(id)
                {
                    ids.push(id);
                }
            }
        }
        ids
    }

    fn new(state: &HacAppState, scope: Scope) -> Self {
        let mut configured: Vec<_> = state
            .policy_groups
            .iter()
            .enumerate()
            .filter(|(_, pg)| scope.contains(pg))
            .collect();
        configured.sort_by_key(|(_, pg)| (pg.order_index, pg.id));
        let runtime_by_tag: HashMap<_, _> = state
            .runtime_groups
            .iter()
            .enumerate()
            .map(|(i, rt)| (rt.tag.as_str(), i))
            .collect();
        let tags = configured
            .iter()
            .map(|(_, pg)| pg.tag.clone())
            .chain(state.runtime_groups.iter().map(|rt| rt.tag.clone()))
            .collect();
        // Older runtime snapshots can carry display names. Never offer a node
        // action for a name shared by multiple profiles.
        let mut profiles_by_name = HashMap::new();
        if !runtime_by_tag.is_empty() {
            for (idx, profile) in state.profiles.iter().enumerate() {
                profiles_by_name
                    .entry(profile.name.clone())
                    .and_modify(|v| *v = None)
                    .or_insert(Some(idx));
            }
        }
        let mut out = Self {
            origin: scope.origin,
            profiles_by_name,
            sections: Vec::new(),
            tags,
            profiles_by_id: state
                .profiles
                .iter()
                .enumerate()
                .map(|(i, p)| (p.id, i))
                .collect(),
        };
        let mut seen = HashSet::new();
        let mut offline = None;
        for (idx, pg) in configured {
            if !seen.insert(pg.tag.as_str()) || pg.hidden {
                continue;
            }
            let runtime = runtime_by_tag.get(pg.tag.as_str()).copied();
            let members = if runtime.is_none() {
                offline
                    .get_or_insert_with(|| OfflineNodes::new(state))
                    .members(pg, scope, &out, state)
            } else {
                Vec::new()
            };
            out.sections.push(Section {
                tag: pg.tag.clone(),
                config: Some(idx),
                runtime,
                offline: members,
            });
        }
        for (idx, rt) in state.runtime_groups.iter().enumerate() {
            if seen.insert(&rt.tag) {
                out.sections.push(Section {
                    tag: rt.tag.clone(),
                    config: None,
                    runtime: Some(idx),
                    offline: Vec::new(),
                });
            }
        }
        out
    }
}

struct OfflineNodes<'a> {
    sorted: Vec<&'a ProxyProfile>,
    tags: HashMap<i64, Rc<str>>,
    filters: HashMap<String, Option<Rc<Regex>>>,
}

impl<'a> OfflineNodes<'a> {
    fn new(state: &'a HacAppState) -> Self {
        let mut sorted: Vec<_> = state
            .profiles
            .iter()
            .filter(|p| !protocol(p).eq_ignore_ascii_case("CUSTOM"))
            .collect();
        sorted.sort_by_key(|p| (p.group_id, p.order_index, p.id));
        let tags = sorted
            .iter()
            .map(|p| (p.id, Rc::from(format!("node_{}", p.id))))
            .collect();
        Self {
            sorted,
            tags,
            filters: HashMap::new(),
        }
    }

    // Invalid expressions never widen the group.
    fn filter(&mut self, raw: &str) -> Result<Option<Rc<Regex>>, ()> {
        let raw = raw.trim();
        if raw.is_empty() {
            return Ok(None);
        }
        self.filters
            .entry(raw.to_owned())
            .or_insert_with(|| Regex::new(raw).ok().map(Rc::new))
            .clone()
            .map(Some)
            .ok_or(())
    }

    fn members(
        &mut self,
        pg: &PolicyGroup,
        scope: Scope,
        projection: &Projection,
        state: &HacAppState,
    ) -> Vec<Rc<str>> {
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for raw in &pg.member_refs {
            let tag = raw.trim();
            let member = if tag.eq_ignore_ascii_case("direct") {
                Rc::from("direct")
            } else if tag.eq_ignore_ascii_case("block") || tag.eq_ignore_ascii_case("reject") {
                Rc::from("block")
            } else if projection.tags.contains(group_ref(tag)) {
                Rc::from(group_ref(tag))
            } else if tag.starts_with("node:")
                && let Some(node) = projection.profile(state, tag)
                && let Some(canonical) = self.tags.get(&node.id)
            {
                Rc::clone(canonical)
            } else {
                continue;
            };
            if member.as_ref() != pg.tag && seen.insert(Rc::clone(&member)) {
                out.push(member);
            }
        }
        if !pg.include_all_nodes && pg.source_group_ids.is_empty() {
            return out;
        }
        let (Ok(include), Ok(exclude)) = (
            self.filter(&pg.include_regex),
            self.filter(&pg.exclude_regex),
        ) else {
            return out;
        };
        let allowed: HashSet<_> = pg
            .source_group_ids
            .iter()
            .map(|&id| if id == -1 { scope.active } else { id })
            .filter(|&id| id > 0)
            .collect();
        for p in &self.sorted {
            if !allowed.is_empty() && !allowed.contains(&p.group_id) {
                continue;
            }
            let name = if scope.origin > 0 {
                source_name(p)
            } else {
                &p.name
            };
            if include.as_ref().is_some_and(|re| !re.is_match(name))
                || exclude.as_ref().is_some_and(|re| re.is_match(name))
            {
                continue;
            }
            let tag = &self.tags[&p.id];
            if !seen.contains(tag) {
                out.push(Rc::clone(tag));
            }
        }
        out
    }
}
