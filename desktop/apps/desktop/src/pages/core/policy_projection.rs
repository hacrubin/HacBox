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
    filters: HashMap<String, Option<Rc<FilterRegex>>>,
}

struct FilterAssert {
    neg: bool,
    re: Regex,
}

struct FilterBranch {
    start_asserts: Vec<FilterAssert>,
    rem: Option<Regex>,
    has_trailing: bool,
    prefix_re: Option<Regex>,
    trail_asserts: Vec<FilterAssert>,
    suffix_re: Option<Regex>,
}

impl FilterBranch {
    fn is_match(&self, s: &str) -> bool {
        for a in &self.start_asserts {
            if a.re.is_match(s) == a.neg {
                return false;
            }
        }
        if !self.has_trailing {
            return self.rem.as_ref().is_none_or(|re| re.is_match(s));
        }
        let Some(prefix_re) = self.prefix_re.as_ref() else {
            return false;
        };
        for m in prefix_re.find_iter(s) {
            let rest = &s[m.end()..];
            let ok = self
                .trail_asserts
                .iter()
                .all(|a| a.re.is_match(rest) != a.neg);
            if ok && self.suffix_re.as_ref().is_none_or(|re| re.is_match(rest)) {
                return true;
            }
        }
        false
    }
}

/// Mirrors Go's `topology.FilterRegex` so offline Desktop previews match running Go topology
/// for common Clash/Mihomo lookahead expressions (`(?=...)`, `(?!...)`, `(?:(?!...).)*`).
struct FilterRegex {
    fast: Option<Regex>,
    branches: Vec<FilterBranch>,
}

impl FilterRegex {
    fn new(pattern: &str) -> Option<Self> {
        if let Ok(re) = Regex::new(pattern) {
            return Some(Self {
                fast: Some(re),
                branches: Vec::new(),
            });
        }
        if !pattern.contains("(?=") && !pattern.contains("(?!") {
            return None;
        }
        let (flags, rest) = extract_leading_inline_flags(pattern);
        let raw_branches = split_top_level_alternation(rest)?;
        let mut branches = Vec::with_capacity(raw_branches.len());
        for raw in raw_branches {
            branches.push(compile_lookahead_branch(&flags, raw)?);
        }
        Some(Self {
            fast: None,
            branches,
        })
    }

    fn is_match(&self, s: &str) -> bool {
        if let Some(re) = self.fast.as_ref() {
            return re.is_match(s);
        }
        self.branches.iter().any(|b| b.is_match(s))
    }
}

fn is_inline_flag_body(body: &str) -> bool {
    if body.is_empty() {
        return false;
    }
    let mut has_flag = false;
    for b in body.bytes() {
        match b {
            b'i' | b'm' | b's' | b'U' => has_flag = true,
            b'-' => {}
            _ => return false,
        }
    }
    has_flag
}

fn extract_leading_inline_flags(s: &str) -> (String, &str) {
    let mut flags = String::new();
    let mut rest = s;
    while rest.starts_with("(?") {
        let Some(end) = rest.find(')') else { break };
        if end <= 2 || !is_inline_flag_body(&rest[2..end]) {
            break;
        }
        flags.push_str(&rest[..=end]);
        rest = &rest[end + 1..];
    }
    (flags, rest)
}

fn find_group_end(s: &str, open_idx: usize) -> Option<usize> {
    let bytes = s.as_bytes();
    let mut depth = 0usize;
    let mut in_class = false;
    let mut class_start = 0usize;
    let mut i = open_idx;
    while i < bytes.len() {
        let c = bytes[i];
        if c == b'\\' {
            i += 2;
            continue;
        }
        if in_class {
            if c == b']' && i > class_start {
                in_class = false;
            }
            i += 1;
            continue;
        }
        match c {
            b'[' => {
                in_class = true;
                class_start = i + 1;
                if class_start < bytes.len() && bytes[class_start] == b'^' {
                    class_start += 1;
                }
            }
            b'(' => depth += 1,
            b')' => {
                depth = depth.checked_sub(1)?;
                if depth == 0 {
                    return Some(i);
                }
            }
            _ => {}
        }
        i += 1;
    }
    None
}

fn split_top_level_alternation(s: &str) -> Option<Vec<&str>> {
    let bytes = s.as_bytes();
    let mut parts = Vec::new();
    let mut depth = 0usize;
    let mut in_class = false;
    let mut class_start = 0usize;
    let mut start = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        let c = bytes[i];
        if c == b'\\' {
            i += 2;
            continue;
        }
        if in_class {
            if c == b']' && i > class_start {
                in_class = false;
            }
            i += 1;
            continue;
        }
        match c {
            b'[' => {
                in_class = true;
                class_start = i + 1;
                if class_start < bytes.len() && bytes[class_start] == b'^' {
                    class_start += 1;
                }
            }
            b'(' => depth += 1,
            b')' => depth = depth.checked_sub(1)?,
            b'|' if depth == 0 => {
                parts.push(&s[start..i]);
                start = i + 1;
            }
            _ => {}
        }
        i += 1;
    }
    if depth != 0 || in_class {
        return None;
    }
    parts.push(&s[start..]);
    Some(parts)
}

