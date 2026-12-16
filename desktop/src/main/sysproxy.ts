import { execFile, execFileSync, type ChildProcess } from 'node:child_process'
import { existsSync } from 'node:fs'
import type { RoutingRule, StateSnapshot } from '../shared/types'

function resolveActiveScopedRules(snap: StateSnapshot): RoutingRule[] {
  const all = snap.rules || []
  if (all.length === 0) return []
  const settings = snap.settings
  const groups = snap.groups || []
  const profiles = snap.profiles || []
  const routingProfiles = snap.routingProfiles || []

  let activeGroupId = 0
  if (settings.selectedProfileId) {
    const sel = profiles.find((p) => p.id === settings.selectedProfileId)
    if (sel && sel.groupId && groups.some((g) => g.id === sel.groupId)) {
      activeGroupId = sel.groupId
    }
  }
  if (!activeGroupId && settings.selectedGroupId && groups.some((g) => g.id === settings.selectedGroupId)) {
    activeGroupId = settings.selectedGroupId
  }
  if (!activeGroupId && groups.length > 0) {
    activeGroupId = groups[0].id
  }

  const activeGroup = groups.find((g) => g.id === activeGroupId)
  if (
    settings.policyGroupsEnabled &&
    activeGroup &&
    (activeGroup.importMode || '').toUpperCase() === 'FULL_CONFIG'
  ) {
    const owned = all.filter((r) => (r.originGroupId || 0) === activeGroup.id)
    if (owned.length > 0) {
      return owned
    }
  }

  const knownProfileIds = new Set(routingProfiles.map((rp) => (rp.id || '').trim()).filter(Boolean))
  const boundId = (activeGroup?.routingProfileId || '').trim()
  const globalId = (settings.activeRoutingProfileId || '').trim()
  let targetProfileId = 'default'
  if (boundId && (knownProfileIds.size === 0 || knownProfileIds.has(boundId))) {
    targetProfileId = boundId
  } else if (globalId && (knownProfileIds.size === 0 || knownProfileIds.has(globalId))) {
    targetProfileId = globalId
  }

  return all
    .filter((r) => (r.originGroupId || 0) === 0 && ((r.profileId || '').trim() || 'default') === targetProfileId)
    .slice()
    .sort((a, b) => (a.orderIndex ?? 0) - (b.orderIndex ?? 0) || (a.id ?? 0) - (b.id ?? 0))
}

