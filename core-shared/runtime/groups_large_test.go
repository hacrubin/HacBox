package coreruntime

import (
	"fmt"
	"io"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
)

type snapshotNode struct {
	adapter.Outbound
	tag string
}

func (n snapshotNode) Tag() string { return n.tag }

type snapshotGroup struct {
	snapshotNode
	members  []string
	selected adapter.Outbound
}

func (g snapshotGroup) AttachConnection(io.Closer) func() { return nil }

func (g snapshotGroup) Selected(string) adapter.Outbound { return g.selected }

func (g snapshotGroup) Type() string { return "selector" }

func (g snapshotGroup) All() []string { return g.members }

type snapshotManager struct {
	adapter.OutboundManager
	list  []adapter.Outbound
	byTag map[string]adapter.Outbound
}

func (m snapshotManager) Outbounds() []adapter.Outbound { return m.list }

func (m snapshotManager) Outbound(tag string) (adapter.Outbound, bool) {
	ob, ok := m.byTag[tag]
	return ob, ok
}

func largeSnapshotFixture() (snapshotManager, *urltest.HistoryStorage) {
	m := snapshotManager{byTag: map[string]adapter.Outbound{}}
	history := urltest.NewHistoryStorage()
	tags := make([]string, 1500)
	for i := range tags {
		tag := fmt.Sprintf("node-%d", i+1)
		tags[i] = tag
		m.list = append(m.list, snapshotNode{tag: tag})
		history.StoreURLTestHistory(tag, &adapter.URLTestHistory{Delay: uint16(i + 1)})
	}
	for i := range 20 {
		m.list = append(m.list, snapshotGroup{snapshotNode{tag: fmt.Sprintf("group-%d", i)}, tags, m.list[i]})
	}
	for _, ob := range m.list {
		m.byTag[ob.Tag()] = ob
	}
	return m, history
}

func BenchmarkSnapshotGroups1500x20(b *testing.B) {
	m, h := largeSnapshotFixture()
	defer h.Close()
	b.ReportAllocs()
	for b.Loop() {
		groups := snapshotGroups(m, h)
		if len(groups) != 20 || len(groups[19].Delays) != 1500 || groups[19].DelayMs != 20 {
			b.Fatal("missing history")
		}
	}
}

func TestSnapshotNestedHistory(t *testing.T) {
	m, h := largeSnapshotFixture()
	defer h.Close()
	m.list = append(m.list, snapshotGroup{snapshotNode{tag: "parent"}, []string{"group-1", "external", "unknown"}, m.list[1501]})
	h.StoreURLTestHistory("external", &adapter.URLTestHistory{Delay: 42})
	g := snapshotGroups(m, h)[20]
	if g.DelayMs != 2 || g.Delays["group-1"] != 2 || g.Delays["external"] != 42 || len(g.Delays) != 2 || len(g.Chain) != 2 {
		t.Fatal("nested group or endpoint history lost")
	}
	if g := snapshotGroups(m, nil)[20]; g.DelayMs != -1 || len(g.Delays) != 0 {
		t.Fatal("missing history should be unknown")
	}
}
