package rpc

import (
	"context"
	"encoding/json"
	"errors"
	"path"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/subscription"
	"gopkg.in/yaml.v3"
)

const maxGroupFileSize = 16 << 20

type groupImportParams struct {
	Name          string `json:"name"`
	FileName      string `json:"fileName"`
	Content       string `json:"content"`
	TargetGroupID int64  `json:"targetGroupId"`
	ImportMode    string `json:"importMode"`
}

func (p *groupImportParams) normalize() error {
	if len(p.Content) > maxGroupFileSize {
		return errors.New("file exceeds 16 MiB")
	}
	if !utf8.ValidString(p.Content) || strings.IndexFunc(p.Content, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\r' && r != '\t' }) >= 0 {
		return errors.New("file must contain UTF-8 text")
	}
	p.Content = strings.TrimSpace(strings.TrimPrefix(p.Content, "\uFEFF"))
	if p.Content == "" {
		return errors.New("empty configuration file")
	}
	p.Name = strings.TrimSpace(p.Name)
	if p.Name == "" && p.FileName != "" {
		base := path.Base(strings.ReplaceAll(p.FileName, "\\", "/"))
		p.Name = strings.TrimSpace(strings.TrimSuffix(base, path.Ext(base)))
	}
	if p.Name == "" {
		p.Name = "Imported Config"
	}
	return nil
}

// Count unsupported entries in the source list, excluding non-node outbounds.
func skippedFileNodes(raw string, imported int) int {
	body := subscription.DecodeEnvelope(raw)
	count := 0
	if strings.HasPrefix(body, "{") || strings.Contains(body, "proxies:") || strings.HasPrefix(body, "[{") {
		var root yaml.Node
		if yaml.Unmarshal([]byte(body), &root) == nil && len(root.Content) > 0 {
			doc := root.Content[0]
			if doc.Kind == yaml.SequenceNode {
				count = len(doc.Content)
			}
			for i := 0; doc.Kind == yaml.MappingNode && i+1 < len(doc.Content); i += 2 {
				name, items := doc.Content[i].Value, doc.Content[i+1]
				if items.Kind != yaml.SequenceNode {
					continue
				}
				switch name {
				case "proxies", "servers":
					count += len(items.Content)
				case "outbounds":
					for _, ob := range items.Content {
						var meta struct {
							Type string `yaml:"type"`
						}
						if ob.Decode(&meta) != nil {
							continue
						}
						switch meta.Type {
						case "selector", "urltest", "direct", "block", "dns", "fallback":
							continue
						}
						count++
					}
				}
			}
		}
	} else {
		for line := range strings.SplitSeq(body, "\n") {
			line = strings.TrimSpace(line)
			if line != "" && !strings.HasPrefix(line, "#") && !strings.HasPrefix(line, ";") {
				count++
			}
		}
		if !strings.Contains(body, "://") {
			return 0
		}
	}
	return max(0, count-imported)
}

