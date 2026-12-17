import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { createHash } from 'node:crypto'
import { EventEmitter, once } from 'node:events'
import { createReadStream, existsSync, readFileSync, statSync, unlinkSync } from 'node:fs'
import net from 'node:net'
import { join, resolve } from 'node:path'
import readline from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { app } from 'electron'
import { compareLogEntries, type CoreLogEntry, type StateSnapshot } from '../shared/types'

const MAX_STDERR_LOGS = 200
const MAX_RECENT_LOGS = 1000

interface PendingCall {
  resolve: (value: unknown) => void
  reject: (err: Error) => void
  timer: NodeJS.Timeout
}

export interface ServiceEndpointFile {
  addr: string
  token: string
  pid: number
  startedAt: number
  binaryPath?: string
  binarySha256?: string
}

export interface ServiceEndpointFreshnessInput {
  endpoint: ServiceEndpointFile
  expectedBinaryPath: string
  expectedBinarySha256: string | null
  expectedBinaryMtimeMs: number | null
  platform?: NodeJS.Platform
}

export interface ServiceEndpointFreshnessResult {
  fresh: boolean
  reason: 'ok' | 'missing-hash' | 'hash-mismatch' | 'path-mismatch' | 'mtime-stale'
}

export function isServiceEndpointFresh(input: ServiceEndpointFreshnessInput): ServiceEndpointFreshnessResult {
  const platform = input.platform || process.platform
  const normalizePath = (p: string): string => {
    const resolved = resolve(p.trim())
    return platform === 'win32' ? resolved.toLowerCase() : resolved
  }

  const epPath = typeof input.endpoint.binaryPath === 'string' ? input.endpoint.binaryPath.trim() : ''
  if (epPath && input.expectedBinaryPath && normalizePath(epPath) !== normalizePath(input.expectedBinaryPath)) {
    return { fresh: false, reason: 'path-mismatch' }
  }

  const expectedSha = (input.expectedBinarySha256 || '').trim().toLowerCase()
  if (expectedSha) {
    const epSha = typeof input.endpoint.binarySha256 === 'string' ? input.endpoint.binarySha256.trim().toLowerCase() : ''
    if (!epSha) {
      return { fresh: false, reason: 'missing-hash' }
    }
    if (epSha !== expectedSha) {
      return { fresh: false, reason: 'hash-mismatch' }
    }
    return { fresh: true, reason: 'ok' }
  }

  if (
    input.expectedBinaryMtimeMs !== null &&
    input.endpoint.startedAt > 0 &&
    input.endpoint.startedAt + 2000 < input.expectedBinaryMtimeMs
  ) {
    return { fresh: false, reason: 'mtime-stale' }
  }
  return { fresh: true, reason: 'ok' }
}

function sha256File(filePath: string): Promise<string> {
  return new Promise((resolveHash, rejectHash) => {
    const hash = createHash('sha256')
    const stream = createReadStream(filePath)
    stream.on('data', (chunk) => hash.update(chunk))
    stream.on('end', () => resolveHash(hash.digest('hex').toLowerCase()))
    stream.on('error', rejectHash)
  })
}

export class CoreClient extends EventEmitter {
  private child: ChildProcessWithoutNullStreams | null = null
  private socket: net.Socket | null = null
  private rl: readline.Interface | null = null
  private nextId = 1
  private pending = new Map<number, PendingCall>()
  private mode: 'service' | 'stdio' = 'stdio'
  private shuttingDown = false
  private startPromise: Promise<void> | null = null
  private desiredLogStream = false
  private logStreamSeq = 0
  private hasConnectedOnce = false
  private stderrLogSeq = 0
  private stderrRing: Array<CoreLogEntry | undefined> = []
  private stderrHead = 0
  private stderrCount = 0
  private staleServiceSkipped = false
  private background: { pid: number; legacy: boolean } | null = null
  private privilegeChanged = false
  private resumeAfterUpgrade = false
  private binaryHashCache: { path: string; size: number; mtimeMs: number; sha256: string } | null = null

  public readonly dataDir: string
  public readonly rulesetDir: string
  public readonly coreBinaryPath: string