fn unwrap_outer_group(s: &str) -> Option<(String, &str)> {
    if s.len() < 2 || !s.starts_with('(') || !s.ends_with(')') {
        return None;
    }
    if find_group_end(s, 0)? != s.len() - 1 {
        return None;
    }
    let body = &s[1..s.len() - 1];
    if !body.starts_with('?') {
        return Some((String::new(), body));
    }
    if let Some(inner) = body.strip_prefix("?:") {
        return Some((String::new(), inner));
    }
    if let Some(colon) = body.find(':')
        && colon > 1
        && is_inline_flag_body(&body[1..colon])
    {
        return Some((format!("(?{})", &body[1..colon]), &body[colon + 1..]));
    }
    None
}

fn match_negative_dot_scan(group_body: &str) -> Option<&str> {
    let body = group_body.strip_prefix("?:").unwrap_or(group_body);
    if !body.starts_with("(?!") || !body.ends_with('.') {
        return None;
    }
    let end = find_group_end(body, 0)?;
    if end != body.len() - 2 {
        return None;
    }
    Some(&body[3..end])
}

fn compile_lookahead_branch(flags: &str, mut branch: &str) -> Option<FilterBranch> {
    let mut cur_flags = flags.to_owned();
    while let Some((extra, inner)) = unwrap_outer_group(branch) {
        cur_flags.push_str(&extra);
        branch = inner;
    }
    let flags = cur_flags.clone();
    if let Ok(re) = Regex::new(&format!("{flags}{branch}")) {
        return Some(FilterBranch {
            start_asserts: Vec::new(),
            rem: Some(re),
            has_trailing: false,
            prefix_re: None,
            trail_asserts: Vec::new(),
            suffix_re: None,
        });
    }

    let bytes = branch.as_bytes();
    let mut start_asserts = Vec::new();
    let mut trail_asserts = Vec::new();
    let mut rem_buf: Vec<u8> = Vec::with_capacity(branch.len());
    let mut suffix_buf: Vec<u8> = Vec::new();
    let mut before_prefix = true;
    let mut has_trailing = false;
    let mut in_class = false;
    let mut class_start = 0usize;
    let mut i = 0usize;

    while i < bytes.len() {
        let c = bytes[i];
        if c == b'\\' {
            if i + 1 >= bytes.len() {
                return None;
            }
            let tok = &bytes[i..i + 2];
            if !(!in_class && tok == b"\\A" && before_prefix) && !has_trailing {
                before_prefix = false;
            }
            if has_trailing {
                suffix_buf.extend_from_slice(tok);
            } else {
                rem_buf.extend_from_slice(tok);
            }
            i += 2;
            continue;
        }
        if in_class {
            if c == b']' && i > class_start {
                in_class = false;
            }
            if has_trailing {
                suffix_buf.push(c);
            } else {
                rem_buf.push(c);
            }
            i += 1;
            continue;
        }
        if c == b'[' {
            in_class = true;
            class_start = i + 1;
            if class_start < bytes.len() && bytes[class_start] == b'^' {
                class_start += 1;
            }
            if !has_trailing {
                before_prefix = false;
            }
            if has_trailing {
                suffix_buf.push(b'[');
            } else {
                rem_buf.push(b'[');
            }
            i += 1;
            continue;
        }
        if c == b'^' && before_prefix && !has_trailing {
            rem_buf.push(b'^');
            i += 1;
            continue;
        }
        if c == b'(' {
            let end = find_group_end(branch, i)?;
            let group = &branch[i..=end];
            let body = &branch[i + 1..end];
            if let Some(flag_body) = body.strip_prefix('?')
                && is_inline_flag_body(flag_body)
            {
                cur_flags.push_str(group);
                if has_trailing {
                    suffix_buf.extend_from_slice(group.as_bytes());
                } else {
                    rem_buf.extend_from_slice(group.as_bytes());
                }
                i = end + 1;
                continue;
            }
            if body.starts_with("?=") || body.starts_with("?!") {
                let neg = body.as_bytes()[1] == b'!';
                let inner = &body[2..];
                let re = Regex::new(&format!("{cur_flags}\\A(?:{inner})")).ok()?;
                if !has_trailing && before_prefix {
                    start_asserts.push(FilterAssert { neg, re });
                } else {
                    if has_trailing && !suffix_buf.is_empty() {
                        return None;
                    }
                    has_trailing = true;
                    trail_asserts.push(FilterAssert { neg, re });
                }
                i = end + 1;
                continue;
            }
            if before_prefix
                && !has_trailing
                && end + 1 < bytes.len()
                && matches!(bytes[end + 1], b'*' | b'+')
            {
                let rest_after = &branch[end + 2..];
                if (rest_after.is_empty() || rest_after == "$" || rest_after == "\\z")
                    && let Some(neg_inner) = match_negative_dot_scan(body)
                {
                    let re = Regex::new(&format!("{cur_flags}(?s:{neg_inner})")).ok()?;
                    start_asserts.push(FilterAssert { neg: true, re });
                    before_prefix = false;
                    rem_buf.push(b'.');
                    rem_buf.push(bytes[end + 1]);
                    i = end + 2;
                    continue;
                }
            }
            if !has_trailing {
                before_prefix = false;
            }
            if has_trailing {
                suffix_buf.extend_from_slice(group.as_bytes());
            } else {
                rem_buf.extend_from_slice(group.as_bytes());
            }
            i = end + 1;
            continue;
        }
        if !has_trailing {
            before_prefix = false;
        }
        if has_trailing {
            suffix_buf.push(c);
        } else {
            rem_buf.push(c);
        }
        i += 1;
    }

    let rem_str = std::str::from_utf8(&rem_buf).ok()?;
    let suf_str = std::str::from_utf8(&suffix_buf).ok()?;
    if !has_trailing {
        let rem = if rem_str.is_empty() {
            None
        } else {
            Some(Regex::new(&format!("{flags}{rem_str}")).ok()?)
        };
        return Some(FilterBranch {
            start_asserts,
            rem,
            has_trailing: false,
            prefix_re: None,
            trail_asserts: Vec::new(),
            suffix_re: None,
        });
    }
    if rem_str == "."
        || rem_str.ends_with(".*")
        || rem_str.ends_with(".+")
        || rem_str.ends_with(".*?")
        || rem_str.ends_with(".+?")
    {
        return None;
    }
    let prefix_re = Regex::new(&format!("{flags}{rem_str}")).ok()?;
    let suffix_re = if suf_str.is_empty() {
        None
    } else {
        Some(Regex::new(&format!("{cur_flags}\\A(?:{suf_str})")).ok()?)
    };
    Some(FilterBranch {
        start_asserts,
        rem: None,
        has_trailing: true,
        prefix_re: Some(prefix_re),
        trail_asserts,
        suffix_re,
    })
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
    fn filter(&mut self, raw: &str) -> Result<Option<Rc<FilterRegex>>, ()> {
        let raw = raw.trim();
        if raw.is_empty() {
            return Ok(None);
        }
        self.filters
            .entry(raw.to_owned())
            .or_insert_with(|| FilterRegex::new(raw).map(Rc::new))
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

#[cfg(test)]
mod filter_regex_tests {
    use super::FilterRegex;

    #[test]
    fn supports_clash_lookaheads_and_utf8_offline() {
        let neg = FilterRegex::new(r"(?i)^(?!.*(香港|台湾|日本|HK|TW|JP)).*$").unwrap();
        assert!(neg.is_match("德国 01"));
        assert!(!neg.is_match("香港 IPLC"));
        assert!(!neg.is_match("jp-01"));

        let utf8_rem = FilterRegex::new(r"^(?!.*高倍)香港").unwrap();
        assert!(utf8_rem.is_match("香港 IPLC"));
        assert!(!utf8_rem.is_match("香港 高倍"));
        assert!(!utf8_rem.is_match("日本 IPLC"));

        let pos = FilterRegex::new(r"(?i)^(?=.*(香港|HK))(?=.*IPLC)(?!.*2x).*$").unwrap();
        assert!(pos.is_match("香港 IPLC 01"));
        assert!(!pos.is_match("香港 IPLC 2x"));
        assert!(!pos.is_match("香港 BGP 01"));

        let dot_scan = FilterRegex::new(r"(?i)^(?:(?!香港|日本).)*$").unwrap();
        assert!(dot_scan.is_match("新加坡 01"));
        assert!(!dot_scan.is_match("专线 日本 02"));

        assert!(FilterRegex::new(r"(?i:hk(?!-X))").unwrap().is_match("HK"));
        let late = format!("{}HK", "HKX".repeat(32));
        assert!(FilterRegex::new(r"HK(?!X)").unwrap().is_match(&late));
        assert!(FilterRegex::new(r"[unclosed").is_none());
        assert!(FilterRegex::new(r"(?<=behind)foo").is_none());
    }
}
