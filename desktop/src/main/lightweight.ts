import type { AppSettings } from '../shared/types'

export type LightweightMode = 'TRAY' | 'CORE'

function lightweightDelay(seconds?: number): number {
  if (!seconds || !Number.isInteger(seconds)) return 60
  return Math.max(1, Math.min(3600, seconds))
}

// Repeated snapshots must not postpone the deadline. A show, quit or settings
// change also invalidates an in-flight asynchronous core handoff.
export class LightweightController {
  private timer?: ReturnType<typeof setTimeout>
  private generation = 0
  private hidden = false
  private mode: LightweightMode | null = null
  private delay = 60

  constructor(private readonly enter: (mode: LightweightMode, current: () => boolean) => Promise<boolean>) {}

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
    if (hidden === this.hidden) return
    this.hidden = hidden
    this.schedule()
  }

  public isHidden(): boolean {
    return this.hidden
  }

  private schedule(delay = this.delay): void {
    if (this.timer) clearTimeout(this.timer)
    this.timer = undefined
    const generation = ++this.generation
    const mode = this.mode
    if (!mode || !this.hidden) return
    const current = () => generation === this.generation
    this.timer = setTimeout(async () => {
      this.timer = undefined
      if (!current()) return
      const done = await this.enter(mode, current).catch(() => false)
      if (!done && current()) this.schedule(Math.max(5, this.delay))
    }, delay * 1000)
  }
}
