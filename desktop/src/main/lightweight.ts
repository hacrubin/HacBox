import type { AppSettings } from '../shared/types'

export type LightweightMode = 'TRAY' | 'CORE'

export type LightweightResult = 'done' | 'busy' | 'blocked'

const RETRY_DELAY_MS = 3000
const MAX_RETRY_DELAY_MS = 60_000

function lightweightDelay(seconds?: number): number {
  if (!seconds || !Number.isInteger(seconds)) return 60
  return Math.max(1, Math.min(3600, seconds))
}

// Minimize and hide can both fire for the same window. Keep one deadline
// across both events, including any core transitions while the window is away.
export class LightweightController {
  private timer?: ReturnType<typeof setTimeout>
  private generation = 0
  private hiddenSince: number | null = null
  private entering = false
  private mode: LightweightMode | null = null
  private delay = 60

  constructor(
    private readonly enter: (mode: LightweightMode, current: () => boolean) => Promise<LightweightResult>
  ) {}

  public configure(settings: AppSettings, running: boolean): void {
    const keepCoreOnly = settings.lightweightMode === 'CORE' && running
    const mode = settings.autoLightweight ? (keepCoreOnly ? 'CORE' : 'TRAY') : null
    const delay = lightweightDelay(settings.lightweightDelaySec)
    if (this.mode === mode && this.delay === delay) return
    this.mode = mode
    this.delay = delay
    this.schedule()
  }

  public setHidden(hidden: boolean): void {
    if (hidden === this.isHidden()) return
    this.hiddenSince = hidden ? performance.now() : null
    this.schedule()
  }

  public isHidden(): boolean {
    return this.hiddenSince !== null
  }

  private schedule(retryMs = 0, nextBackoffMs = RETRY_DELAY_MS): void {
    if (this.timer) clearTimeout(this.timer)
    this.timer = undefined
    const generation = ++this.generation
    const mode = this.mode
    if (!mode || this.hiddenSince === null || this.entering) return

    const remaining = this.hiddenSince + this.delay * 1000 - performance.now()
    const current = () => generation === this.generation
    this.timer = setTimeout(async () => {
      if (!current()) return
      this.timer = undefined
      this.entering = true
      const result = await this.enter(mode, current).catch(() => 'blocked' as const)
      this.entering = false

      // An obsolete handoff must finish cancelling before its replacement
      // can prepare the same core. A menu or package operation is cheap to
      // recheck, but a blocked handoff may involve the daemon and OS proxy.
      if (!current()) {
        this.schedule()
      } else if (result === 'busy') {
        this.schedule(RETRY_DELAY_MS)
      } else if (result === 'blocked') {
        this.schedule(nextBackoffMs, Math.min(nextBackoffMs * 2, MAX_RETRY_DELAY_MS))
      }
    }, retryMs || Math.max(0, Math.ceil(remaining)))
  }
}
