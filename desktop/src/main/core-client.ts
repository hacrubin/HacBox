import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { createHash } from 'node:crypto'
import { EventEmitter } from 'node:events'
import { createReadStream, existsSync, readFileSync, statSync } from 'node:fs'
import net from 'node:net'
import { join, resolve } from 'node:path'
import readline from 'node:readline'
import { app } from 'electron'
import { compareLogEntries, type CoreLogEntry } from '../shared/types'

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

  public async connect(): Promise<{ mode: 'service' | 'stdio' }> {
    if (this.startPromise) {
      await this.startPromise
      return { mode: this.mode }
    }
    this.startPromise = this.doConnect()
    try {
      await this.startPromise
      return { mode: this.mode }
    } finally {
      this.startPromise = null
    }
  }

  public async reconnect(): Promise<{ mode: 'service' | 'stdio' }> {
    this.disconnectTransport(false)
    return this.connect()
  }

  private async doConnect(): Promise<void> {
    if (this.socket || this.child) return

    // 1. Try connecting to elevated Windows Service (HacBoxCoreService) if active
    const connectedSvc = await this.tryConnectService()
    if (connectedSvc) {
      this.mode = 'service'
    } else {
      // 2. Fallback to JSON-RPC stdio child process
      await this.spawnStdioCore()
      this.mode = 'stdio'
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

  private async tryConnectService(): Promise<boolean> {
    this.staleServiceSkipped = false
    const epPath = join(this.dataDir, 'service-endpoint.json')
    if (!existsSync(epPath)) return false

    let ep: ServiceEndpointFile
    try {
      ep = JSON.parse(readFileSync(epPath, 'utf-8')) as ServiceEndpointFile
      if (!ep.addr || !ep.token) return false
      // Skip stale service instances started from an older or relocated hacbox-core.exe binary.
      // Rely on binary SHA-256 + path rather than mtime alone, because ZIP extraction preserves
      // CI build timestamps that are typically earlier than the user's service boot time.
      const binInfo = await this.getExpectedBinaryInfo()
      const check = isServiceEndpointFresh({
        endpoint: ep,
        expectedBinaryPath: this.coreBinaryPath,
        expectedBinarySha256: binInfo.sha256,
        expectedBinaryMtimeMs: binInfo.mtimeMs
      })
      if (!check.fresh) {
        this.staleServiceSkipped = true
        console.warn(`[core-client] skipping stale HacBoxCoreService (${check.reason})`)
        return false
      }
    } catch {
      return false
    }

    const [host, portStr] = ep.addr.split(':')
    const port = Number(portStr)
    if (!host || !Number.isFinite(port) || port <= 0) return false

    return new Promise<boolean>((resolveConn) => {
      const sock = net.createConnection({ host, port })
      let settled = false
      const finish = (ok: boolean) => {
        if (settled) return
        settled = true
        clearTimeout(timeout)
        if (!ok) {
          sock.destroy()
        }
        resolveConn(ok)
      }

      const timeout = setTimeout(() => finish(false), 1200)

      sock.once('error', () => finish(false))
      sock.once('connect', async () => {
        this.socket = sock
        this.attachReader(sock)
        sock.on('close', () => {
          if (this.socket === sock) {
            this.socket = null
            this.rejectAllPending(new Error('Core service disconnected'))
            if (!this.shuttingDown) {
              this.emit('event', {
                method: 'event/coreDisconnected',
                params: { message: 'Core service disconnected' }
              })
              setTimeout(() => {
                void this.connect().catch(() => undefined)
              }, 800)
            }
          }
        })
        try {
          await this.sendRawCall('auth', { token: ep.token }, 2500)
          finish(true)
        } catch {
          this.socket = null
          this.rl?.close()
          this.rl = null
          finish(false)
        }
      })
    })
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
      stdio: ['pipe', 'pipe', 'pipe'],
      windowsHide: true
    })

    this.child = child
    this.attachReader(child.stdout)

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

    child.on('exit', () => {
      if (this.child === child) {
        this.child = null
        this.rejectAllPending(new Error('hacbox-core process exited'))
        if (!this.shuttingDown) {
          this.emit('event', {
            method: 'event/coreDisconnected',
            params: { message: 'hacbox-core process exited' }
          })
          setTimeout(() => {
            void this.connect().catch(() => undefined)
          }, 1000)
        }
      }
    })

    await this.sendRawCall('ping', {}, 5000)
  }

  private attachReader(stream: NodeJS.ReadableStream): void {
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
      } else if (msg.method) {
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
    return this.sendRawCall<T>(method, params, timeoutMs)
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

  private disconnectTransport(stopRemoteCore: boolean): void {
    const hadTransport = Boolean(this.socket || this.child)
    if (stopRemoteCore && hadTransport) {
      void this.sendRawCall('core/stop', {}, 2500).catch(() => undefined)
    }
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
    this.rejectAllPending(new Error('Transport disconnected'))
    if (hadTransport && !this.shuttingDown) {
      this.emit('event', {
        method: 'event/coreDisconnected',
        params: { message: 'Transport disconnected' }
      })
    }
  }

  public async shutdown(): Promise<void> {
    this.shuttingDown = true
    if (this.socket || this.child) {
      try {
        await this.sendRawCall('core/stop', {}, 3000)
      } catch {
        // ignore
      }
    }
    this.disconnectTransport(false)
  }
}