func (s *Server) importGroupFile(sender *clientConn, raw json.RawMessage) (any, error) {
	var p groupImportParams
	if !utf8.Valid(raw) {
		return nil, errors.New("file must contain UTF-8 text")
	}
	if err := json.Unmarshal(raw, &p); err != nil {
		return nil, err
	}
	if err := p.normalize(); err != nil {
		return nil, err
	}

	// Import into an existing group is append-only. A full document owns its
	// own policy namespace and must never replace an existing subscription.
	mode := "NODES_ONLY"
	var bundle *subscription.ParsedBundle
	var nodes []model.ProxyProfile
	var detours map[int]int
	parsed, parseErr := subscription.ParseFullConfig(p.Content)
	if p.TargetGroupID <= 0 && normalizeImportMode(p.ImportMode) == "FULL_CONFIG" && parseErr == nil && parsed.HasFullConfig() {
		if err := subscription.ValidateBundleFilters(parsed); err != nil {
			return nil, err
		}
		if len(parsed.ProxyProviders) > 0 {
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			subscription.FetchAndMergeProxyProviders(ctx, parsed, s.subscriptionProxyPort(), parser.DefaultSubscriptionUA)
			cancel()
		}
		bundle = parsed
		mode = "FULL_CONFIG"
	} else {
		if parseErr == nil && parsed != nil && slices.ContainsFunc(parsed.Proxies, func(node subscription.ParsedProxy) bool { return node.DialerProxyName != "" }) {
			if err := subscription.ResolveNodeDetours(parsed); err != nil {
				return nil, err
			}
			detours = make(map[int]int)
			for i, item := range parsed.Proxies {
				cfg := fromTopologyProxyConfig(item.Config)
				nodes = append(nodes, model.ProxyProfile{Name: item.Name, Protocol: cfg.Protocol, Config: cfg})
				if item.DialerProxyIndex != nil {
					detours[i] = *item.DialerProxyIndex
				}
			}
		} else {
			for _, item := range parser.ParseSubscriptionContentWithOptions(p.Content, true) {
				nodes = append(nodes, model.ProxyProfile{Name: item.Name, Protocol: item.Config.Protocol, Config: item.Config})
			}
		}
		if len(nodes) == 0 {
			return nil, errors.New("no valid proxy nodes found in file")
		}
	}
	var grp model.ProxyGroup
	var count, pgCount, ruleCount int
	var warnings []string
	err := s.applyStagedRuntimeMutation("local file import", func(staged *store.Store) (bool, error) {
		if p.TargetGroupID > 0 {
			var ok bool
			grp, ok = staged.GetGroup(p.TargetGroupID)
			if !ok {
				return false, errors.New("target group not found")
			}
		} else {
			var err error
			grp, err = staged.CreateGroup(model.ProxyGroup{Name: p.Name, Type: model.GroupManual, ImportMode: mode, LastUpdatedMs: model.NowMs()})
			if err != nil {
				return false, err
			}
		}
		if bundle != nil {
			var handled bool
			var err error
			count, pgCount, ruleCount, warnings, handled, err = (runtimeBuilder{Server: s, preview: true}).applyFullBundle(staged, grp, bundle, false, nil)
			if err != nil {
				return false, err
			}
			if !handled || count == 0 {
				return false, errors.New("no valid proxy nodes found in file")
			}
			grp, _ = staged.GetGroup(grp.ID)
		} else {
			added, err := staged.AddProfilesWithDetours(grp.ID, nodes, detours)
			if err != nil {
				return false, err
			}
			count = len(added)
		}
		if p.TargetGroupID <= 0 {
			if mode == "FULL_CONFIG" && pgCount > 0 && s.state != model.StateRunning {
				// Offline policy projection follows the selected profile. Importing
				// a file while connected must keep the live group and routing mode
				// untouched so Profiles stays accurate and one-click activation works.
				if _, _, found, err := staged.ActivateGroup(grp.ID); err != nil {
					return false, err
				} else if !found {
					return false, errors.New("no valid proxy nodes found in file")
				}
				if _, err := staged.UpdateSettings(func(st *model.AppSettings) {
					st.PolicyGroupsEnabled = true
					st.SelectedGroupId = grp.ID
				}); err != nil {
					return false, err
				}
			}
			if err := staged.PruneEmptyDefaultGroup(); err != nil {
				return false, err
			}
		}
		return staged.Settings().PolicyGroupsEnabled, nil
	})
	if err != nil {
		return nil, err
	}
	snap := s.stateSnapshot()
	s.broadcastExcept(sender, "event/stateSync", snap)
	return map[string]any{"group": grp, "count": count, "skipped": skippedFileNodes(p.Content, count), "pgCount": pgCount, "ruleCount": ruleCount, "warnings": warnings, "state": snap}, nil
}

