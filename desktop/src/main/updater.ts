import { spawn, spawnSync, execFile } from 'node:child_process'
import { createHash } from 'node:crypto'
import {
  accessSync,
  constants as fsConstants,
  createReadStream,
  createWriteStream,
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  renameSync,
  rmSync,
  statSync,
  unlinkSync,
  writeFileSync
} from 'node:fs'
import { dirname, join } from 'node:path'
import { promisify } from 'node:util'
import { app, type BrowserWindow } from 'electron'
import { getAppVersion } from './app-version'
import type { CoreClient } from './core-client'
import { fetchUpdateMetadata, fetchUpdateResource, withUpdateDeadline } from './update-network'
import type {
  DesktopReleaseInfo,
  DesktopUpdateState,
  ReleaseAssetInfo,
  StateSnapshot
} from '../shared/types'

const execFileAsync = promisify(execFile)

export const GITHUB_OWNER = 'hacrubin'
export const GITHUB_REPO = 'HacBox'
export const GITHUB_RELEASES_URL = `https://github.com/${GITHUB_OWNER}/${GITHUB_REPO}/releases`
const GITHUB_RELEASES_API_URL = `https://api.github.com/repos/${GITHUB_OWNER}/${GITHUB_REPO}/releases?per_page=8`

interface RawGitHubAsset {
  id?: number | string
  name?: string
  size?: number
  browser_download_url?: string
  digest?: string
}

interface RawGitHubRelease {
  tag_name?: string
  name?: string
  body?: string
  draft?: boolean
  prerelease?: boolean
  published_at?: string
  html_url?: string
  assets?: RawGitHubAsset[]
}

interface DesktopReleaseMetaJson {
  version?: string
  singBoxVersion?: string
  assets?: Record<string, { name?: string; size?: number; sha256?: string }>
}

function decodeReleases(text: string): RawGitHubRelease[] {
  let releases: RawGitHubRelease[]
  try {
    releases = JSON.parse(text)
  } catch {
    // A proxy or captive portal can return HTML with a successful HTTP status.
    throw new Error('GitHub Releases 响应格式无效')
  }
  if (!Array.isArray(releases)) throw new Error('GitHub Releases 响应格式无效')
  for (const release of releases) {
    if (release?.draft === true) continue
    if (typeof release?.tag_name !== 'string' || !release.tag_name.trim()) {
      throw new Error('GitHub Releases 缺少版本号')
    }
    const assets = release.assets ?? []
    if (!Array.isArray(assets)) throw new Error('GitHub Releases 资源信息不完整')
    for (const asset of assets) {
      if (
        typeof asset?.name !== 'string' ||
        !asset.name.trim() ||
        typeof asset.browser_download_url !== 'string' ||
        !asset.browser_download_url.trim()
      ) {
        throw new Error('GitHub Releases 资源信息不完整')
      }
    }
  }
  return releases
}

function classifyDesktopAssetKey(name: string): string {
  const lower = String(name || '').toLowerCase()
  if (lower.includes('-win-x64.msi') || (lower.endsWith('.msi') && !lower.includes('arm64'))) return 'win32-x64-msi'
  if (lower.includes('-win-x64.zip')) return 'win32-x64-zip'
  if (lower.includes('-macos-arm64.dmg') || lower.includes('-darwin-arm64.dmg')) return 'darwin-arm64-dmg'
  if (lower.includes('-macos-arm64.zip') || lower.includes('-darwin-arm64.zip')) return 'darwin-arm64-zip'
  if (lower.includes('-macos-x64.dmg') || lower.includes('-darwin-x64.dmg')) return 'darwin-x64-dmg'
  if (lower.includes('-macos-x64.zip') || lower.includes('-darwin-x64.zip')) return 'darwin-x64-zip'
  return ''
}

function normalizeSha256(raw?: string): string {
  const clean = String(raw || '')
    .trim()
    .replace(/^sha256:/i, '')
    .toLowerCase()
  return /^[0-9a-f]{64}$/.test(clean) ? clean : ''
}

function parseSha256ForAsset(text: string, targetName: string): string {
  if (!text) return ''
  for (const line of text.split(/\r?\n/)) {
    const m = line.trim().match(/^([a-fA-F0-9]{64})\s+\*?(.+)$/)
    if (!m) continue
    const file = m[2].trim().split(/[\\/]/).pop()
    if (!targetName || file?.toLowerCase() === targetName.toLowerCase()) {
      return m[1].toLowerCase()
    }
  }
  return ''
}

export function compareSemver(a: string, b: string): number {
  const parse = (raw: string) => {
    const clean = raw.trim().replace(/^v/i, '').split('+')[0]
    const dashIdx = clean.indexOf('-')
    const core = dashIdx >= 0 ? clean.slice(0, dashIdx) : clean
    const pre = dashIdx >= 0 ? clean.slice(dashIdx + 1) : ''
    const nums = core.split('.').map((p) => Number.parseInt(p, 10) || 0)
    const preIds = pre ? pre.split('.').filter(Boolean) : []
    return { nums, preIds }
  }
  const pa = parse(a)
  const pb = parse(b)
  const n = Math.max(pa.nums.length, pb.nums.length)
  for (let i = 0; i < n; i++) {
    const da = pa.nums[i] ?? 0
    const db = pb.nums[i] ?? 0
    if (da !== db) return da > db ? 1 : -1
  }
  if (pa.preIds.length === 0 && pb.preIds.length === 0) return 0
  if (pa.preIds.length === 0) return 1 // stable > pre-release
  if (pb.preIds.length === 0) return -1
  const m = Math.max(pa.preIds.length, pb.preIds.length)
  for (let i = 0; i < m; i++) {
    const ia = pa.preIds[i]
    const ib = pb.preIds[i]
    if (ia === undefined) return -1
    if (ib === undefined) return 1
    const na = /^\d+$/.test(ia) ? Number.parseInt(ia, 10) : NaN
    const nb = /^\d+$/.test(ib) ? Number.parseInt(ib, 10) : NaN
    if (!Number.isNaN(na) && !Number.isNaN(nb)) {
      if (na !== nb) return na > nb ? 1 : -1
    } else if (!Number.isNaN(na)) {
      return -1
    } else if (!Number.isNaN(nb)) {
      return 1
    } else {
      const cmp = ia.toLowerCase().localeCompare(ib.toLowerCase())
      if (cmp !== 0) return cmp > 0 ? 1 : -1
    }
  }
  return 0
}

