// All desktop jobs use this merger, including later single-platform reruns.
import { createHash } from 'node:crypto'
import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as sleep } from 'node:timers/promises'
import { classifyDesktopAssetKey as classify } from './generate_update_feed.mjs'

const metaName = 'desktop-release-meta.json'
const sumsName = 'SHA256SUMS-desktop.txt'
const packages = {
  windows: ['win-x64.zip', 'win-x64.msi'],
  linux: ['linux-x64.AppImage', 'linux-x64.deb', 'linux-x64.tar.gz'],
  macos: ['macos-arm64.zip', 'macos-arm64.dmg']
}

function check(ok, message) {
  if (!ok) throw new Error(message)
}

// A failed request (including 404) is never evidence that no release exists.
export async function inventory(tag, get) {
  async function list(path) {
    const result = []
    for (let page = 1; ; page++) {
      const rows = await get(path + '?per_page=100&page=' + page)
      check(Array.isArray(rows), 'Invalid GitHub listing')
      result.push(...rows)
      if (rows.length < 100) return result
    }
  }
  const release = (await list('/releases')).find(r => r.tag_name === tag)
  if (!release) return { remote: [], previous: null }
  check(Number.isSafeInteger(release.id), 'Invalid release ID')
  const remote = await list('/releases/' + release.id + '/assets')
  const meta = remote.find(a => a.name === metaName)
  if (!meta) return { remote, previous: null }
  check(meta.state === 'uploaded' && Number.isSafeInteger(meta.id), 'Metadata upload incomplete')
  const previous = await get('/releases/assets/' + meta.id, true)
  check(previous && previous.tag === tag, 'Existing release tag mismatch')
  return { remote, previous }
}

export function prepare({tag, platform, singBoxVersion, sourceCommit, requireWindows = false}, local, {remote, previous}) {
  check(/^v\d+\.\d+\.\d+(?:\.\d+)?(?:-[a-z0-9.-]+)?$/i.test(tag), 'Invalid release tag')
  check(Object.hasOwn(packages, platform), 'Invalid platform')
  const expected = packages[platform].map(suffix => 'HacBox-' + tag + '-' + suffix)
  check(local.size === expected.length && expected.every(name => local.has(name)), 'Unexpected local artifact set')
  const localKeys = new Set(expected.map(classify))
  check(!localKeys.has('') && localKeys.size === expected.length, 'Unsupported desktop release assets')
  const assets = {}
  const prior = previous?.assets
  if (previous !== null) {
    check(previous?.tag === tag && prior && typeof prior === 'object' && !Array.isArray(prior) &&
      Object.keys(prior).length > 0, 'Invalid previous metadata')
    for (const [key, entry] of Object.entries(prior)) {
      // A rerun of a historical tag can include the retired Mac target.
      // Only drop its exact old filenames. Validate every remaining entry.
      const retired = /^darwin-x64-(zip|dmg)$/.exec(key)
      if (retired && ['macos', 'darwin'].some(os =>
        entry?.name === 'HacBox-' + tag + '-' + os + '-x64.' + retired[1])) continue
      check(key && entry && typeof entry.name === 'string' && entry.name.startsWith('HacBox-' + tag + '-') &&
        !/[/\\\s]/.test(entry.name) && classify(entry.name) === key &&
        Number.isSafeInteger(entry.size) && entry.size > 0 &&
        typeof entry.sha256 === 'string' && /^[0-9a-f]{64}$/.test(entry.sha256), 'Invalid prior asset ' + key)
      if (!localKeys.has(key)) assets[key] = entry
    }
  }
  const seen = new Set()
  for (const asset of remote) {
    const key = classify(asset.name)
    // An older release may already contain an ambiguous checksum attachment.
    // Omitting it from a rerun would not remove it from the GitHub release.
    const lowerName = asset.name.toLowerCase()
    check(!lowerName.includes('-win-x64.zip') || key === 'win32-x64-zip',
      'Existing asset conflicts with legacy Windows ZIP detection')
    check(!lowerName.includes('-win-x64.msi') || key === 'win32-x64-msi',
      'Existing asset conflicts with legacy Windows MSI detection')
    if (!key) continue
    check(!seen.has(key), 'Duplicate platform asset ' + key)
    seen.add(key)
    if (localKeys.has(key)) {
      check(local.has(asset.name), 'Conflicting release filename ' + asset.name)
      continue
    }
    const entry = assets[key]
    check(asset.state === 'uploaded' && entry && entry.name === asset.name &&
      entry.size === asset.size && (!asset.digest || asset.digest === 'sha256:' + entry.sha256),
      'Missing or mismatched existing asset ' + key)
  }
  for (const key of Object.keys(assets)) check(seen.has(key), 'Inventory missing ' + key)
  if (requireWindows) {
    check(assets['win32-x64-zip'] && assets['win32-x64-msi'],
      'Expected existing Windows ZIP and MSI')
  }
  const output = new Map()
  for (const [name, bytes] of local) {
    check(bytes.length > 0, 'Empty artifact ' + name)
    const sha256 = createHash('sha256').update(bytes).digest('hex')
    assets[classify(name)] = {name, size: bytes.length, sha256}
    // Older Electron clients identify Windows installers by substring.
    if (platform !== 'windows') output.set(name + '.sha256', sha256 + '  ' + name + '\n')
  }
  const meta = {tag, version: tag.slice(1), singBoxVersion, sourceCommit, builtAt: new Date().toISOString(), assets}
  output.set(metaName, JSON.stringify(meta, null, 2) + '\n')
  output.set(sumsName, Object.values(assets).sort((a, b) => a.name.localeCompare(b.name))
    .map(a => a.sha256 + '  ' + a.name).join('\n') + '\n')
  return output
}

async function main() {
  const [platform, tag, singBoxVersion, sourceCommit] = process.argv.slice(2)
  const { GITHUB_REPOSITORY, GH_TOKEN, REQUIRE_WINDOWS } = process.env
  check(GITHUB_REPOSITORY && GH_TOKEN, 'Missing release repository or token')
  const get = async (path, binary) => {
    const response = await fetch('https://api.github.com/repos/' + GITHUB_REPOSITORY + path, {
      headers: { Authorization: 'Bearer ' + GH_TOKEN,
        Accept: binary ? 'application/octet-stream' : 'application/vnd.github+json' },
      signal: AbortSignal.timeout(20000)
    })
    check(response.ok, 'GitHub ' + path + ' returned HTTP ' + response.status)
    return response.json()
  }
  const dir = 'desktop_assets'
  const local = new Map(readdirSync(dir).map(name => [name, readFileSync(join(dir, name))]))
  const options = {platform, tag, sourceCommit, singBoxVersion, requireWindows: REQUIRE_WINDOWS === 'true'}
  // Retry a fresh inventory, never a partially merged result.
  for (let attempt = 1; ; attempt++) {
    let output
    try {
      output = prepare(options, local, await inventory(tag, get))
    } catch (error) {
      if (attempt >= 5) throw error
      console.warn('Release inventory check failed, retrying (' + attempt + '/5)')
      await sleep(3000)
      continue
    }
    for (const [name, data] of output) writeFileSync(join(dir, name), data)
    console.log(output.get(sumsName))
    return
  }
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  await main()
}