function extractDirectBypassArg(snap: StateSnapshot): string {
  const mode = (snap.settings?.outboundMode || 'RULE').trim().toUpperCase()
  if (mode !== 'RULE') return ''
  if (Array.isArray(snap.effectiveSysProxyBypass)) {
    return snap.effectiveSysProxyBypass
      .map((s) => (s || '').trim())
      .filter(Boolean)
      .join(';')
  }

  const rules = resolveActiveScopedRules(snap)
  if (rules.length === 0) return ''

  const shadowedExact = new Set<string>()
  const shadowedSuffixes: string[] = []
  const shadowedKeywords: string[] = []
  const isShadowed = (host: string) => {
    const h = host.trim().replace(/^\.+/, '').toLowerCase()
    if (!h) return true
    if (shadowedExact.has(h)) return true
    for (const sfx of shadowedSuffixes) {
      if (h === sfx || h.endsWith(`.${sfx}`)) return true
    }
    for (const kw of shadowedKeywords) {
      if (h.includes(kw)) return true
    }
    return false
  }

  const seen = new Set<string>()
  const out: string[] = []
  const add = (raw: string) => {
    const clean = raw.trim().replace(/^\.+/, '')
    if (!clean) return
    const key = clean.toLowerCase()
    if (seen.has(key) || out.length >= 64) return
    seen.add(key)
    out.push(clean)
  }
  const splitTokens = (raw: string | undefined) =>
    (raw || '')
      .split(/[,;\r\n]+/)
      .map((s) => s.trim())
      .filter(Boolean)

  for (const r of rules) {
    if (!r.enabled) continue
    if ((r.outbound || '').trim().toLowerCase() !== 'direct') {
      // Stop emitting OS bypass exceptions once an earlier non-direct rule relies on matchers
      // that WinINet/OS proxy exceptions cannot evaluate safely.
      if (
        r.ruleSets?.trim() ||
        r.ports?.trim() ||
        r.network?.trim() ||
        r.ipCidrs?.trim() ||
        r.packages?.trim() ||
        r.processNames?.trim() ||
        r.processPaths?.trim() ||
        r.processPathRegexes?.trim()
      ) {
        break
      }
      for (const d of splitTokens(r.domains)) {
        const clean = d.replace(/^\.+/, '').toLowerCase()
        if (clean) shadowedExact.add(clean)
      }
      for (const s of splitTokens(r.domainSuffixes)) {
        const clean = s.replace(/^\.+/, '').toLowerCase()
        if (clean) shadowedSuffixes.push(clean)
      }
      for (const kw of splitTokens(r.domainKeywords)) {
        const clean = kw.toLowerCase()
        if (clean) shadowedKeywords.push(clean)
      }
      continue
    }
    if (
      r.originGroupId ||
      r.ruleSets?.trim() ||
      r.ports?.trim() ||
      r.network?.trim() ||
      r.ipCidrs?.trim() ||
      r.packages?.trim() ||
      r.processNames?.trim() ||
      r.processPaths?.trim() ||
      r.processPathRegexes?.trim()
    ) {
      continue
    }
    for (const d of splitTokens(r.domains)) {
      const clean = d.replace(/^\.+/, '')
      if (clean && !isShadowed(clean)) {
        add(clean)
      }
    }
    for (const s of splitTokens(r.domainSuffixes)) {
      const clean = s.replace(/^\.+/, '')
      if (!clean || isShadowed(clean)) continue
      if (shadowedKeywords.length > 0) continue
      const lc = clean.toLowerCase()
      let subShadowed = false
      for (const ex of shadowedExact) {
        if (ex === lc || ex.endsWith(`.${lc}`)) {
          subShadowed = true
          break
        }
      }
      if (!subShadowed) {
        for (const sfx of shadowedSuffixes) {
          if (sfx === lc || sfx.endsWith(`.${lc}`)) {
            subShadowed = true
            break
          }
        }
      }
      if (!subShadowed) {
        add(clean)
        add(`*.${clean}`)
      }
    }
  }
  return out.join(';')
}

/**
 * Manages Windows per-user WinINet system proxy from Electron Main (the interactive
 * desktop user session) so Connections\DefaultConnectionSettings and WM_SETTINGCHANGE
 * always take effect immediately in Chrome, Edge, Electron, and Windows Settings even
 * when hacbox-core runs in Session 0 as LocalSystem Windows Service.
 */
export class UserSessionSysProxy {
  private lastKey: string | null = null
  private confirmedKey: string | null = null
  private hasConfirmed = false
  private ownedProxy = false
  private appliedOnce = false
  private shuttingDown = false
  private inflightSet = false
  private activeChild: ChildProcess | null = null
  private queue: Promise<void> = Promise.resolve()

  constructor(private readonly getCoreBinaryPath: () => string) {}