function sha256File(filePath: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const hash = createHash('sha256')
    const stream = createReadStream(filePath)
    stream.on('data', (chunk) => hash.update(chunk))
    stream.on('end', () => resolve(hash.digest('hex').toLowerCase()))
    stream.on('error', reject)
  })
}

function isDirWritable(dirPath: string): boolean {
  try {
    accessSync(dirPath, fsConstants.W_OK)
    const probe = join(dirPath, `.hacbox-write-test-${Date.now()}`)
    writeFileSync(probe, 'ok')
    unlinkSync(probe)
    return true
  } catch {
    return false
  }
}

export interface WindowsApplyUpdateScriptOptions {
  pidToWait: number
  sourceDir: string
  installDir: string
  stageDir: string
  pkgPath: string
  exePath: string
  logPath: string
  restartScriptPath: string
  endpointPath: string
}

export function buildWindowsServiceRestartScript(opts: {
  logPath: string
  binDir: string
  endpointPath: string
}): string {
  const esc = (s: string) => s.replace(/'/g, "''")
  return `
param([string]$ExpectedHash = '')
$ErrorActionPreference = 'Continue'
$log = '${esc(opts.logPath)}'
$binDir = '${esc(opts.binDir)}'
$endpointPath = '${esc(opts.endpointPath)}'
function Log($m) {
  try { "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m" | Out-File -FilePath $log -Append -Encoding utf8 } catch { }
}

Log "=== Elevated HacBoxCoreService restart start ==="
try {
  Stop-Service -Name 'HacBoxCoreService' -Force -ErrorAction SilentlyContinue
  for ($i = 0; $i -lt 24; $i++) {
    $s = Get-Service -Name 'HacBoxCoreService' -ErrorAction SilentlyContinue
    if ($null -eq $s -or $s.Status -eq 'Stopped') { break }
    Start-Sleep -Milliseconds 250
  }
} catch {
  Log "Stop-Service warning: $_"
}

if (Test-Path $binDir) {
  Get-ChildItem -Path $binDir -Filter '*.old' -ErrorAction SilentlyContinue | ForEach-Object {
    Remove-Item -Path $_.FullName -Force -ErrorAction SilentlyContinue
  }
}

try {
  Start-Service -Name 'HacBoxCoreService' -ErrorAction Stop
  $ready = $false
  for ($i = 0; $i -lt 32; $i++) {
    $s = Get-Service -Name 'HacBoxCoreService' -ErrorAction SilentlyContinue
    if ($null -ne $s -and $s.Status -eq 'Running') {
      if (-not $ExpectedHash) {
        $ready = $true
        break
      }
      if (Test-Path $endpointPath) {
        try {
          $ep = Get-Content -Path $endpointPath -Raw -Encoding utf8 | ConvertFrom-Json
          if ($ep.binarySha256 -and ($ep.binarySha256.ToLowerInvariant() -eq $ExpectedHash.ToLowerInvariant())) {
            $ready = $true
            break
          }
        } catch { }
      }
    }
    Start-Sleep -Milliseconds 250
  }
  Log "Elevated HacBoxCoreService restart done ready=$ready"
} catch {
  Log "Start-Service failed: $_"
  exit 1
}
`.trimStart()
}

export function buildWindowsApplyUpdateScript(opts: WindowsApplyUpdateScriptOptions): string {
  const esc = (s: string) => s.replace(/'/g, "''")
  return `
$ErrorActionPreference = 'Continue'
$log = '${esc(opts.logPath)}'
function Log($m) {
  try { "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m" | Out-File -FilePath $log -Append -Encoding utf8 } catch { }
}

$pidToWait = ${opts.pidToWait}
$sourceDir = '${esc(opts.sourceDir)}'
$installDir = '${esc(opts.installDir)}'
$stageDir = '${esc(opts.stageDir)}'
$pkgPath = '${esc(opts.pkgPath)}'
$exePath = '${esc(opts.exePath)}'
$restartScriptPath = '${esc(opts.restartScriptPath)}'
$endpointPath = '${esc(opts.endpointPath)}'

Log "=== HacBox update start pid=$pidToWait installDir=$installDir ==="

for ($i = 0; $i -lt 80; $i++) {
  if (-not (Get-Process -Id $pidToWait -ErrorAction SilentlyContinue)) { break }
  Start-Sleep -Milliseconds 250
}
Get-Process -Name 'HacBox' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 500

$binDir = Join-Path $installDir 'resources\\bin'
$srcBinDir = Join-Path $sourceDir 'resources\\bin'
$binExePath = Join-Path $binDir 'hacbox-core.exe'

$svc = Get-Service -Name 'HacBoxCoreService' -ErrorAction SilentlyContinue
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
$svcWasRunning = ($null -ne $svc -and $svc.Status -eq 'Running')
$svcPointsHere = $false
if ($null -ne $svc) {
  try {
    $qcOut = (& sc.exe qc HacBoxCoreService 2>$null) -join "\`n"
    if ($qcOut -and ($qcOut.IndexOf($binExePath, [System.StringComparison]::OrdinalIgnoreCase) -ge 0)) {
      $svcPointsHere = $true
    }
  } catch { }
}

$skipFiles = @()
$changedCoreFiles = @()
foreach ($fname in @('hacbox-core.exe', 'WinDivert.dll', 'WinDivert64.sys')) {
  $dstFile = Join-Path $binDir $fname
  $srcFile = Join-Path $srcBinDir $fname
  if (-not (Test-Path $srcFile)) { continue }
  if (Test-Path $dstFile) {
    try {
      if ((Get-FileHash -Algorithm SHA256 -Path $dstFile).Hash -eq (Get-FileHash -Algorithm SHA256 -Path $srcFile).Hash) {
        $skipFiles += $fname
        continue
      }
    } catch { }
  }
  $changedCoreFiles += $fname
}
$coreFilesChanged = ($changedCoreFiles.Count -gt 0)
Log "Service state running=$svcWasRunning pointsHere=$svcPointsHere isAdmin=$isAdmin coreChanged=$coreFilesChanged"

if ($svcWasRunning -and $svcPointsHere -and $coreFilesChanged -and $isAdmin) {
  Log "Stopping HacBoxCoreService (admin)"
  Stop-Service -Name 'HacBoxCoreService' -Force -ErrorAction SilentlyContinue
  for ($i = 0; $i -lt 24; $i++) {
    $s = Get-Service -Name 'HacBoxCoreService' -ErrorAction SilentlyContinue
    if ($null -eq $s -or $s.Status -eq 'Stopped') { break }
    Start-Sleep -Milliseconds 250
  }
}

if (Test-Path $binDir) {
  Get-ChildItem -Path $binDir -Filter '*.old' -ErrorAction SilentlyContinue | ForEach-Object {
    Remove-Item -Path $_.FullName -Force -ErrorAction SilentlyContinue
  }
}

foreach ($fname in $changedCoreFiles) {
  $dstFile = Join-Path $binDir $fname
  if (Test-Path $dstFile) {
    try {
      Remove-Item -Path $dstFile -Force -ErrorAction Stop
    } catch {
      try {
        Move-Item -Path $dstFile -Destination (Join-Path $binDir "$fname.$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds()).old") -Force -ErrorAction Stop
        Log "Renamed locked $fname -> .old"
      } catch {
        Log "Skipping locked $fname"
        $skipFiles += $fname
      }
    }
  }
}

$roboArgs = @($sourceDir, $installDir, '/E', '/R:3', '/W:1', '/NFL', '/NDL', '/NJH', '/NJS', '/NC', '/NS')
if ($skipFiles.Count -gt 0) {
  $roboArgs += '/XF'
  $roboArgs += $skipFiles
}
& robocopy @roboArgs | Out-Null
$rc = $LASTEXITCODE
Log "robocopy exit=$rc skipFiles=$($skipFiles -join ',')"

if ($svcWasRunning -and $svcPointsHere -and $coreFilesChanged) {
  $newCoreHash = ''
  if (Test-Path $binExePath) {
    try {
      $newCoreHash = (Get-FileHash -Algorithm SHA256 -Path $binExePath).Hash.ToLowerInvariant()
    } catch { }
  }
  if ($isAdmin) {
    if (Test-Path $binDir) {
      Get-ChildItem -Path $binDir -Filter '*.old' -ErrorAction SilentlyContinue | ForEach-Object {
        Remove-Item -Path $_.FullName -Force -ErrorAction SilentlyContinue
      }
    }
    Start-Service -Name 'HacBoxCoreService' -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 32; $i++) {
      $s = Get-Service -Name 'HacBoxCoreService' -ErrorAction SilentlyContinue
      if ($null -ne $s -and $s.Status -eq 'Running') {
        if (-not $newCoreHash) { break }
        if (Test-Path $endpointPath) {
          try {
            $ep = Get-Content -Path $endpointPath -Raw -Encoding utf8 | ConvertFrom-Json
            if ($ep.binarySha256 -and ($ep.binarySha256.ToLowerInvariant() -eq $newCoreHash)) { break }
          } catch { }
        }
      }
      Start-Sleep -Milliseconds 250
    }
    Log "Restarted HacBoxCoreService (admin)"
  } elseif (Test-Path $restartScriptPath) {
    try {
      $argStr = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -File \`"$restartScriptPath\`""
      if ($newCoreHash) {
        $argStr += " -ExpectedHash \`"$newCoreHash\`""
      }
      $rp = Start-Process -FilePath 'powershell.exe' -Verb RunAs -WindowStyle Hidden -Wait -PassThru -ArgumentList $argStr
      Log "Elevated service restart exit=$($rp.ExitCode)"
    } catch {
      Log "Elevated service restart skipped or cancelled: $_"
    }
  }
}

Remove-Item -Path $restartScriptPath -Force -ErrorAction SilentlyContinue
Remove-Item -Path $stageDir -Recurse -Force -ErrorAction SilentlyContinue
if ($rc -lt 8 -and (Test-Path $pkgPath)) {
  Remove-Item -Path $pkgPath -Force -ErrorAction SilentlyContinue
}

try {
  Add-Type -Namespace HacBoxShell -Name Native -MemberDefinition '[System.Runtime.InteropServices.DllImport("shell32.dll")] public static extern void SHChangeNotify(int wEventId, uint uFlags, System.IntPtr dwItem1, System.IntPtr dwItem2);' -ErrorAction SilentlyContinue
  [HacBoxShell.Native]::SHChangeNotify(0x08000000, 0x0000, [System.IntPtr]::Zero, [System.IntPtr]::Zero)
  $ie4 = Join-Path $env:SystemRoot 'System32\\ie4uinit.exe'
  if (Test-Path $ie4) { & $ie4 -show 2>$null }
} catch { }

if (Test-Path $exePath) {
  Log "Relaunching $exePath"
  Start-Process -FilePath $exePath -ArgumentList '--show' -WorkingDirectory $installDir
} else {
  Log "ERROR: exePath missing after update: $exePath"
}
`.trimStart()
}

export class DesktopUpdater {
  private readonly updatesDir: string
  private readonly statePath: string
  private state: DesktopUpdateState
  private abortController: AbortController | null = null
  private checking: Promise<DesktopUpdateState> | null = null
  private downloading: Promise<DesktopUpdateState> | null = null

  constructor(
    private readonly core: CoreClient,
    private readonly getWindow: () => BrowserWindow | null,
    private readonly onQuitForUpdate: () => void
  ) {
    this.updatesDir = join(app.getPath('userData'), 'updates')
    mkdirSync(this.updatesDir, { recursive: true })
    this.statePath = join(this.updatesDir, 'state.json')
    this.state = this.loadPersistedState()
  }

  public getState(): DesktopUpdateState {
    return { ...this.state }
  }

  public isPackageBusy(): boolean {
    // Checking a cached package can start before the first progress event.
    return this.downloading !== null || ['DOWNLOADING', 'VERIFYING', 'INSTALLING'].includes(this.state.phase)
  }

  private emit(): void {
    const win = this.getWindow()
    if (win && !win.isDestroyed()) {
      win.webContents.send('hacbox:updateState', this.getState())
    }
  }

  private setState(patch: Partial<DesktopUpdateState>, persist = true): DesktopUpdateState {
    this.state = { ...this.state, ...patch }
    if (persist) {
      try {
        writeFileSync(this.statePath, JSON.stringify(this.state, null, 2), 'utf-8')
      } catch {
        // ignore disk write warning
      }
    }
    this.emit()
    return this.getState()
  }

  private loadPersistedState(): DesktopUpdateState {
    const currentVersion = getAppVersion()
    const base: DesktopUpdateState = {
      phase: 'IDLE',
      currentVersion,
      checkedAtMs: 0,
      hasUpdate: false,
      release: null,
      downloadedBytes: 0,
      totalBytes: 0,
      speedBytesPerSec: 0,
      readyFilePath: '',
      targetVersion: '',
      error: null
    }
    try {
      if (!existsSync(this.statePath)) return base
      const parsed = JSON.parse(readFileSync(this.statePath, 'utf-8')) as Partial<DesktopUpdateState>
      const merged: DesktopUpdateState = {
        ...base,
        ...parsed,
        currentVersion,
        speedBytesPerSec: 0
      }
      // Clear stale READY/DOWNLOADING states if user already upgraded to target version
      if (merged.targetVersion && compareSemver(merged.targetVersion, currentVersion) <= 0) {
        this.cleanupUpdateFiles()
        merged.phase = 'IDLE'
        merged.readyFilePath = ''
        merged.downloadedBytes = 0
        merged.totalBytes = 0
        merged.targetVersion = ''
      } else if (merged.phase === 'READY' && (!merged.readyFilePath || !existsSync(merged.readyFilePath))) {
        merged.phase = 'IDLE'
        merged.readyFilePath = ''
      } else if (merged.phase === 'DOWNLOADING' || merged.phase === 'VERIFYING' || merged.phase === 'INSTALLING' || merged.phase === 'CHECKING') {
        const partFile = this.partialPath(merged.targetVersion || merged.release?.latestVersion || 'latest')
        merged.phase = existsSync(partFile) ? 'PAUSED' : 'IDLE'
        merged.downloadedBytes = existsSync(partFile) ? statSync(partFile).size : 0
      }
      merged.hasUpdate = Boolean(
        merged.release?.latestVersion && compareSemver(merged.release.latestVersion, currentVersion) > 0
      )
      return merged
    } catch {
      return base
    }
  }

  private partialPath(version: string): string {
    const safe = version.replace(/[^a-zA-Z0-9._-]/g, '_')
    return join(this.updatesDir, `pending-${safe}.part`)
  }

  private readyPath(version: string, fileName: string): string {
    const safeVer = version.replace(/[^a-zA-Z0-9._-]/g, '_')
    const ext = fileName.toLowerCase().endsWith('.msi')
      ? '.msi'
      : fileName.toLowerCase().endsWith('.dmg')
        ? '.dmg'
        : '.zip'
    return join(this.updatesDir, `HacBox-${safeVer}-${process.platform}-${process.arch}${ext}`)
  }

  private cleanupUpdateFiles(keepPath?: string): void {
    try {
      for (const name of readdirSync(this.updatesDir)) {
        if (name === 'state.json') continue
        const full = join(this.updatesDir, name)
        if (keepPath && full === keepPath) continue
        rmSync(full, { recursive: true, force: true })
      }
    } catch {
      // ignore
    }
  }

  private async getProxyPort(): Promise<number> {
    const snap = await this.core.call<StateSnapshot>('state/get')
    return snap.status.state === 'RUNNING' && snap.settings.outboundMode !== 'DIRECT'
      ? snap.settings.mixedPort || 2080
      : 0
  }

  private async fetchWithFallback(
    url: string,
    init: RequestInit,
    proxyPort: number
  ): Promise<{ res: Response; viaProxy: boolean }> {
    if (proxyPort > 0) {
      try {
        const res = await fetchUpdateResource(url, init, proxyPort)
        if (res.ok || res.status === 416) return { res, viaProxy: true }
        void res.body?.cancel().catch(() => undefined)
      } catch (error) {
        if (init.signal?.aborted) throw error
      }
    }
    return { res: await fetchUpdateResource(url, init, 0), viaProxy: false }
  }

  private selectAssets(assets?: Record<string, ReleaseAssetInfo>): {
    updateAsset: ReleaseAssetInfo | null
    installerAsset: ReleaseAssetInfo | null
  } {
    if (!assets) return { updateAsset: null, installerAsset: null }
    const arch = process.arch === 'arm64' ? 'arm64' : 'x64'
    if (process.platform === 'win32') {
      const zip = assets['win32-x64-zip'] || null
      const msi = assets['win32-x64-msi'] || null
      return {
        updateAsset: zip || msi,
        installerAsset: msi || zip
      }
    }
    if (process.platform === 'darwin') {
      const zip = assets[`darwin-${arch}-zip`] || null
      const dmg = assets[`darwin-${arch}-dmg`] || null
      return {
        updateAsset: zip || dmg,
        installerAsset: dmg || zip
      }
    }
    return { updateAsset: null, installerAsset: null }
  }

  private async fetchRelease(signal: AbortSignal): Promise<DesktopReleaseInfo | null> {
    const proxyPort = await this.getProxyPort()
    const headers = { 'User-Agent': `HacBox-Desktop-Updater/${getAppVersion()}` }
    const rawList = await fetchUpdateMetadata(
      GITHUB_RELEASES_API_URL,
      { ...headers, Accept: 'application/vnd.github+json', 'X-GitHub-Api-Version': '2022-11-28' },
      proxyPort,
      signal,
      decodeReleases
    )

    const published = rawList.filter((r) => !r.draft)
    const currentArch = process.arch === 'arm64' ? 'arm64' : 'x64'
    const currentPlatformPrefix =
      process.platform === 'win32'
        ? 'win32-x64-'
        : process.platform === 'darwin'
          ? `darwin-${currentArch}-`
          : ''
    const withCurrentPlatform = currentPlatformPrefix
      ? published.filter((r) =>
          (r.assets || []).some((a) => classifyDesktopAssetKey(a.name || '').startsWith(currentPlatformPrefix))
        )
      : []
    const withDesktop = published.filter((r) =>
      (r.assets || []).some((a) => Boolean(classifyDesktopAssetKey(a.name || '')))
    )
    const chosen =
      withCurrentPlatform.find((r) => !r.prerelease) ||
      withCurrentPlatform[0] ||
      withDesktop.find((r) => !r.prerelease) ||
      withDesktop[0] ||
      published.find((r) => !r.prerelease) ||
      published[0] ||
      null

    if (!chosen?.tag_name) return null

    const assets = chosen.assets || []
    const metaAsset = assets.find((a) => a.name?.toLowerCase() === 'desktop-release-meta.json')
    const shaAsset = assets.find((a) => a.name?.toLowerCase() === 'sha256sums-desktop.txt')
    const readAsset = async <T>(asset: RawGitHubAsset, decode: (text: string) => T): Promise<T> => {
      if (!asset.browser_download_url) throw new Error(`${asset.name} 缺少下载地址`)
      try {
        return await fetchUpdateMetadata(asset.browser_download_url, headers, proxyPort, signal, decode)
      } catch (error) {
        signal.throwIfAborted()
        throw new Error(`无法读取 ${asset.name}，请重新检查更新`, { cause: error })
      }
    }

    const classified: Record<string, ReleaseAssetInfo> = {}
    for (const a of assets) {
      const name = String(a.name || '')
      const key = classifyDesktopAssetKey(name)
      const downloadUrl = String(a.browser_download_url || '')
      if (!key || !downloadUrl || classified[key]) continue
      classified[key] = {
        assetId: String(a.id || ''),
        name,
        size: Number(a.size || 0),
        downloadUrl,
        sha256: normalizeSha256(a.digest)
      }
    }

    const { updateAsset, installerAsset } = this.selectAssets(classified)
    // Older releases may only have a tag. Validate advertised metadata before
    // accepting it so a partial proxy response can still fall back to direct.
    const manifestSha = (meta: DesktopReleaseMetaJson, asset: ReleaseAssetInfo): string => {
      const entry = meta.assets?.[classifyDesktopAssetKey(asset.name)]
      return !entry?.name || entry.name === asset.name ? normalizeSha256(entry?.sha256) : ''
    }
    const deskMeta = metaAsset
      ? await readAsset(metaAsset, (text) => {
          const meta = JSON.parse(text) as DesktopReleaseMetaJson
          if (typeof meta?.version !== 'string' || !meta.version.trim()) throw new Error('更新版本信息不完整')
          if (updateAsset && !updateAsset.sha256 && !shaAsset && !manifestSha(meta, updateAsset)) {
            throw new Error('未找到对应更新包的 SHA-256')
          }
          return meta
        })
      : null
    if (deskMeta) {
      for (const asset of Object.values(classified)) {
        if (!asset.sha256) asset.sha256 = manifestSha(deskMeta, asset)
      }
    }

    if (updateAsset && !updateAsset.sha256) {
      if (shaAsset) {
        const sums = await readAsset(shaAsset, (text) => {
          if (!parseSha256ForAsset(text, updateAsset.name)) throw new Error('未找到对应更新包的 SHA-256')
          return text
        })
        for (const asset of Object.values(classified)) {
          if (!asset.sha256) asset.sha256 = parseSha256ForAsset(sums, asset.name)
        }
      } else if (metaAsset || assets.some((a) => a.name === updateAsset.name && a.digest)) {
        throw new Error('更新包 SHA-256 校验信息无效，请重新检查更新')
      }
    }

    const tag = chosen.tag_name.trim()
    return {
      latestTag: tag,
      latestVersion: deskMeta?.version?.trim() || tag.replace(/^v/i, ''),
      singBoxVersion: String(deskMeta?.singBoxVersion || ''),
      publishedAt: String(chosen.published_at || ''),
      prerelease: Boolean(chosen.prerelease),
      releaseNotes: String(chosen.body || ''),
      htmlUrl: String(chosen.html_url || GITHUB_RELEASES_URL),
      updateAsset,
      installerAsset
    }
  }

  public check(): Promise<DesktopUpdateState> {
    if (this.checking) return this.checking
    if (this.isPackageBusy()) {
      return Promise.resolve(this.getState())
    }
    this.checking = this.runCheck().finally(() => {
      this.checking = null
    })
    return this.checking
  }

  private async runCheck(): Promise<DesktopUpdateState> {
    const prevPhase = this.state.phase
    const prevAsset = this.state.release?.updateAsset || null
    this.setState({ phase: 'CHECKING', error: null }, false)

    try {
      const release = await withUpdateDeadline((signal) => this.fetchRelease(signal))
      if (!release) {
        return this.setState(
          {
            phase: 'IDLE',
            checkedAtMs: Date.now(),
            hasUpdate: false,
            release: null,
            error: null
          },
          true
        )
      }

      const { updateAsset } = release
      const hasUpdate = Boolean(updateAsset) && compareSemver(release.latestVersion, getAppVersion()) > 0
      const sameAsset = Boolean(
        updateAsset &&
          prevAsset &&
          prevAsset.name === updateAsset.name &&
          (!prevAsset.assetId || !updateAsset.assetId || prevAsset.assetId === updateAsset.assetId) &&
          prevAsset.sha256 === updateAsset.sha256
      )
      const sameTarget = hasUpdate && sameAsset && this.state.targetVersion === release.latestVersion
      const keepReady = sameTarget && prevPhase === 'READY' && existsSync(this.state.readyFilePath)
      const keepPaused = sameTarget && prevPhase === 'PAUSED' && existsSync(this.partialPath(release.latestVersion))

      return this.setState(
        {
          phase: keepReady ? 'READY' : keepPaused ? 'PAUSED' : 'IDLE',
          checkedAtMs: Date.now(),
          hasUpdate,
          release,
          error: hasUpdate && updateAsset && !updateAsset.sha256 ? '此版本未提供 SHA-256 校验信息' : null,
          sha256Verified: keepReady && Boolean(this.state.sha256Verified),
          ...(keepReady || keepPaused
            ? {}
            : { readyFilePath: '', downloadedBytes: 0, totalBytes: updateAsset?.size || 0 })
        },
        true
      )
    } catch (err) {
      return this.setState(
        {
          phase: prevPhase === 'READY' || prevPhase === 'PAUSED' ? prevPhase : 'FAILED',
          error: (err as Error).message || '检查更新失败'
        },
        false
      )
    }
  }

  public download(): Promise<DesktopUpdateState> {
    if (this.downloading) return this.downloading
    if (this.checking || this.isPackageBusy()) {
      return Promise.resolve(this.getState())
    }

    // The core snapshot and a cached package check can both yield before DOWNLOADING.
    this.downloading = this.runDownload()
      .catch((error) => this.setState({ phase: 'FAILED', error: error?.message || '无法准备下载' }, false))
      .finally(() => {
        this.downloading = null
      })
    return this.downloading
  }

  private async runDownload(): Promise<DesktopUpdateState> {
    const release = this.state.release
    const asset = release?.updateAsset
    if (!release || !asset || !asset.downloadUrl) {
      return this.setState({ phase: 'FAILED', error: '当前平台暂无可用的更新包' }, false)
    }

    const proxyPort = await this.getProxyPort()

    const partFile = this.partialPath(release.latestVersion)
    const destFile = this.readyPath(release.latestVersion, asset.name)
    if (existsSync(destFile)) {
      if (!asset.sha256 || (await sha256File(destFile)) === asset.sha256.toLowerCase()) {
        return this.setState({
          phase: 'READY',
          readyFilePath: destFile,
          targetVersion: release.latestVersion,
          downloadedBytes: statSync(destFile).size,
          totalBytes: statSync(destFile).size,
          speedBytesPerSec: 0,
          sha256Verified: Boolean(asset.sha256),
          error: null
        })
      }
      rmSync(destFile, { force: true })
    }

    let resumeFrom = existsSync(partFile) ? statSync(partFile).size : 0
    if (asset.size > 0 && resumeFrom >= asset.size) {
      resumeFrom = 0
      rmSync(partFile, { force: true })
    }

    this.abortController = new AbortController()
    this.setState(
      {
        phase: 'DOWNLOADING',
        targetVersion: release.latestVersion,
        downloadedBytes: resumeFrom,
        totalBytes: asset.size || 0,
        speedBytesPerSec: 0,
        error: null
      },
      true
    )

    try {
      const headers: Record<string, string> = {
        'User-Agent': `HacBox-Desktop-Updater/${getAppVersion()}`
      }
      if (resumeFrom > 0) {
        headers['Range'] = `bytes=${resumeFrom}-`
      }

      const { res, viaProxy } = await this.fetchWithFallback(
        asset.downloadUrl,
        {
          method: 'GET',
          headers,
          signal: this.abortController.signal
        },
        proxyPort
      )
      this.setState({ viaProxy }, false)

      if (!res.ok && res.status !== 206) {
        throw new Error(`下载失败（HTTP ${res.status}）`)
      }

      const isPartial = res.status === 206 && resumeFrom > 0
      if (!isPartial && resumeFrom > 0) {
        resumeFrom = 0
        rmSync(partFile, { force: true })
      }
      const contentLen = Number(res.headers.get('content-length') || 0)
      const totalBytes = isPartial ? resumeFrom + contentLen : contentLen || asset.size || 0

      if (!res.body) {
        throw new Error('下载响应体为空')
      }

      const ws = createWriteStream(partFile, { flags: isPartial ? 'a' : 'w' })
      const reader = res.body.getReader()
      let downloaded = resumeFrom
      let lastTickMs = Date.now()
      let lastTickBytes = downloaded

      try {
        while (true) {
          const { done, value } = await reader.read()
          if (done) break
          if (value && value.byteLength > 0) {
            if (!ws.write(Buffer.from(value))) {
              await new Promise<void>((resolve) => ws.once('drain', resolve))
            }
            downloaded += value.byteLength
            const now = Date.now()
            if (now - lastTickMs >= 220) {
              const dt = (now - lastTickMs) / 1000
              const speed = dt > 0 ? Math.round((downloaded - lastTickBytes) / dt) : 0
              lastTickMs = now
              lastTickBytes = downloaded
              this.setState(
                {
                  downloadedBytes: downloaded,
                  totalBytes: totalBytes || downloaded,
                  speedBytesPerSec: speed
                },
                false
              )
            }
          }
        }
      } finally {
        await new Promise<void>((resolve) => ws.end(() => resolve()))
      }

      this.setState(
        {
          phase: 'VERIFYING',
          downloadedBytes: downloaded,
          totalBytes: totalBytes || downloaded,
          speedBytesPerSec: 0
        },
        false
      )

      if (asset.sha256) {
        const actual = await sha256File(partFile)
        if (actual !== asset.sha256.toLowerCase()) {
          rmSync(partFile, { force: true })
          throw new Error('更新包 SHA-256 校验失败，已清理损坏文件，请重新下载')
        }
      }

      this.cleanupUpdateFiles(partFile)
      renameSync(partFile, destFile)
      return this.setState(
        {
          phase: 'READY',
          readyFilePath: destFile,
          targetVersion: release.latestVersion,
          downloadedBytes: statSync(destFile).size,
          totalBytes: statSync(destFile).size,
          speedBytesPerSec: 0,
          sha256Verified: Boolean(asset.sha256),
          error: null
        },
        true
      )
    } catch (err) {
      const msg = (err as Error)?.name === 'AbortError' ? null : (err as Error)?.message || '下载中断'
      const curBytes = existsSync(partFile) ? statSync(partFile).size : 0
      return this.setState(
        {
          phase: msg === null ? 'PAUSED' : 'FAILED',
          downloadedBytes: curBytes,
          speedBytesPerSec: 0,
          error: msg
        },
        true
      )
    } finally {
      this.abortController = null
    }
  }

  public pause(): DesktopUpdateState {
    if (this.abortController) {
      this.abortController.abort()
    }
    return this.getState()
  }

  public cancel(): DesktopUpdateState {
    if (this.abortController) {
      this.abortController.abort()
    }
    this.cleanupUpdateFiles()
    return this.setState(
      {
        phase: 'IDLE',
        readyFilePath: '',
        downloadedBytes: 0,
        totalBytes: this.state.release?.updateAsset?.size || 0,
        speedBytesPerSec: 0,
        error: null
      },
      true
    )
  }

  public async installAndRestart(): Promise<void> {
    if (this.state.phase !== 'READY' || !this.state.readyFilePath || !existsSync(this.state.readyFilePath)) {
      throw new Error('更新包尚未就绪，请先下载完成')
    }
    if (!app.isPackaged) {
      throw new Error('开发模式无法执行原地重启更新，请在打包安装版本中使用')
    }

    this.setState({ phase: 'INSTALLING', error: null }, false)

    try {
      if (process.platform === 'win32') {
        await this.applyWindowsUpdate(this.state.readyFilePath)
      } else if (process.platform === 'darwin') {
        await this.applyMacUpdate(this.state.readyFilePath)
      } else {
        throw new Error('当前平台暂不支持自动重启更新')
      }
      this.onQuitForUpdate()
    } catch (err) {
      this.setState({ phase: 'READY', error: (err as Error).message || '应用更新失败' }, false)
      throw err
    }
  }

  private launchWindowsPowerShellDetached(scriptPath: string, elevate: boolean): void {
    const vbsPath = join(this.updatesDir, 'launch-updater.vbs')
    const psArgs = `-NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File "${scriptPath}"`
    const vbsEsc = (s: string) => s.replace(/"/g, '""')
    const vbs = elevate
      ? `CreateObject("Shell.Application").ShellExecute "powershell.exe", "${vbsEsc(psArgs)}", "", "runas", 0\r\n`
      : `CreateObject("WScript.Shell").Run "powershell.exe ${vbsEsc(psArgs)}", 0, False\r\n`

    // Write ANSI/ASCII-safe VBScript (UTF-16LE with BOM handles arbitrary Unicode user paths on Windows WSH)
    writeFileSync(vbsPath, Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(vbs, 'utf16le')]))

    const res = spawnSync('wscript.exe', ['//B', '//NoLogo', vbsPath], {
      windowsHide: true,
      timeout: 8000
    })
    if (res.error) {
      throw new Error(`启动更新脚本失败: ${res.error.message}`)
    }
    if (typeof res.status === 'number' && res.status !== 0) {
      throw new Error(`启动更新脚本失败 (exit ${res.status})`)
    }
  }

  private async applyWindowsUpdate(pkgPath: string): Promise<void> {
    const installDir = dirname(app.getPath('exe'))
    const exeName = 'HacBox.exe'
    const esc = (s: string) => s.replace(/'/g, "''")
    const logPath = join(this.updatesDir, 'apply-update.log')

    // If downloaded package is an MSI directly, launch passive MSI upgrade preserving APPLICATIONFOLDER
    if (pkgPath.toLowerCase().endsWith('.msi')) {
      const scriptPath = join(this.updatesDir, 'apply-msi-update.ps1')
      const ps = [
        `$ErrorActionPreference = 'Continue'`,
        `$log = '${esc(logPath)}'`,
        `function Log($m) { "$(Get-Date -Format 'HH:mm:ss') $m" | Out-File -FilePath $log -Append -Encoding utf8 }`,
        `Log "MSI update start pid=${process.pid} pkg=${esc(pkgPath)}"`,
        `$pidToWait = ${process.pid}`,
        `for ($i = 0; $i -lt 80; $i++) { if (-not (Get-Process -Id $pidToWait -ErrorAction SilentlyContinue)) { break }; Start-Sleep -Milliseconds 250 }`,
        `Get-Process -Name 'HacBox' -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue`,
        `Start-Sleep -Milliseconds 400`,
        `$proc = Start-Process -FilePath 'msiexec.exe' -ArgumentList '/i', '${esc(pkgPath)}', '/passive', 'APPLICATIONFOLDER="${esc(installDir)}"' -Wait -PassThru`,
        `Log "msiexec exit=$($proc.ExitCode)"`,
        `if (Test-Path '${esc(join(installDir, exeName))}') { Start-Process -FilePath '${esc(join(installDir, exeName))}' -ArgumentList '--show' -WorkingDirectory '${esc(installDir)}' }`
      ].join('\r\n')
      writeFileSync(scriptPath, '\uFEFF' + ps, 'utf-8')
      this.launchWindowsPowerShellDetached(scriptPath, false)
      return
    }

    // Clean any leftover staged-* directories from previous interrupted attempts
    try {
      for (const entry of readdirSync(this.updatesDir, { withFileTypes: true })) {
        if (entry.isDirectory() && entry.name.startsWith('staged-')) {
          rmSync(join(this.updatesDir, entry.name), { recursive: true, force: true })
        }
      }
    } catch {
      // ignore cleanup failure
    }

    // ZIP in-place Restart & Update (works identically for custom MSI directories and Program Files)
    const stageDir = join(this.updatesDir, `staged-${Date.now()}`)
    mkdirSync(stageDir, { recursive: true })
    try {
      await execFileAsync('tar.exe', ['-xf', pkgPath, '-C', stageDir])
    } catch {
      await execFileAsync('powershell.exe', [
        '-NoProfile',
        '-ExecutionPolicy',
        'Bypass',
        '-Command',
        `Expand-Archive -LiteralPath '${esc(pkgPath)}' -DestinationPath '${esc(stageDir)}' -Force`
      ])
    }

    // Find folder containing HacBox.exe
    let sourceDir = stageDir
    if (!existsSync(join(sourceDir, exeName))) {
      const entries = readdirSync(stageDir, { withFileTypes: true })
      const nested = entries.find((e) => e.isDirectory() && existsSync(join(stageDir, e.name, exeName)))
      if (nested) {
        sourceDir = join(stageDir, nested.name)
      }
    }
    if (!existsSync(join(sourceDir, exeName))) {
      rmSync(stageDir, { recursive: true, force: true })
      throw new Error('更新包中未找到 HacBox.exe')
    }

    const needsElevation = !isDirWritable(installDir)
    const scriptPath = join(this.updatesDir, 'apply-update.ps1')
    const restartScriptPath = join(this.updatesDir, 'restart-service.ps1')
    const endpointPath = join(this.core.dataDir, 'service-endpoint.json')
    const binDir = join(installDir, 'resources', 'bin')

    const restartScript = buildWindowsServiceRestartScript({
      logPath,
      binDir,
      endpointPath
    })
    writeFileSync(restartScriptPath, '\uFEFF' + restartScript, 'utf-8')

    const psScript = buildWindowsApplyUpdateScript({
      pidToWait: process.pid,
      sourceDir,
      installDir,
      stageDir,
      pkgPath,
      exePath: join(installDir, exeName),
      logPath,
      restartScriptPath,
      endpointPath
    })

    writeFileSync(scriptPath, '\uFEFF' + psScript, 'utf-8')
    this.launchWindowsPowerShellDetached(scriptPath, needsElevation)
  }

  private async applyMacUpdate(pkgPath: string): Promise<void> {
    if (pkgPath.toLowerCase().endsWith('.dmg')) {
      const child = spawn('open', [pkgPath], { detached: true, stdio: 'ignore' })
      child.unref()
      return
    }

    const exePath = app.getPath('exe')
    const appBundleMatch = exePath.match(/^(.*\.app)\/Contents\/MacOS\/.+$/)
    if (!appBundleMatch) {
      throw new Error('无法识别当前 macOS .app 安装路径')
    }
    const currentAppPath = appBundleMatch[1]

    const stageDir = join(this.updatesDir, `staged-${Date.now()}`)
    mkdirSync(stageDir, { recursive: true })
    await execFileAsync('ditto', ['-xk', pkgPath, stageDir])

    const entries = readdirSync(stageDir)
    const appEntry = entries.find((e) => e.endsWith('.app'))
    if (!appEntry) {
      rmSync(stageDir, { recursive: true, force: true })
      throw new Error('更新包中未找到 HacBox.app')
    }
    const stagedApp = join(stageDir, appEntry)
    await execFileAsync('xattr', ['-rd', 'com.apple.quarantine', stagedApp]).catch(() => undefined)

    const scriptPath = join(this.updatesDir, 'apply-update.sh')
    const shEsc = (s: string) => `'${s.replace(/'/g, `'\\''`)}'`
    const sh = `#!/bin/sh
PID=${process.pid}
CUR=${shEsc(currentAppPath)}
STAGED=${shEsc(stagedApp)}
STAGE_DIR=${shEsc(stageDir)}
BAK="${currentAppPath}.hacbox-bak"

i=0
while kill -0 "$PID" 2>/dev/null && [ $i -lt 60 ]; do
  sleep 0.25
  i=$((i + 1))
done

rm -rf "$BAK"
if mv "$CUR" "$BAK"; then
  if mv "$STAGED" "$CUR"; then
    rm -rf "$BAK" "$STAGE_DIR"
    xattr -rd com.apple.quarantine "$CUR" 2>/dev/null || true
    open -a "$CUR" --args --show
  else
    mv "$BAK" "$CUR"
  fi
fi
`
    writeFileSync(scriptPath, sh, { mode: 0o755 })
    const child = spawn('/bin/sh', [scriptPath], { detached: true, stdio: 'ignore' })
    child.unref()
  }
}