  constructor() {
    super()
    this.dataDir = join(app.getPath('appData'), 'HacBox')
    this.coreBinaryPath = this.resolveCoreBinary()
    this.rulesetDir = this.resolveRulesetDir()
  }

  private resolveCoreBinary(): string {
    const binName = process.platform === 'win32' ? 'hacbox-core.exe' : 'hacbox-core'
    const candidates = app.isPackaged
      ? [
          join(process.resourcesPath, 'bin', binName),
          join(process.resourcesPath, binName)
        ]
      : [
          resolve(app.getAppPath(), 'resources', 'bin', binName),
          resolve(process.cwd(), 'resources', 'bin', binName)
        ]
    for (const c of candidates) {
      if (existsSync(c)) return c
    }
    return candidates[0]
  }

  private resolveRulesetDir(): string {
    const candidates = app.isPackaged
      ? [join(process.resourcesPath, 'rulesets')]
      : [
          resolve(app.getAppPath(), 'resources', 'rulesets'),
          resolve(app.getAppPath(), '..', 'app', 'src', 'main', 'assets', 'rulesets'),
          resolve(process.cwd(), 'resources', 'rulesets')
        ]
    for (const c of candidates) {
      if (existsSync(c)) return c
    }
    return candidates[0]
  }

  public getMode(): 'service' | 'stdio' {
    return this.mode
  }

  public isStaleServiceSkipped(): boolean {
    return this.staleServiceSkipped
  }

  private async getExpectedBinaryInfo(): Promise<{ sha256: string | null; mtimeMs: number | null }> {
    if (!existsSync(this.coreBinaryPath)) {
      return { sha256: null, mtimeMs: null }
    }
    try {
      const st = statSync(this.coreBinaryPath)
      if (
        this.binaryHashCache &&
        this.binaryHashCache.path === this.coreBinaryPath &&
        this.binaryHashCache.size === st.size &&
        this.binaryHashCache.mtimeMs === st.mtimeMs
      ) {
        return { sha256: this.binaryHashCache.sha256, mtimeMs: st.mtimeMs }
      }
      const sha256 = await sha256File(this.coreBinaryPath)
      this.binaryHashCache = { path: this.coreBinaryPath, size: st.size, mtimeMs: st.mtimeMs, sha256 }
      return { sha256, mtimeMs: st.mtimeMs }
    } catch {
      return { sha256: null, mtimeMs: null }
    }
  }

  public connect(): Promise<{ mode: 'service' | 'stdio' }> {
    return this.start(false)
  }

  public reconnect(): Promise<{ mode: 'service' | 'stdio' }> {
    return this.start(true)
  }

  private async start(reconnect: boolean): Promise<{ mode: 'service' | 'stdio' }> {
    if (this.shuttingDown) throw new Error('Core client is shutting down')
    if (!this.startPromise) {
      // A privilege change also replaces the process on macOS. Keep incoming
      // renderer calls queued until the old owner has released its resources.
      this.startPromise = this.doConnect(reconnect).finally(() => {
        this.startPromise = null
      })
    }
    await this.startPromise
    return { mode: this.mode }
  }

  private async doConnect(reconnect: boolean): Promise<void> {
    if (reconnect) {
      if (this.privilegeChanged && this.background && this.socket) {
        await this.exitBackground(this.background)
      }
      this.disconnectTransport(false)
    }
    if (this.socket || this.child) return

    this.staleServiceSkipped = false
    this.background = null
    const connected = (await this.tryConnectService(true)) || (await this.tryConnectService(false))
    if (this.shuttingDown) return
    if (connected) {
      this.mode = 'service'
    } else {
      await this.spawnStdioCore()
      this.mode = 'stdio'
    }
    this.privilegeChanged = false

    if (this.resumeAfterUpgrade) {
      this.resumeAfterUpgrade = false
      try {
        const snap = await this.sendRawCall<StateSnapshot>('state/get')
        if (!this.shuttingDown && !this.staleServiceSkipped && snap.status.state === 'STOPPED') {
          await this.sendRawCall('core/start')
        }
      } catch (err) {
        // Keep the new core transport alive even if resuming fails (e.g. macOS TUN after upgrade).
        console.warn('[core-client] failed to resume core after upgrade:', err)
      }
    }

    const isReconnect = this.hasConnectedOnce
    this.hasConnectedOnce = true
    let syncedLogStream = false
    if (this.desiredLogStream) {
      syncedLogStream = true
      await this.sendRawCall('logs/setStream', { enabled: true }, 2500).catch(() => undefined)
    }
    if (syncedLogStream && !this.desiredLogStream) {
      await this.sendRawCall('logs/setStream', { enabled: false }, 2500).catch(() => undefined)
    }
    if (isReconnect) {
      this.emit('event', { method: 'event/coreReconnected', params: { mode: this.mode } })
    }
  }

