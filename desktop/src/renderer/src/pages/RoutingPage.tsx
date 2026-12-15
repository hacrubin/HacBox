import React, { useMemo, useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacIcon } from '@/prism/HacIcon'
import { OverridesDialog } from '@/components/OverridesDialog'
import { PrismFluidGrid, PrismPageShell } from '@/prism/PrismLayout'
import {
  PrismCard,
  PrismDialog,
  PrismPillButton,
  PrismSegmentedControl,
  PrismSwitch,
  PrismTextField,
  PrismTooltip,
  TinyTagPill
} from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import type { RoutingRule } from '@shared/types'

function emptyRule(orderIndex: number): RoutingRule {
  return {
    id: 0,
    name: '',
    enabled: true,
    orderIndex,
    domains: '',
    domainSuffixes: '',
    domainKeywords: '',
    ipCidrs: '',
    ruleSets: '',
    ports: '',
    network: '',
    processNames: '',
    processPaths: '',
    processPathRegexes: '',
    outbound: 'direct'
  }
}

export const RoutingPage: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const settings = useAppStore((s) => s.settings)
  const groups = useAppStore((s) => s.groups)
  const allRules = useAppStore((s) => s.rules)
  const allPolicyGroups = useAppStore((s) => s.policyGroups)
  const profiles = useAppStore((s) => s.profiles)
  const saveRule = useAppStore((s) => s.saveRule)
  const deleteRule = useAppStore((s) => s.deleteRule)
  const resetDefaultRules = useAppStore((s) => s.resetDefaultRules)
  const updateRuleSets = useAppStore((s) => s.updateRuleSets)
  const goBack = useAppStore((s) => s.goBack)

  const activeGroupId = useMemo(() => {
    const sel = profiles.find((p) => p.id === settings?.selectedProfileId)
    if (sel && groups.some((g) => g.id === sel.groupId)) return sel.groupId
    if (settings?.selectedGroupId && groups.some((g) => g.id === settings.selectedGroupId)) return settings.selectedGroupId
    return groups[0]?.id ?? 0
  }, [groups, profiles, settings?.selectedProfileId, settings?.selectedGroupId])

  const policyMode = Boolean(settings?.policyGroupsEnabled)
  const activeGroup = groups.find((g) => g.id === activeGroupId) || null
  const isFullSub = policyMode && activeGroup?.importMode === 'FULL_CONFIG'
  const rules = useMemo(() => {
    if (isFullSub && activeGroup) {
      const owned = allRules.filter((r) => (r.originGroupId || 0) === activeGroup.id)
      if (owned.length > 0) return owned
    }
    return allRules.filter((r) => (r.originGroupId || 0) === 0)
  }, [allRules, isFullSub, activeGroup])
  const activeRuleOriginId = useMemo(() => {
    if (isFullSub && activeGroup && allRules.some((r) => (r.originGroupId || 0) === activeGroup.id)) {
      return activeGroup.id
    }
    return 0
  }, [allRules, isFullSub, activeGroup])
  const policyGroups = useMemo(() => {
    if (!policyMode) return []
    if (isFullSub && activeGroup) {
      const owned = allPolicyGroups.filter((pg) => (pg.originGroupId || 0) === activeGroup.id)
      if (owned.length > 0) return owned
    }
    return allPolicyGroups.filter((pg) => (pg.originGroupId || 0) === 0)
  }, [policyMode, allPolicyGroups, isFullSub, activeGroup])
  const showPolicyTargets = policyMode && policyGroups.length > 0

  const strings = resolveStrings(settings?.language || 'ZH_CN')
  const stripEmojis = settings?.stripGroupEmojis !== false
  const [editing, setEditing] = useState<RoutingRule | null>(null)
  const [pendingDelete, setPendingDelete] = useState<RoutingRule | null>(null)
  const [updatingSrs, setUpdatingSrs] = useState(false)

  const enabledCount = rules.filter((r) => r.enabled).length
  const stripLabel = (raw: string) =>
    stripEmojis
      ? raw.replace(/^[\p{Emoji_Presentation}\p{Extended_Pictographic}\u{1F1E6}-\u{1F1FF}\uFE0F\uFE0E\u200D\s|｜\-–—•·]+/gu, '').trim() || raw
      : raw

  const outboundBadgeMeta = (ob: string) => {
    const o = ob.toLowerCase()
    if (o === 'proxy') return { label: strings.outboundProxy, color: 'var(--hb-primary)' }
    if (o === 'block') return { label: strings.outboundBlock, color: 'var(--hb-red)' }
    if (o === 'direct') return { label: strings.outboundDirect, color: 'var(--hb-green)' }
    if (ob.startsWith('pg:')) return { label: stripLabel(ob.slice(3)), color: 'var(--hb-primary)' }
    if (ob.startsWith('node:')) {
      const p = profiles.find((x) => x.id === Number(ob.slice(5)))
      return { label: p ? stripLabel(p.name) : ob, color: 'var(--hb-primary)' }
    }
    return { label: stripLabel(ob), color: 'var(--hb-primary)' }
  }

  const [showOverrides, setShowOverrides] = useState(false)
  const isEn = (settings?.language || '').toUpperCase().startsWith('EN')

  return (
    <PrismPageShell
      title={strings.rulesTitle}
      subtitle={strings.rulesActiveSummary(enabledCount, rules.length)}
      showBack={!embedded}
      onBack={goBack}
      embedded={embedded}
      actions={
        <div className="flex items-center gap-2">
          {policyMode && (
            <PrismPillButton size="sm" glyph="Tune" onClick={() => setShowOverrides(true)}>
              {isEn ? 'Overrides' : '配置覆写'}
            </PrismPillButton>
          )}
          <PrismPillButton
            size="sm"
            glyph="Download"
            disabled={updatingSrs}
            onClick={async () => {
              setUpdatingSrs(true)
              await updateRuleSets()
              setUpdatingSrs(false)
            }}
          >
            {updatingSrs ? strings.updatingRulesets : strings.updateRulesets}
          </PrismPillButton>
          <PrismPillButton size="sm" glyph="Sync" onClick={() => void resetDefaultRules()}>
            {strings.resetDefaults}
          </PrismPillButton>
          <PrismPillButton
            size="sm"
            variant="primary"
            glyph="Add"
            onClick={() => setEditing({ ...emptyRule(0), originGroupId: activeRuleOriginId })}
          >
            {strings.addRule}
          </PrismPillButton>
        </div>
      }
    >
      <PrismFluidGrid minItemWidth={440} maxCols={2} gap={12}>
        {rules.map((r) => {
          const badge = outboundBadgeMeta(r.outbound)
          const summaries = [
            r.ruleSets && `rule_set: ${r.ruleSets}`,
            r.domainSuffixes && `suffix: ${r.domainSuffixes}`,
            r.domains && `domain: ${r.domains}`,
            r.domainKeywords && `keyword: ${r.domainKeywords}`,
            r.ipCidrs && `ip_cidr: ${r.ipCidrs}`,
            r.ports && `port: ${r.ports}`,
            r.network && `net: ${r.network.toUpperCase()}`,
            r.processNames && `process: ${r.processNames}`,
            r.processPathRegexes && `proc_regex: ${r.processPathRegexes}`
          ].filter(Boolean)

          return (
            <PrismCard
              key={r.id}
              padding="px-4 py-3.5"
              radius={22}
              className={r.enabled ? '' : 'opacity-60'}
            >
              <div className="flex items-center justify-between gap-4">
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-2">
                    <span className="text-[14px] font-semibold truncate">
                      {r.name ? strings.presetRuleName(r.name) : strings.unnamedRule}
                    </span>
                    <TinyTagPill text={badge.label} accentColor={badge.color} />
                  </div>
                  <div className="text-[11.5px] hb-mono truncate mt-1" style={{ color: 'var(--hb-text-muted)' }}>
                    {summaries.join(', ') || strings.noMatchersHint}
                  </div>
                </div>

                <div className="flex items-center gap-2 shrink-0">
                  <PrismSwitch
                    checked={r.enabled}
                    onChange={(enabled) => void saveRule({ ...r, enabled })}
                  />
                  <PrismTooltip content={strings.edit}>
                    <button
                      type="button"
                      aria-label={strings.edit}
                      onClick={() => setEditing(structuredClone(r))}
                      className="h-8 w-8 rounded-full flex items-center justify-center cursor-pointer hb-interactive hover:opacity-85 active:scale-90"
                      style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text-muted)' }}
                    >
                      <HacIcon glyph="Edit" size={14} />
                    </button>
                  </PrismTooltip>
                  <PrismTooltip content={strings.delete}>
                    <button
                      type="button"
                      aria-label={strings.delete}
                      onClick={() => setPendingDelete(r)}
                      className="h-8 w-8 rounded-full flex items-center justify-center cursor-pointer hb-interactive hover:opacity-85 active:scale-90"
                      style={{ backgroundColor: 'rgba(255,59,48,0.12)', color: 'var(--hb-red)' }}
                    >
                      <HacIcon glyph="Delete" size={14} />
                    </button>
                  </PrismTooltip>
                </div>
              </div>
            </PrismCard>
          )
        })}
      </PrismFluidGrid>

      <PrismDialog
        open={Boolean(editing)}
        title={editing?.id ? strings.editRule : strings.addRule}
        onClose={() => setEditing(null)}
        widthClass="max-w-xl"
      >
        {editing && (
          <form
            className="space-y-3.5"
            onSubmit={async (e) => {
              e.preventDefault()
              await saveRule(editing)
              setEditing(null)
            }}
          >
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 items-end">
              <PrismTextField
                label={strings.ruleNameLabel}
                required
                value={editing.name}
                onChange={(v) => setEditing({ ...editing, name: v })}
              />
              <div>
                <label className="block text-[12px] font-medium mb-1.5 pl-1" style={{ color: 'var(--hb-text-muted)' }}>
                  {strings.ruleOutboundLabel}
                </label>
                <PrismSegmentedControl
                  fullWidth
                  value={['direct', 'proxy', 'block'].includes(editing.outbound) ? editing.outbound : ''}
                  options={[
                    { value: 'direct', label: strings.outboundDirect },
                    { value: 'proxy', label: strings.outboundProxy },
                    { value: 'block', label: strings.outboundBlock }
                  ]}
                  onChange={(v) => setEditing({ ...editing, outbound: v })}
                />
              </div>
            </div>

            {((showPolicyTargets && policyGroups.length > 0) || profiles.some((p) => p.protocol === 'CHAIN')) && (
              <div className="flex flex-wrap gap-1.5">
                {(showPolicyTargets ? policyGroups : []).map((pg) => {
                  const ref = `pg:${pg.tag}`
                  const active = editing.outbound === ref || editing.outbound === pg.tag
                  return (
                    <button
                      key={ref}
                      type="button"
                      onClick={() => setEditing({ ...editing, outbound: ref })}
                      className="px-2.5 py-1 rounded-[9px] text-[11.5px] cursor-pointer"
                      style={{
                        backgroundColor: active ? 'rgba(var(--hb-primary-rgb), 0.15)' : 'var(--hb-block)',
                        color: active ? 'var(--hb-primary)' : 'var(--hb-text-muted)',
                        fontWeight: active ? 600 : 500
                      }}
                    >
                      {stripLabel(pg.tag)}
                    </button>
                  )
                })}
                {profiles
                  .filter((p) => p.protocol === 'CHAIN')
                  .slice(0, 16)
                  .map((n) => {
                    const ref = `node:${n.id}`
                    const active = editing.outbound === ref
                    return (
                      <button
                        key={ref}
                        type="button"
                        onClick={() => setEditing({ ...editing, outbound: ref })}
                        className="px-2.5 py-1 rounded-[9px] text-[11.5px] cursor-pointer"
                        style={{
                          backgroundColor: active ? 'rgba(var(--hb-primary-rgb), 0.15)' : 'var(--hb-block)',
                          color: active ? 'var(--hb-primary)' : 'var(--hb-text-muted)',
                          fontWeight: active ? 600 : 500
                        }}
                      >
                        [CHAIN] {stripLabel(n.name)}
                      </button>
                    )
                  })}
              </div>
            )}

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <PrismTextField
                label={strings.ruleSetsLabel}
                mono
                value={editing.ruleSets}
                onChange={(v) => setEditing({ ...editing, ruleSets: v })}
                placeholder="geosite-cn, geoip-cn"
              />
              <PrismTextField
                label={strings.ruleSuffixesLabel}
                mono
                value={editing.domainSuffixes}
                onChange={(v) => setEditing({ ...editing, domainSuffixes: v })}
                placeholder="openai.com, github.com"
              />
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <PrismTextField
                label={strings.ruleDomainsLabel}
                mono
                value={editing.domains}
                onChange={(v) => setEditing({ ...editing, domains: v })}
                placeholder="api.example.com"
              />
              <PrismTextField
                label={strings.ruleKeywordsLabel}
                mono
                value={editing.domainKeywords}
                onChange={(v) => setEditing({ ...editing, domainKeywords: v })}
                placeholder="google, openai"
              />
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <PrismTextField
                label={strings.ruleCidrsLabel}
                mono
                value={editing.ipCidrs}
                onChange={(v) => setEditing({ ...editing, ipCidrs: v })}
                placeholder="10.0.0.0/8, 192.168.0.0/16"
              />
              <PrismTextField
                label={strings.rulePortsLabel}
                mono
                value={editing.ports}
                onChange={(v) => setEditing({ ...editing, ports: v })}
                placeholder="443, 80"
              />
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 items-end">
              <div>
                <label className="block text-[12px] font-medium mb-1.5 pl-1" style={{ color: 'var(--hb-text-muted)' }}>
                  {strings.ruleNetworkLabel}
                </label>
                <PrismSegmentedControl
                  fullWidth
                  value={editing.network}
                  options={[
                    { value: '', label: strings.ruleNetworkAny },
                    { value: 'tcp', label: 'TCP' },
                    { value: 'udp', label: 'UDP' }
                  ]}
                  onChange={(v) => setEditing({ ...editing, network: v })}
                />
              </div>
              <PrismTextField
                label={strings.ruleProcessNameLabel}
                mono
                value={editing.processNames}
                onChange={(v) => setEditing({ ...editing, processNames: v })}
                placeholder="chrome.exe"
              />
            </div>

            <PrismTextField
              label={strings.ruleProcessRegexLabel}
              mono
              value={editing.processPathRegexes}
              onChange={(v) => setEditing({ ...editing, processPathRegexes: v })}
              placeholder="(?i)^C:\\\\Program Files\\\\.*"
            />

            <div className="flex justify-end gap-2 pt-2">
              <PrismPillButton variant="ghost" onClick={() => setEditing(null)}>
                {strings.cancel}
              </PrismPillButton>
              <PrismPillButton type="submit" variant="primary">
                {strings.save}
              </PrismPillButton>
            </div>
          </form>
        )}
      </PrismDialog>
      <PrismDialog
        open={Boolean(pendingDelete)}
        title={strings.deleteRuleConfirmTitle}
        onClose={() => setPendingDelete(null)}
        widthClass="max-w-sm"
      >
        {pendingDelete && (
          <div className="space-y-4">
            <p className="text-[13.5px] leading-relaxed" style={{ color: 'var(--hb-text-muted)' }}>
              {strings.deleteRuleConfirmDesc(
                pendingDelete.name ? strings.presetRuleName(pendingDelete.name) : strings.unnamedRule
              )}
            </p>
            <div className="flex justify-end gap-2">
              <PrismPillButton variant="ghost" onClick={() => setPendingDelete(null)}>
                {strings.cancel}
              </PrismPillButton>
              <PrismPillButton
                variant="danger"
                onClick={() => {
                  const targetId = pendingDelete.id
                  setPendingDelete(null)
                  void deleteRule(targetId)
                }}
              >
                {strings.delete}
              </PrismPillButton>
            </div>
          </div>
        )}
      </PrismDialog>
      <OverridesDialog open={showOverrides} onClose={() => setShowOverrides(false)} />
    </PrismPageShell>
  )
}