  public syncFromSnapshot(snap: StateSnapshot): void {
    if (process.platform !== 'win32' || this.shuttingDown) return

    const wantEnable =
      snap.status.state === 'RUNNING' &&
      Boolean(snap.settings.systemProxyEnabled) &&
      snap.settings.mixedPort > 0

    const target = wantEnable ? `127.0.0.1:${snap.settings.mixedPort}` : null
    const extraBypass = wantEnable ? extractDirectBypassArg(snap) : ''
    const key = target ? `${target}|${extraBypass}` : null
    if (!this.appliedOnce && !this.ownedProxy && key === null) {
      // Do not disturb existing OS proxy on cold startup while HacBox core is stopped
      this.appliedOnce = true
      this.confirmedKey = null
      this.hasConfirmed = true
      return
    }
    this.appliedOnce = true

    this.queue = this.queue
      .then(async () => {
        if (this.shuttingDown) {
          return
        }
        // Deduplicate only against an actually confirmed OS state so a failed set/clear
        // helper call is retried on the next snapshot or forceResync.
        if (this.hasConfirmed && key === this.confirmedKey) {
          return
        }
        if (key === null && !this.ownedProxy) {
          this.confirmedKey = null
          this.hasConfirmed = true
          this.lastKey = null
          return
        }
        try {
          await this.applyAsync(target, extraBypass)
          if (this.shuttingDown) {
            return
          }
          this.confirmedKey = key
          this.hasConfirmed = true
          this.lastKey = key
          this.ownedProxy = key !== null
        } catch {
          // Keep confirmedKey/ownedProxy unchanged so subsequent syncs or forceResync retry.
        }
      })
      .catch(() => undefined)
  }

  public forceResync(snap: StateSnapshot): void {
    if (process.platform !== 'win32' || this.shuttingDown) return
    // Force re-application without erasing ownedProxy, so a previously failed clear still retries.
    this.hasConfirmed = false
    this.syncFromSnapshot(snap)
  }

  public async readyForBackground(snapshot: StateSnapshot): Promise<boolean> {
    if (process.platform !== 'win32') return true
    await this.queue
    if (this.shuttingDown || this.activeChild || !this.hasConfirmed) return false
    const expected = snapshot.settings.systemProxyEnabled
      ? `127.0.0.1:${snapshot.settings.mixedPort}|${extractDirectBypassArg(snapshot)}`
      : null
    return this.confirmedKey === expected
  }

  public clearSync(): void {
    if (process.platform !== 'win32') return
    this.shuttingDown = true
    if (this.activeChild) {
      try {
        this.activeChild.kill()
      } catch {
        // ignore if helper already exited
      }
      this.activeChild = null
    }
    if (!this.ownedProxy && this.lastKey === null && !this.inflightSet) return
    const bin = this.getCoreBinaryPath()
    if (!existsSync(bin)) return
    try {
      execFileSync(bin, ['--clear-sysproxy'], { windowsHide: true, timeout: 3000 })
      this.lastKey = null
      this.confirmedKey = null
      this.hasConfirmed = true
      this.ownedProxy = false
    } catch {
      // ignore during app shutdown
    }
  }

  private applyAsync(target: string | null, extraBypass: string): Promise<void> {
    if (this.shuttingDown && target !== null) {
      return Promise.reject(new Error('sysproxy shutting down'))
    }
    const bin = this.getCoreBinaryPath()
    if (!existsSync(bin)) {
      return Promise.reject(new Error(`hacbox-core binary not found at ${bin}`))
    }
    const args = target
      ? extraBypass
        ? ['--set-sysproxy', target, '--sysproxy-bypass', extraBypass]
        : ['--set-sysproxy', target]
      : ['--clear-sysproxy']
    if (target !== null) {
      this.inflightSet = true
    }
    return new Promise((resolve, reject) => {
      let child: ChildProcess | null = null
      let settled = false
      child =
        execFile(bin, args, { windowsHide: true, timeout: 4000 }, (err) => {
          settled = true
          if (child && this.activeChild === child) {
            this.activeChild = null
          }
          if (target !== null) {
            this.inflightSet = false
          }
          if (err) {
            console.warn('[sysproxy] failed to apply', args.join(' '), err.message)
            reject(err)
            return
          }
          if (target !== null && this.shuttingDown) {
            // An in-flight --set-sysproxy completed after clearSync() ran during shutdown;
            // immediately clear again so OS proxy is never left pointing at a dead local port.
            try {
              execFileSync(bin, ['--clear-sysproxy'], { windowsHide: true, timeout: 3000 })
            } catch {
              // ignore during shutdown
            }
            reject(new Error('sysproxy cleared during shutdown'))
            return
          }
          resolve()
        }) ?? null
      if (!settled) {
        this.activeChild = child
      }
    })
  }
}