  private async tryConnectService(background: boolean): Promise<boolean> {
    const epPath = join(this.dataDir, background ? 'background-endpoint.json' : 'service-endpoint.json')
    let ep: ServiceEndpointFile
    try {
      ep = JSON.parse(readFileSync(epPath, 'utf-8')) as ServiceEndpointFile
    } catch (err) {
      // Older releases could leave a partial JSON file after an abrupt exit.
      if (background && !(err instanceof SyntaxError) && (err as NodeJS.ErrnoException).code !== 'ENOENT') {
        throw new Error('Cannot read the background core endpoint')
      }
      return false
    }
    const port = Number(/^127\.0\.0\.1:(\d+)$/.exec(ep?.addr)?.[1])
    if (
      !Number.isInteger(port) || port <= 0 || port > 65535 ||
      typeof ep.token !== 'string' || !ep.token || !Number.isSafeInteger(ep.pid) || ep.pid <= 0
    ) {
      if (background) throw new Error('Invalid background core endpoint')
      return false
    }

    // ZIP extraction may preserve CI timestamps. Prefer the actual binary hash.
    const binInfo = await this.getExpectedBinaryInfo()
    const check = isServiceEndpointFresh({
      endpoint: ep,
      expectedBinaryPath: this.coreBinaryPath,
      expectedBinarySha256: binInfo.sha256,
      expectedBinaryMtimeMs: binInfo.mtimeMs
    })
    if (!background && !check.fresh) {
      this.staleServiceSkipped = true
      console.warn(`[core-client] skipping stale HacBoxCoreService (${check.reason})`)
      return false
    }

    const sock = net.createConnection({ host: '127.0.0.1', port })
    try {
      await once(sock, 'connect', { signal: AbortSignal.timeout(background ? 4000 : 1200) })
    } catch (err) {
      sock.destroy()
      if (!background) return false
      // A recycled PID says nothing about ownership. Only a refused connection
      // proves that this listener is gone. A timeout may still have a live owner.
      if ((err as NodeJS.ErrnoException).code !== 'ECONNREFUSED') {
        throw new Error('Background core did not respond')
      }
      try {
        const current = JSON.parse(readFileSync(epPath, 'utf-8')) as ServiceEndpointFile
        if (current.token !== ep.token || current.addr !== ep.addr) throw new Error('Background core changed')
        unlinkSync(epPath)
      } catch (err) {
        if ((err as NodeJS.ErrnoException).code !== 'ENOENT') {
          throw new Error('Cannot discard the stale background endpoint')
        }
      }
      return false
    }

    let attached = false
    this.socket = sock
    this.attachReader(sock, () => attached)
    sock.on('error', () => sock.destroy())
    sock.once('close', () => {
      if (this.socket !== sock) return
      this.socket = null
      this.background = null
      this.rejectAllPending(new Error('Core service disconnected'))
      if (attached && !this.shuttingDown) {
        this.emit('event', {
          method: 'event/coreDisconnected',
          params: { message: 'Core service disconnected' }
        })
        setTimeout(() => {
          void this.connect().catch(() => undefined)
        }, 800)
      }
    })
    try {
      const auth = await this.sendRawCall<{ ok: boolean; background?: boolean; pid?: number }>(
        'auth', { token: ep.token }, 2500
      )
      if (
        auth?.ok !== true ||
        (auth.background !== undefined && auth.background !== background) ||
        (auth.pid !== undefined && auth.pid !== ep.pid)
      ) {
        throw new Error('Unexpected core endpoint identity')
      }
      const owner = background ? { pid: ep.pid, legacy: auth.background === undefined } : null
      if (owner && (!check.fresh || this.privilegeChanged)) {
        if (!binInfo.sha256) throw new Error('Replacement core unavailable')
        const resume =
          !this.privilegeChanged && (await this.sendRawCall<StateSnapshot>('state/get')).status.state === 'RUNNING'
        await this.exitBackground(owner)
        this.resumeAfterUpgrade = resume
        return false
      }
      this.background = owner
      attached = true
      return true
    } catch (err) {
      if (this.socket === sock) this.disconnectTransport(true)
      if (background) throw err
      return false
    }
  }

