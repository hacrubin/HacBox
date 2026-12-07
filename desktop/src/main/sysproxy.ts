import { execFile, execFileSync } from 'node:child_process'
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
  private appliedOnce = false
  private queue: Promise<void> = Promise.resolve()

  constructor(private readonly getCoreBinaryPath: () => string) {}

  public syncFromSnapshot(snap: StateSnapshot): void {
    if (process.platform !== 'win32') return

    const wantEnable =
      snap.status.state === 'RUNNING' &&
      Boolean(snap.settings.systemProxyEnabled) &&
      snap.settings.mixedPort > 0

    const target = wantEnable ? `127.0.0.1:${snap.settings.mixedPort}` : null
    const extraBypass = wantEnable ? extractDirectBypassArg(snap.rules) : ''
    const key = target ? `${target}|${extraBypass}` : null
    if (!this.appliedOnce && key === null) {
      // Do not disturb existing OS proxy on cold startup while HacBox core is stopped
      this.appliedOnce = true
      return
    }
    if (this.appliedOnce && key === this.lastKey) {
      return
    }
    this.appliedOnce = true
    this.lastKey = key

    this.queue = this.queue
      .then(() => this.applyAsync(target, extraBypass))
      .catch(() => undefined)
  }

  public forceResync(snap: StateSnapshot): void {
    if (process.platform !== 'win32') return
    this.appliedOnce = false
    this.lastKey = null
    this.syncFromSnapshot(snap)
  }

  public clearSync(): void {
    if (process.platform !== 'win32') return
    if (this.lastKey === null) return
    const bin = this.getCoreBinaryPath()
    if (!existsSync(bin)) return
    try {
      execFileSync(bin, ['--clear-sysproxy'], { windowsHide: true, timeout: 3000 })
      this.lastKey = null
    } catch {
      // ignore during app shutdown
    }
  }

  private applyAsync(target: string | null, extraBypass: string): Promise<void> {
    const bin = this.getCoreBinaryPath()
    if (!existsSync(bin)) return Promise.resolve()
    const args = target
      ? extraBypass
        ? ['--set-sysproxy', target, '--sysproxy-bypass', extraBypass]
        : ['--set-sysproxy', target]
      : ['--clear-sysproxy']
    return new Promise((resolve) => {
      execFile(bin, args, { windowsHide: true, timeout: 4000 }, (err) => {
        if (err) {
          console.warn('[sysproxy] failed to apply', args.join(' '), err.message)
        }
        resolve()
      })
    })
  }
}
