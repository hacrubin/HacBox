package rpc

import (
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-shared/topology"
)

type agentSelection struct {
	group, target string
	profileID     int64
	name          string
}

func (s *Server) agentHotSelection(view *store.Store, method string, p agentParams) *agentSelection {
	st := view.Settings()
	if !st.PolicyGroupsEnabled || strings.EqualFold(st.OutboundMode, "DIRECT") {
		return nil
	}
	var sel agentSelection
	switch method {
	case "agent/nodes/select":
		profile, ok := view.GetProfile(st.SelectedProfileId)
		if !ok || profile.GroupID != s.activeRoutingGroupID(s.store.Settings()) {
			return nil
		}
		groups, _ := view.EffectivePolicyGroupsForSub(profile.GroupID)
		primary := findPrimarySelector(groups, s.engine.PrimaryTag())
		if primary == nil {
			return nil
		}
		sel.group, sel.target = primary.Tag, topology.NodeTag(profile.ID)
		sel.profileID, sel.name = profile.ID, profile.Name
	case "agent/policy/select":
		sel.group, sel.target = p.Group, agentTarget(p.Target)
	default:
		return nil
	}
	if !s.engine.HasGroupMember(sel.group, sel.target) {
		return nil
	}
	return &sel
}

// A configuration publication is durable at this point. It must take effect
// even if the write lease ends between the HTTP flush and the callback.
// Runtime-only operations, by contrast, still need their authorization.
func (s *Server) deferRemoteOperationLocked(ep *agentEndpoint, method string, result map[string]any) {
	seq, gen := s.remote.sequence+1, s.runtimeGen
	s.remote.sequence = seq
	s.remote.pendingReload = method == "" || s.remote.pendingReload && s.remote.pendingGeneration == gen
	s.remote.pendingGeneration = gen
	result["scheduled"] = true
	ep.remote.AfterFlush = func() {
		s.opMu.Lock()
		defer s.opMu.Unlock()
		select {
		case <-s.stopCh:
			return
		default:
		}
		if s.runtimeGen != gen || s.remote.sequence != seq || s.state != model.StateRunning {
			return
		}
		authorized := method == "" || s.agentActive(ep)
		if !authorized && !s.remote.pendingReload {
			return
		}
		s.remote.pendingReload = false
		var err error
		if authorized && method == "agent/core/stop" {
			err = s.stopCoreLocked()
		} else {
			err = s.reloadCoreIfRunningLocked()
		}
		if err != nil {
			s.engine.LogHub().AppendSystem(3, "Remote MCP runtime transition failed")
		}
	}
}
