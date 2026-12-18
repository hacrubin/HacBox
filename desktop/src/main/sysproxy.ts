import { execFile, execFileSync, type ChildProcess } from 'node:child_process'
import { existsSync } from 'node:fs'
import type { RoutingRule, StateSnapshot, SystemProxyCheck } from '../shared/types'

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

const VERIFY_DELAY_MS = 2500
const RETRY_DELAYS_MS = [1000, 3000]
const PROXY_CHANGED = 3 // sysproxy.ProxyChangedExitCode

interface ProxyTarget {
  target: string | null
  bypass: string
  key: string | null
}

function proxyTarget(snap: StateSnapshot): ProxyTarget {
  const { settings, status } = snap
  if (status.state !== 'RUNNING' || !settings.systemProxyEnabled || settings.mixedPort <= 0) {
    return { target: null, bypass: '', key: null }
  }
  const target = `127.0.0.1:${settings.mixedPort}`
  const bypass = extractDirectBypassArg(snap)
  return { target, bypass, key: `${target}|${bypass}` }
}

/**
 * Manages Windows per-user WinINet system proxy from Electron Main (the interactive
 * desktop user session) so Connections\DefaultConnectionSettings and WM_SETTINGCHANGE
 * always take effect immediately in Chrome, Edge, Electron, and Windows Settings even
 * when hacbox-core runs in Session 0 as LocalSystem Windows Service.
 */
export class UserSessionSysProxy {
  private desired?: ProxyTarget
  private beforeRestart?: ProxyTarget
  private check: SystemProxyCheck = 'OFF'
  private ownedTarget: string | null = null
  private inflightTarget: string | null = null
  private shuttingDown = false
  private activeChild: ChildProcess | null = null
  private timer?: ReturnType<typeof setTimeout>
  private queue: Promise<void> = Promise.resolve()

  constructor(
    private readonly getCoreBinaryPath: () => string,
    private readonly onCheck?: (check: SystemProxyCheck) => void
  ) {}

  public get state(): SystemProxyCheck {
    return this.check
  }

  private report(check: SystemProxyCheck): void {
    if (this.check === check || this.shuttingDown) return
    this.check = check
    this.onCheck?.(check)
  }

  public syncFromSnapshot(snap: StateSnapshot): void {
    this.syncSnapshot(snap, false)
  }

  public forceResync(snap: StateSnapshot): void {
    this.syncSnapshot(snap, true)
  }

  private syncSnapshot(snap: StateSnapshot, force: boolean): void {
    if (process.platform !== 'win32' || this.shuttingDown) return
    const { settings, status } = snap
    const previous = this.desired ?? this.beforeRestart
    // A failed attempt can briefly report STOPPED while the wake retry is pending.
    // Retire the old work without releasing the proxy or forgetting its owner.
    if (settings.systemProxyEnabled && (
      status.state === 'STARTING' || (status.state === 'STOPPED' && status.systemProxyWaiting)
    )) {
      this.cancelPending()
      this.beforeRestart = previous
      return
    }

    const next = proxyTarget(snap)
    if (!force && this.desired?.key === next.key) return
    // An explicit enable or port change may replace the current proxy. Reattaching
    // to an existing core and changing only bypass rules require an ownership check.
    const restore = force || !previous || previous.target === next.target
    this.cancelPending()
    this.desired = next
    this.report(next.target ? 'CHECKING' : 'OFF')
    this.enqueue(next, restore, 0, restore && next.target !== null)
  }

  public cancelPending(): void {
    if (this.timer) clearTimeout(this.timer)
    this.timer = undefined
    this.desired = undefined
    this.beforeRestart = undefined
  }

