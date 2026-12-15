import { execFile, execFileSync, type ChildProcess } from 'node:child_process'
import { existsSync } from 'node:fs'
import type { RoutingRule, StateSnapshot } from '../shared/types'

function extractDirectBypassArg(rules: RoutingRule[] | undefined): string {
  if (!rules || rules.length === 0) return ''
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
    if (!r.enabled || (r.outbound || '').trim().toLowerCase() !== 'direct') continue
    if (
      r.originGroupId ||
      r.ruleSets?.trim() ||
      r.ports?.trim() ||
      r.network?.trim() ||
      r.processNames?.trim() ||
      r.processPaths?.trim() ||
      r.processPathRegexes?.trim()
    ) {
      continue
    }
    for (const d of splitTokens(r.domains)) {
      add(d)
    }
    for (const s of splitTokens(r.domainSuffixes)) {
      const clean = s.replace(/^\.+/, '')
      if (clean) {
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
    const extraBypass = wantEnable ? extractDirectBypassArg(snap.rules) : ''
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
      ? `127.0.0.1:${snapshot.settings.mixedPort}|${extractDirectBypassArg(snapshot.rules)}`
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
