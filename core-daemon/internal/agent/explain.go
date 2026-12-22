package agent

import (
	"bytes"
	"encoding/json"
	"errors"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

type RouteInput = agentmcp.RouteInput
type RouteExplanation = agentmcp.RouteExplanation

// Explain uses the compiled route order, including generated rules and any
// overrides. Only match conditions are evaluated. No outbound or DNS is run.
func Explain(state model.StateSnapshot, built *config.RuntimeBuildOutput, input RouteInput) (*RouteExplanation, error) {
	rules, profile := effectiveRouting(state)
	s := state.Settings
	fallback := built == nil
	if built == nil {
		// A new installation may have rules but no selected node. Compile
		// their constraints without loading or downloading rule sets.
		s.ResolvedDefaultOutbound = profile.DefaultOutbound
		paths := map[string]string{}
		for _, r := range rules {
			for _, tag := range config.SplitTokens(r.RuleSets) {
				paths[tag] = ""
			}
		}
		raw, err := config.BuildRuntimeConfig(model.ProxyConfig{}, s, rules, paths, "")
		if err != nil {
			return nil, errors.New("could not build routing preview")
		}
		built = &config.RuntimeBuildOutput{ConfigJSON: raw}
	}
	preview := agentmcp.Preview{
		Mode:         s.OutboundMode,
		ProfileID:    profile.ID,
		ProfileName:  label(profile.Name),
		Config:       built.ConfigJSON,
		Desired:      built.DesiredSelections,
		RuleSetLabel: ruleSetLabel,
		Label:        label,
		Source: func(row map[string]any) map[string]any {
			if r := sourceRule(row, rules, s); r != nil {
				return redactRule(*r)
			}
			return nil
		},
	}
	for _, g := range state.RuntimeGroups {
		preview.Groups = append(preview.Groups, agentmcp.Selection{Tag: g.Tag, Selected: g.Selected, Chain: g.Chain})
	}
	out, err := agentmcp.Explain(input, preview)
	if err != nil {
		return nil, err
	}
	if fallback {
		out.Warnings = append(out.Warnings, "Runtime configuration unavailable. Showing a static preview without compiled policy targets.")
	}
	if len(built.Warnings) > 0 {
		out.Warnings = append(out.Warnings, "The runtime builder reported warnings. Check the desktop configuration.")
	}
	return out, nil
}

// The builder may rewrite a node or policy reference to a runtime tag.
func sourceRule(row map[string]any, rules []model.RoutingRule, s model.AppSettings) *model.RoutingRule {
	want, _ := json.Marshal(row)
	for i, r := range rules {
		if !r.Enabled || (!s.Tailscale.Enabled && strings.EqualFold(strings.TrimSpace(r.Outbound), config.TailscaleEndpointTag)) {
			continue
		}
		if target, ok := row["outbound"].(string); ok && !strings.EqualFold(r.Outbound, "block") {
			r.Outbound = target
		}
		for _, v := range config.BuildRouteRules(r, nil) {
			raw, _ := json.Marshal(v)
			if bytes.Equal(want, raw) {
				return &rules[i]
			}
		}
	}
	return nil
}