  private enqueue(next: ProxyTarget, restore: boolean, attempt: number, verify: boolean): void {
    // A newer wake owns its own check, even if an older helper finishes with the same key.
    this.queue = this.queue.then(async () => {
      if (this.shuttingDown || next !== this.desired) return
      const { target, bypass } = next
      const endpoint = target || this.ownedTarget
      if (!endpoint) return

      try {
        await this.applyAsync(endpoint, bypass, restore, !target)
        this.ownedTarget = target
      } catch (err) {
        if ((err as { code?: number }).code === PROXY_CHANGED) {
          // PAC and a manual proxy can coexist. The guarded clear will remove
          // only our own LAN endpoint, leaving any automatic settings intact.
          this.ownedTarget = target
          if (next === this.desired && target) this.report('EXTERNAL')
          return
        }
        // A timeout may follow a successful write. Cleanup still checks the
        // endpoint in WinINet before touching it.
        if (target && !this.ownedTarget) this.ownedTarget = target
        if (next !== this.desired || this.shuttingDown) return
        if (attempt < RETRY_DELAYS_MS.length) {
          this.schedule(next, RETRY_DELAYS_MS[attempt], attempt + 1, verify)
        } else {
          console.warn('[sysproxy] failed to synchronize Windows proxy after retries')
          this.report('FAILED')
        }
        return
      }

      if (next !== this.desired || this.shuttingDown) return
      this.report(target ? 'ACTIVE' : 'OFF')
      // Network profiles can settle after the resume notification. Check once more
      // without retaining the full snapshot or polling throughout the session.
      if (verify) this.schedule(next, VERIFY_DELAY_MS, 0, false)
    })
  }

  private schedule(next: ProxyTarget, delay: number, attempt: number, verify: boolean): void {
    this.timer = setTimeout(() => {
      this.timer = undefined
      this.enqueue(next, true, attempt, verify)
    }, delay)
  }

  public async readyForBackground(snap: StateSnapshot): Promise<boolean> {
    if (process.platform !== 'win32') return true
    const next = this.desired
    const expected = proxyTarget(snap)
    if (!next || next.key !== expected.key) return false
    await this.queue
    if (this.shuttingDown || next !== this.desired || this.timer || this.check === 'EXTERNAL') return false
    if (next.target) {
      // The last successful write may predate a Windows network change.
      this.enqueue(next, true, 0, false)
      await this.queue
    }
    return !this.shuttingDown && next === this.desired && !this.timer && this.check === (next.target ? 'ACTIVE' : 'OFF')
  }

  public clearSync(): void {
    if (process.platform !== 'win32') return
    this.shuttingDown = true
    this.cancelPending()
    if (this.activeChild) {
      try {
        this.activeChild.kill()
      } catch {
        // The helper may already have exited.
      }
      this.activeChild = null
    }
    const pending = this.inflightTarget
    if (pending) this.clearOwned(pending)
    if (this.ownedTarget && this.ownedTarget !== pending) this.clearOwned(this.ownedTarget)
  }

  private clearOwned(owner: string): void {
    const bin = this.getCoreBinaryPath()
    if (!existsSync(bin)) return
    try {
      execFileSync(bin, ['--clear-sysproxy', '--sync-sysproxy', owner], { windowsHide: true, timeout: 3000 })
      if (this.ownedTarget === owner) this.ownedTarget = null
    } catch {
      // Another application may have taken ownership before shutdown.
    }
  }

  private applyAsync(endpoint: string, bypass: string, restore: boolean, clear: boolean): Promise<void> {
    const bin = this.getCoreBinaryPath()
    if (!existsSync(bin)) return Promise.reject(new Error('hacbox-core binary not found'))
    const args = clear
      ? ['--clear-sysproxy', '--sync-sysproxy', endpoint]
      : [restore ? '--sync-sysproxy' : '--set-sysproxy', endpoint]
    if (bypass) args.push('--sysproxy-bypass', bypass)
    this.inflightTarget = clear ? null : endpoint
    return new Promise((resolve, reject) => {
      this.activeChild = execFile(bin, args, { windowsHide: true, timeout: 4000 }, (err) => {
        this.activeChild = null
        this.inflightTarget = null
        if (!err && !clear && this.shuttingDown) this.clearOwned(endpoint)
        if (err) reject(err)
        else resolve()
      })
    })
  }
}