  private async exitBackground(owner: { pid: number; legacy: boolean }): Promise<void> {
    // Only a user background listener accepts this RPC. A generic core/stop
    // could stop an installed service if its endpoint was copied by mistake.
    const accepted = await this.sendRawCall<boolean>('core/exitBackground', {}, 5000)
    if (!accepted) throw new Error('Core declined background exit')
    this.disconnectTransport(true)
    const path = join(this.dataDir, 'background-endpoint.json')
    const deadline = Date.now() + 6000
    while (Date.now() < deadline) {
      if (!existsSync(path)) {
        if (!owner.legacy) return
        // Older cores removed their file before stopping the engine. Only
        // after authenticated exit do we also wait for that process to finish.
        try {
          process.kill(owner.pid, 0)
        } catch (err) {
          if ((err as NodeJS.ErrnoException).code === 'ESRCH') return
        }
      }
      await delay(50)
    }
    throw new Error('Background core has not finished shutting down')
  }

  private async spawnStdioCore(): Promise<void> {
    if (!existsSync(this.coreBinaryPath)) {
      throw new Error(`hacbox-core binary not found at ${this.coreBinaryPath}`)
    }

    const args = [
      '--stdio',
      '--data-dir',
      this.dataDir,
      '--ruleset-dir',
      this.rulesetDir
    ]

    const child = spawn(this.coreBinaryPath, args, {
      // Normal stdio EOF still stops the independent process unless the
      // desktop has explicitly prepared an authenticated handoff.
      detached: true,
      stdio: ['pipe', 'pipe', 'pipe'],
      windowsHide: true
    })

    this.child = child
    this.attachReader(child.stdout, () => this.child === child)

    // A failed write can reach both the RPC callback and the stream. Only
    // the current child owns the transport, including during a handoff.
    const disconnected = (err: Error) => {
      if (this.child !== child) return
      this.disconnectTransport(false, err)
      if (!this.shuttingDown && child.pid) {
        setTimeout(() => {
          void this.connect().catch(() => undefined)
        }, 1000)
      }
    }
    child.on('error', disconnected)
    child.stdin.on('error', disconnected)
    child.on('exit', (code, signal) => {
      disconnected(new Error(`hacbox-core exited (${signal || `code ${code}`})`))
    })

    child.stderr.on('data', (chunk: Buffer) => {
      const text = chunk.toString('utf-8').trim()
      if (text) {
        const entry = this.recordStderrLog(`[core] ${text}`)
        this.emit('event', {
          method: 'event/log',
          params: entry
        })
      }
    })

    await this.sendRawCall('ping', {}, 5000)
  }

  private attachReader(stream: NodeJS.ReadableStream, acceptEvents = () => true): void {
    this.rl?.close()
    const rl = readline.createInterface({ input: stream, crlfDelay: Infinity })
    this.rl = rl
    rl.on('line', (line) => {
      const trimmed = line.trim()
      if (!trimmed) return
      let msg: {
        id?: number
        method?: string
        params?: unknown
        result?: unknown
        error?: { code: number; message: string }
      }
      try {
        msg = JSON.parse(trimmed)
      } catch {
        return
      }
      if (typeof msg.id === 'number') {
        const pending = this.pending.get(msg.id)
        if (!pending) return
        this.pending.delete(msg.id)
        clearTimeout(pending.timer)
        if (msg.error) {
          pending.reject(new Error(msg.error.message || 'Core RPC error'))
        } else {
          pending.resolve(msg.result)
        }
      } else if (msg.method && acceptEvents()) {
        if (msg.method === 'event/stats' && this.stderrCount > 0 && msg.params && typeof msg.params === 'object') {
          const st = msg.params as { logCount?: number }
          if (typeof st.logCount === 'number') {
            msg.params = { ...st, logCount: Math.min(MAX_RECENT_LOGS, st.logCount + this.stderrCount) }
          }
        }
        this.emit('event', { method: msg.method, params: msg.params })
      }
    })
  }

