import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { EventEmitter } from 'node:events'
import { existsSync, readFileSync, statSync } from 'node:fs'
import net from 'node:net'
import { join, resolve } from 'node:path'
import readline from 'node:readline'
import { app } from 'electron'

interface PendingCall {
  resolve: (value: unknown) => void
  reject: (err: Error) => void
  timer: NodeJS.Timeout
}

interface ServiceEndpointFile {
  addr: string
  token: string
  pid: number
  startedAt: number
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
      return
    }

    // 2. Fallback to JSON-RPC stdio child process
    await this.spawnStdioCore()
    this.mode = 'stdio'
  }

  private async tryConnectService(): Promise<boolean> {
    const epPath = join(this.dataDir, 'service-endpoint.json')
    if (!existsSync(epPath)) return false

    let ep: ServiceEndpointFile
    try {
      ep = JSON.parse(readFileSync(epPath, 'utf-8')) as ServiceEndpointFile
      if (!ep.addr || !ep.token) return false
      // Skip stale service instances started from an older hacbox-core.exe binary before an in-place upgrade
      if (existsSync(this.coreBinaryPath)) {
        const binMtime = statSync(this.coreBinaryPath).mtimeMs
        if (ep.startedAt > 0 && ep.startedAt + 2000 < binMtime) {
          return false
        }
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
        this.emit('event', {
          method: 'event/log',
          params: { id: Date.now(), timestampMs: Date.now(), level: 3, message: `[core] ${text}` }
        })
      }
    })

    child.on('exit', () => {
      if (this.child === child) {
        this.child = null
        this.rejectAllPending(new Error('hacbox-core process exited'))
        if (!this.shuttingDown) {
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
        this.emit('event', { method: msg.method, params: msg.params })
      }
    })
  }

  public async call<T = unknown>(method: string, params?: unknown, timeoutMs = 35000): Promise<T> {
    if (!this.socket && !this.child) {
      await this.connect()
    }
    return this.sendRawCall<T>(method, params, timeoutMs)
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
    if (stopRemoteCore && (this.socket || this.child)) {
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
