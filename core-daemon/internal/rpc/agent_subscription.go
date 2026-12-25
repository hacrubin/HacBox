package rpc

import (
	"context"
	"net/url"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/subscription"
)

type agentImport struct {
	group          model.ProxyGroup
	nodes          []model.ProxyProfile
	appendOnly     bool
	appliedGroupID int64
	bundle         *subscription.ParsedBundle
}

func (s *Server) prepareAgentImports(method string, p agentParams) ([]agentImport, error) {
	var groups []model.ProxyGroup
	switch method {
	case "agent/subscription/add":
		if strings.TrimSpace(p.Name) == "" || p.ImportMode != "FULL_CONFIG" && p.ImportMode != "NODES_ONLY" || p.IntervalHours < 0 || p.IntervalHours > 720 {
			return nil, agent.ErrInvalid
		}
		if p.IntervalHours == 0 {
			p.IntervalHours = 24
		}
		groups = []model.ProxyGroup{{Type: model.GroupSubscription, Name: p.Name, SubscriptionUrl: p.URL, ImportMode: p.ImportMode, UserAgent: p.UserAgent, AutoUpdate: p.AutoUpdate, AutoUpdateIntervalHr: p.IntervalHours}}
	case "agent/subscription/importText":
		if p.GroupID < 0 || p.GroupID > 0 && p.GroupName != "" {
			return nil, agent.ErrInvalid
		}
		if p.GroupName != "" {
			p.Name = p.GroupName
		}
		groups = []model.ProxyGroup{{ID: p.GroupID, Name: p.Name, Type: model.GroupManual}}
	default:
		for _, g := range s.store.Groups() {
			if g.Type == model.GroupSubscription && (g.ID == p.GroupID || method == "agent/subscription/refreshAll") {
				groups = append(groups, g)
			}
		}
	}
	if len(groups) == 0 {
		return nil, agent.ErrInvalid
	}
	var prepared []agentImport
	settings := s.store.Settings()
	port := 0
	if s.engine.IsRunning() && settings.OutboundMode != "DIRECT" {
		port = settings.MixedPort
	}
	for _, g := range groups {
		var nodes []parser.ParsedProxy
		manual := g.Type == model.GroupManual
		item := agentImport{appendOnly: manual}
		if manual {
			nodes = parser.ParseSubscriptionContentWithOptions(p.Text, true)
			if g.Name == "" {
				g.Name = "Imported"
			}
		} else {
			u, err := url.Parse(g.SubscriptionUrl)
			if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
				return nil, agent.ErrInvalid
			}
			full := normalizeImportMode(g.ImportMode) == "FULL_CONFIG"
			fetched, err := s.fetchSubscriptionWithFallback(g.SubscriptionUrl, port, g.UserAgent, full, full && s.hasSubscriptionPolicies(g))
			if err != nil {
				return nil, err
			}
			if full {
				item.bundle, err = prepareAgentBundle(fetched.RawBody, port, g.UserAgent)
				if err != nil {
					return nil, err
				}
			} else {
				nodes = fetched.Proxies
			}
			if g.Name == "" {
				g.Name = fetched.Title
			}
			if g.Name == "" {
				g.Name = u.Hostname()
			}
			g.LastUpdatedMs = model.NowMs()
			if info := fetched.UserInfo; info.Total > 0 || info.Upload > 0 || info.Download > 0 || info.ExpireMs > 0 {
				g.TotalBytes, g.UploadBytes, g.DownloadBytes, g.ExpireMs = info.Total, info.Upload, info.Download, info.ExpireMs
			}
		}
		if len(nodes) == 0 && item.bundle == nil {
			return nil, agent.ErrConfig
		}
		item.group = g
		for _, node := range nodes {
			if node.Config.Protocol == model.ProtocolCustom {
				return nil, agent.ErrConfig
			}
			item.nodes = append(item.nodes, model.ProxyProfile{Name: node.Name, Protocol: node.Config.Protocol, Config: node.Config})
		}
		prepared = append(prepared, item)
	}
	return prepared, nil
}

// Fetch providers once, before entering the retryable store transaction.
func prepareAgentBundle(raw string, port int, userAgent string) (*subscription.ParsedBundle, error) {
	bundle, err := subscription.ParseFullConfig(raw)
	if err != nil || !bundle.HasFullConfig() || subscription.ValidateBundleFilters(bundle) != nil {
		return nil, agent.ErrConfig
	}
	if len(bundle.ProxyProviders) > 0 {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		subscription.FetchAndMergeProxyProviders(ctx, bundle, port, userAgent)
	}
	if len(bundle.ProviderFetchFailures) > 0 || len(bundle.Proxies) == 0 {
		return nil, agent.ErrConfig
	}
	for _, node := range bundle.Proxies {
		if strings.EqualFold(node.Config.Protocol, string(model.ProtocolCustom)) {
			return nil, agent.ErrConfig
		}
	}
	return bundle, nil
}

func (s *Server) applyAgentImports(view *store.Store, imports []agentImport) error {
	for i, item := range imports {
		g := item.group
		var err error
		if g.ID == 0 {
			g, err = view.CreateGroup(g)
		} else {
			current, ok := view.GetGroup(g.ID)
			if !ok || current.Type != g.Type || !item.appendOnly && (current.SubscriptionUrl != g.SubscriptionUrl || current.ImportMode != g.ImportMode) {
				return agent.ErrInvalid
			}
			if !item.appendOnly {
				if current.UserAgent != g.UserAgent {
					return agent.ErrInvalid
				}
				current.LastUpdatedMs = g.LastUpdatedMs
				current.TotalBytes, current.UploadBytes, current.DownloadBytes, current.ExpireMs = g.TotalBytes, g.UploadBytes, g.DownloadBytes, g.ExpireMs
				g, err = view.UpdateGroup(current)
			}
		}
		if err != nil {
			return err
		}
		imports[i].appliedGroupID = g.ID
		if item.bundle != nil {
			bundle := *item.bundle
			// Resolving detours updates parsed proxies. Retry from the original input.
			bundle.Proxies = append([]subscription.ParsedProxy(nil), bundle.Proxies...)
			count, _, _, _, handled, err := s.previewBuilder().applyFullBundle(view, g, &bundle, true, nil)
			if err != nil || !handled || count == 0 {
				return agent.ErrConfig
			}
			continue
		}
		var added []model.ProxyProfile
		if item.appendOnly {
			added, err = view.AddProfiles(g.ID, item.nodes)
		} else {
			if profilesContentEqual(groupProfilesFrom(view, g.ID), item.nodes) {
				continue
			}
			added, err = view.ReplaceGroupProfiles(g.ID, item.nodes)
			if err == nil && s.repairPolicySelections(view, 0, nil) != nil {
				return agent.ErrConfig
			}
		}
		if err != nil {
			return err
		}
		if s.previewBuilder().validateSubscription(view, g.ID, added) != nil {
			return agent.ErrConfig
		}
	}
	return view.PruneEmptyDefaultGroup()
}

func remapAgentTraffic(remap map[int64]int64, before, after []model.ProxyProfile) {
	store.AgentProfileRemap(remap, before, after)
}