  public async call<T = unknown>(method: string, params?: unknown, timeoutMs = 35000): Promise<T> {
    if (method === 'logs/setStream') {
      const enabled = Boolean((params as { enabled?: unknown } | undefined)?.enabled)
      const seq = ++this.logStreamSeq
      this.desiredLogStream = enabled
      if (this.startPromise || (!this.socket && !this.child)) {
        await this.connect()
      }
      if (seq !== this.logStreamSeq) {
        return { enabled: this.desiredLogStream } as T
      }
      return this.sendRawCall<T>(method, { enabled: this.desiredLogStream }, timeoutMs)
    }
    if (method === 'logs/recent') {
      try {
        if (this.startPromise || (!this.socket && !this.child)) {
          await this.connect()
        }
        const recent = await this.sendRawCall<CoreLogEntry[]>(method, params, timeoutMs)
        return this.mergeStderrLogs(recent) as T
      } catch (err) {
        if (this.stderrCount > 0) {
          // A single logs/recent RPC error/timeout is not a transport disconnect; return stderr
          // fallback without falsely marking a live core transport as disconnected.
          return this.snapshotStderrLogs() as T
        }
        throw err
      }
    }
    if (method === 'logs/clear') {
      const clearWatermark = this.stderrLogSeq
      if (this.startPromise || (!this.socket && !this.child)) {
        await this.connect()
      }
      const result = await this.sendRawCall<T>(method, params, timeoutMs)
      this.clearStderrLogsUpTo(clearWatermark)
      return result
    }
    if (this.startPromise || (!this.socket && !this.child)) {
      await this.connect()
    }
    const result = await this.sendRawCall<T>(method, params, timeoutMs)
    if (method === 'privilege/install' || method === 'privilege/uninstall') this.privilegeChanged = true
    return result
  }

  private recordStderrLog(message: string): CoreLogEntry {
    // Negative monotonic IDs never collide with Go LogHub's positive IDs or same-ms stderr chunks.
    const entry: CoreLogEntry = {
      id: --this.stderrLogSeq,
      timestampMs: Date.now(),
      level: 3,
      message
    }
    if (this.stderrCount < MAX_STDERR_LOGS) {
      const idx = (this.stderrHead + this.stderrCount) % MAX_STDERR_LOGS
      this.stderrRing[idx] = entry
      this.stderrCount += 1
    } else {
      this.stderrRing[this.stderrHead] = entry
      this.stderrHead = (this.stderrHead + 1) % MAX_STDERR_LOGS
    }
    return entry
  }

  private snapshotStderrLogs(): CoreLogEntry[] {
    if (this.stderrCount === 0) return []
    const out = new Array<CoreLogEntry>(this.stderrCount)
    for (let i = 0; i < this.stderrCount; i++) {
      out[i] = this.stderrRing[(this.stderrHead + i) % MAX_STDERR_LOGS] as CoreLogEntry
    }
    return out
  }

  private clearStderrLogsUpTo(watermark: number): void {
    if (this.stderrCount === 0) return
    const kept: CoreLogEntry[] = []
    for (let i = 0; i < this.stderrCount; i++) {
      const entry = this.stderrRing[(this.stderrHead + i) % MAX_STDERR_LOGS]
      // IDs decrement (-1, -2, ...); entries strictly below watermark arrived AFTER clear began.
      if (entry && entry.id < watermark) {
        kept.push(entry)
      }
    }
    this.stderrRing.length = 0
    this.stderrHead = 0
    this.stderrCount = 0
    for (const entry of kept) {
      this.stderrRing[this.stderrCount] = entry
      this.stderrCount += 1
    }
  }