func groupFileName(name, format string) string {
	name = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || strings.ContainsRune("<>:\"/\\|?*", r) {
			return '_'
		}
		return r
	}, name)
	if len(name) > 180 {
		name = name[:180]
		for !utf8.ValidString(name) {
			name = name[:len(name)-1]
		}
	}
	name = strings.Trim(name, ". ")
	if name == "" {
		name = "HacBox"
	}
	base, _, _ := strings.Cut(strings.ToUpper(name), ".")
	switch base {
	case "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9":
		name = "_" + name
	}
	return name + "." + format
}

func (s *Server) exportGroupFile(raw json.RawMessage) (any, error) {
	var p struct {
		GroupID         int64  `json:"groupId"`
		Format          string `json:"format"`
		IncludePolicies bool   `json:"includePolicies"`
	}
	if err := json.Unmarshal(raw, &p); err != nil {
		return nil, err
	}
	ss := s.store.Snapshot()
	idx := slices.IndexFunc(ss.Groups, func(g model.ProxyGroup) bool { return g.ID == p.GroupID })
	if idx < 0 {
		return nil, errors.New("target group not found")
	}
	grp := ss.Groups[idx]
	profiles := slices.DeleteFunc(ss.Profiles, func(prof model.ProxyProfile) bool { return prof.GroupID != grp.ID })
	var result subscription.ExportResult
	switch p.Format {
	case "txt":
		result.Content, result.Exported, result.Skipped = parser.ExportGroupShareLinks(profiles)
	case "yaml":
		req := subscription.ExportRequest{Profiles: config.TopologyProfiles(profiles)}
		if p.IncludePolicies {
			origin := int64(0)
			full := strings.EqualFold(grp.ImportMode, "FULL_CONFIG")
			if full {
				origin = grp.ID
			}
			owned := slices.DeleteFunc(ss.PolicyGroups, func(pg model.PolicyGroup) bool { return pg.OriginGroupId != origin })
			req.PolicyGroups = config.TopologyPolicyGroups(owned)
			rules, rp := store.ResolveRouting(grp, ss.Rules, ss.RoutingProfiles, true, ss.Settings.ActiveRoutingProfileID)
			if !full || rp.OriginGroupId == grp.ID {
				req.FinalOutbound = rp.DefaultOutbound
			}
			for _, r := range rules {
				if r.OriginGroupId != origin || !r.Enabled {
					continue
				}
				// Never disclose local paths or turn a process-scoped route into a
				// general route by omitting a condition.
				if len(config.SplitTokens(r.ProcessPaths)) > 0 || len(config.SplitTokens(r.ProcessPathRegexes)) > 0 {
					return nil, subscription.ErrUnsupportedRoutingCondition
				}
				packages := r.ProcessNames
				if packages == "" {
					packages = r.Packages
				}
				req.Rules = append(req.Rules, subscription.ParsedRule{
					Name: r.Name, Enabled: true, Domains: r.Domains,
					DomainSuffixes: r.DomainSuffixes, DomainKeywords: r.DomainKeywords,
					DomainRegexes: r.DomainRegexes,
					IpCidrs:       r.IpCidrs, Ports: r.Ports, Packages: packages, Network: r.Network,
					RuleSets: r.RuleSets, Outbound: r.Outbound,
				})
			}
			if grp.HostsJson != "" {
				if err := json.Unmarshal([]byte(grp.HostsJson), &req.Hosts); err != nil {
					return nil, errors.New("invalid static hosts")
				}
			}
		}
		var err error
		result, err = subscription.ExportClashYAML(req)
		if err != nil {
			return nil, err
		}
	default:
		return nil, errors.New("expected txt or yaml format")
	}
	if len(result.Content) > maxGroupFileSize {
		return nil, errors.New("file exceeds 16 MiB")
	}
	return map[string]any{"content": result.Content, "suggestedFileName": groupFileName(grp.Name, p.Format), "exported": result.Exported, "skipped": result.Skipped, "format": p.Format}, nil
}