  private mergeStderrLogs(recent: CoreLogEntry[] | null | undefined): CoreLogEntry[] {
    const coreLogs = Array.isArray(recent) ? recent : []
    if (this.stderrCount === 0) {
      return coreLogs
    }
    const merged = [...coreLogs, ...this.snapshotStderrLogs()]
    merged.sort(compareLogEntries)
    return merged.length > MAX_RECENT_LOGS ? merged.slice(-MAX_RECENT_LOGS) : merged
  }

  private sendRawCall<T = unknown>(method: string, params?: unknown, timeoutMs = 35000): Promise<T> {
    const writer = this.socket ?? this.child?.stdin
    if (!writer || writer.destroyed) {
      return Promise.reject(new Error('hacbox-core transport is not connected'))
    }
    const id = this.nextId++
    const payload = JSON.stringify({ jsonrpc: '2.0', id, method, params: params ?? {} }) + '\n'
    return new Promise<T>((resolveCall, rejectCall) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        rejectCall(new Error(`RPC timeout (${method})`))
      }, timeoutMs)

      this.pending.set(id, {
        resolve: (v) => resolveCall(v as T),
        reject: rejectCall,
        timer
      })

      writer.write(payload, (err) => {
        if (err) {
          const p = this.pending.get(id)
          if (p) {
            this.pending.delete(id)
            clearTimeout(p.timer)
            p.reject(err)
          }
        }
      })
    })
  }

  private rejectAllPending(err: Error): void {
    for (const [id, p] of this.pending.entries()) {
      clearTimeout(p.timer)
      p.reject(err)
      this.pending.delete(id)
    }
  }

  private disconnectTransport(silent: boolean, error = new Error('Transport disconnected')): void {
    const hadTransport = Boolean(this.socket || this.child)
    this.background = null
    this.rl?.close()
    this.rl = null
    if (this.socket) {
      this.socket.destroy()
      this.socket = null
    }
    if (this.child) {
      const ch = this.child
      this.child = null
      try {
        ch.stdin.end()
        ch.kill('SIGTERM')
      } catch {
        // ignore
      }
    }
    this.rejectAllPending(error)
    if (hadTransport && !this.shuttingDown && !silent) {
      this.emit('event', {
        method: 'event/coreDisconnected',
        params: { message: error.message }
      })
    }
  }

  public async prepareBackground(): Promise<boolean> {
    if (this.shuttingDown || this.startPromise || this.pending.size > 0 || this.staleServiceSkipped) {
      return false
    }
    if (this.socket) return !this.socket.destroyed && !this.privilegeChanged
    const child = this.child
    if (!child) return false
    try {
      const ready = await this.sendRawCall<boolean>('core/prepareBackground', {}, 5000)
      return ready && !this.shuttingDown && child === this.child
    } catch {
      this.cancelBackground()
      return false
    }
  }

  public cancelBackground(): void {
    if (this.child && !this.shuttingDown) {
      void this.sendRawCall('core/cancelBackground', {}, 2500).catch(() => undefined)
    }
  }

  public detachBackground(): boolean {
    if (this.shuttingDown || this.startPromise || this.pending.size > 0 || this.privilegeChanged) return false
    if (!this.child && (!this.socket || this.socket.destroyed)) return false
    this.shuttingDown = true
    const child = this.child
    this.child = null
    if (child) {
      child.stdin.end()
      child.unref()
    }
    this.disconnectTransport(false)
    return true
  }

  public async shutdown(): Promise<void> {
    this.shuttingDown = true
    await this.startPromise?.catch(() => undefined)
    if (this.child) {
      // Normal Quit may race prepareBackground. Cancel in FIFO order before EOF.
      await this.sendRawCall('core/cancelBackground', {}, 2500).catch(() => undefined)
    }
    if (this.background && this.socket) {
      await this.exitBackground(this.background).catch(() => undefined)
    } else if (this.socket || this.child) {
      await this.sendRawCall('core/stop', {}, 3000).catch(() => undefined)
    }
    this.disconnectTransport(false)
  }
}
