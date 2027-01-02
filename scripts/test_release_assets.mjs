import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { inventory, prepare } from './desktop_release_assets.mjs'
import { buildUpdateFeed } from './generate_update_feed.mjs'

const tag = 'v0.3.3'
const options = {tag, platform: 'windows', sourceCommit: 'abc', singBoxVersion: '1.14.6'}
const linux = {...options, platform: 'linux'}
const file = suffix => 'HacBox-' + tag + '-' + suffix
const local = names => new Map(names.map(suffix => [file(suffix), Buffer.from(suffix)]))
const winPkgs = local(['win-x64.zip', 'win-x64.msi'])
const bundles = local(['linux-x64.AppImage', 'linux-x64.deb', 'linux-x64.tar.gz'])
const empty = {remote: [], previous: null}
const manifest = 'desktop-release-meta.json'
const sums = 'SHA256SUMS-desktop.txt'

function published(output) {
  const previous = JSON.parse(output.get(manifest))
  return {previous, remote: Object.values(previous.assets).map(({name, size, sha256}) =>
    ({name, size, digest: 'sha256:' + sha256, state: 'uploaded'}))}
}

test('first Windows publication omits sidecars and the actual files resolve in the feed', async () => {
  const out = prepare(options, winPkgs, empty)
  assert.deepEqual([...out.keys()].sort(), [sums, manifest].sort())
  const files = new Map([...winPkgs, ...out])
  const assets = [...files].reverse().map(([name, bytes], id) => ({
    id: id + 1, name, size: bytes.length, state: 'uploaded',
    browser_download_url: 'https://github.com/hacrubin/HacBox/releases/download/' + tag + '/' + name
  }))
  assert.deepEqual(assets.filter(a => a.name.includes('-win-x64.zip')).map(a => a.name), [file('win-x64.zip')])
  assert.deepEqual(assets.filter(a => a.name.includes('-win-x64.msi')).map(a => a.name), [file('win-x64.msi')])
  const feed = await buildUpdateFeed([{tag_name: tag, assets}], {
    fetchText: async url => files.get(url.split('/').at(-1)).toString()
  })
  assert.equal(feed.desktop['win32-x64'].assets['win32-x64-zip'].sha256,
    published(out).previous.assets['win32-x64-zip'].sha256)
  assert.equal(feed.desktop['win32-x64'].assets['win32-x64-msi'].sha256,
    published(out).previous.assets['win32-x64-msi'].sha256)
})

test('Linux-only follow-up and then Windows-only rerun preserve all checksums', () => {
  const windows = published(prepare(options, winPkgs, empty))
  const merged = prepare({...linux, requireWindows: true}, bundles, windows)
  const rerun = prepare(options, winPkgs, published(merged))
  assert.equal(merged.get(sums), rerun.get(sums))
  assert.equal(merged.get(sums).trim().split('\n').length, 5)
  assert.equal([...merged.keys()].filter(n => n.endsWith('.sha256')).length, 3)
  assert.throws(() => prepare({...linux, requireWindows: true}, bundles, empty), /Windows ZIP and MSI/)
  assert.doesNotThrow(() => prepare(linux, bundles, empty))
})

test('reject absent, wrong-tag, incomplete or corrupt metadata when a peer is published', () => {
  const {remote, previous} = published(prepare(options, winPkgs, empty))
  for (const bad of [null, {...previous, tag:'v0.2.9'}, {tag,assets:{}}, {tag,assets:[]},
    {tag,assets:{'linux-x64-deb':previous.assets['win32-x64-zip']}}]) {
    assert.throws(() => prepare(linux, bundles, {remote, previous:bad}))
  }
  for (const diff of [{sha256:'wrong'}, {sha256:'0'.repeat(64)}, {size:1}, {name:file('other-win-x64.zip')}]) {
    const bad = structuredClone(previous)
    Object.assign(bad.assets['win32-x64-zip'], diff)
    assert.throws(() => prepare(linux, bundles, {remote, previous:bad}))
  }
  assert.throws(() => prepare(linux, bundles, {remote:[],previous}))
  assert.throws(() => prepare(linux, bundles, {remote:[...remote,...remote],previous}))
  assert.throws(() => prepare(options,local(['win-x64.zip','win-x64.msi','win-x64.zip.sha256']),empty))
  assert.throws(() => prepare(options,local(['win-x64.zip']),empty))
})

test('a rerun cannot silently keep a legacy ZIP or MSI sidecar on GitHub', () => {
  for (const sidecar of ['win-x64.zip.sha256', 'win-x64.msi.sha256']) {
    const old = published(prepare(options, winPkgs, empty))
    old.remote.unshift({name: file(sidecar), state: 'uploaded'})
    assert.throws(() => prepare(options, winPkgs, old), /legacy Windows (?:ZIP|MSI)/)
    assert.throws(() => prepare(linux, bundles, old), /legacy Windows (?:ZIP|MSI)/)
  }
})

test('inventory paginates, rejects failed HTTP requests, malformed JSON and wrong tags', async () => {
  const get = async path => {
    if (path === '/releases?per_page=100&page=1') return Array(100).fill({tag_name:'v0.1.0'})
    if (path === '/releases?per_page=100&page=2') return [{id:5,tag_name:tag}]
    if (path === '/releases/5/assets?per_page=100&page=1') return [{name:manifest,id:42,state:'uploaded'}]
    assert.fail(path)
  }
  const read = meta => inventory(tag, path => path === '/releases/assets/42' ? meta() : get(path))
  for (const status of [404, 503]) {
    await assert.rejects(read(() => {throw Error('HTTP '+status)}), /HTTP/)
  }
  await assert.rejects(read(() => JSON.parse('{')), SyntaxError)
  await assert.rejects(read(() => ({tag:'v0.2.9'})), /mismatch/)
  assert.deepEqual(await inventory(tag, async () => []), empty)
  assert.equal((await read(() => ({tag}))).previous.tag, tag)
})

test('macOS publishes only the Apple Silicon ZIP and DMG across three-platform reruns', async () => {
  const macos = {...options, platform: 'macos'}
  const pkgs = local(['macos-arm64.zip', 'macos-arm64.dmg'])
  const windows = published(prepare(options, winPkgs, empty))
  const others = published(prepare(linux, bundles, windows))
  assert.throws(() => prepare({...macos, requireWindows: true}, pkgs, empty), /Windows ZIP and MSI/)
  const merged = prepare({...macos, requireWindows: true}, pkgs, others)
  assert.equal(merged.get(sums).trim().split('\n').length, 7)
  assert.equal([...merged.keys()].filter(n => n.endsWith('.sha256')).length, 2)
  assert.throws(() => prepare(macos, local(['macos-arm64.zip']), empty), /Unexpected local/)
  const retired = local(['macos-x64.zip', 'macos-x64.dmg'])
  assert.throws(() => prepare(macos, new Map([...pkgs, ...retired]), empty), /Unexpected local/)
  const historical = published(merged)
  for (const [name, bytes] of retired) {
    const key = 'darwin-x64-' + name.split('.').at(-1)
    historical.previous.assets[key] = {name, size: bytes.length, sha256: 'a'.repeat(64)}
    historical.remote.push({name, size: bytes.length, state: 'uploaded'})
  }
  const rerun = prepare(options, winPkgs, historical)
  assert.equal(merged.get(sums), rerun.get(sums))
  assert.deepEqual(published(rerun).previous.assets, published(merged).previous.assets)
  const files = new Map([...pkgs, ...retired, ...merged])
  const assets = [...files].map(([name, bytes], id) => ({
    id: id + 1, name, size: bytes.length, state: 'uploaded',
    browser_download_url: 'https://github.com/hacrubin/HacBox/releases/download/' + tag + '/' + name
  }))
  const feed = await buildUpdateFeed([{tag_name: tag, assets}], {
    fetchText: async url => files.get(url.split('/').at(-1)).toString()
  })
  assert.equal(feed.desktop['darwin-x64'], undefined)
  const packages = feed.desktop['darwin-arm64'].assets
  assert.deepEqual(Object.keys(packages).sort(), ['darwin-arm64-dmg', 'darwin-arm64-zip'])
  for (const ext of ['zip', 'dmg']) {
    const key = 'darwin-arm64-' + ext
    assert.equal(packages[key].name, file('macos-arm64.' + ext))
    assert.equal(packages[key].sha256, published(merged).previous.assets[key].sha256)
  }
})

const workflow = name => readFileSync(new URL('../.github/workflows/' + name + '.yml', import.meta.url), 'utf8')

test('macOS CI, release and Pages agree on the Apple Silicon target', () => {
  const build = workflow('macos')
  const publish = workflow('desktop-release')
  const pages = workflow('pages')
  assert.match(build, /build_desktop_macos\.sh --arch arm64/)
  for (const yml of [build, publish]) assert.match(yml, /name: hacbox-desktop-macos-arm64\s/)
  assert.match(pages, /"darwin-arm64"/)
  for (const yml of [build, publish, pages]) {
    assert.doesNotMatch(yml, /macos-\d+-intel|darwin-x64|macos-x64|x86_64-apple-darwin/)
  }
})

test('all desktop jobs share the tag lock and merger. Android propagates zipalign failure', () => {
  const desktop = workflow('desktop-release')
  assert.equal(desktop.match(/group: desktop-assets-.*github.ref_name/g)?.length, 3)
  assert.match(desktop, /node scripts\/desktop_release_assets\.mjs windows/)
  assert.match(desktop, /node scripts\/desktop_release_assets\.mjs linux/)
  assert.match(desktop, /node scripts\/desktop_release_assets\.mjs macos/)
  assert.match(desktop, /export REQUIRE_WINDOWS=true/)
  for (const name of ['release','ci']) {
    const line = workflow(name).split('\n').find(l => l.includes('/zipalign"'))
    assert.match(line, /-c -P 16 -v 4/)
    assert.doesNotMatch(line, /[|;&]/)
  }
})

test('partial macOS publication cannot block verified Windows packages', async () => {
  const { remote } = published(prepare(options, winPkgs, empty))
  const assets = [...remote, {name: file('macos-arm64.zip'), state: 'uploaded', size: 10}]
    .map((a, id) => ({...a, id: id + 1,
      browser_download_url: 'https://github.com/hacrubin/HacBox/releases/download/' + tag + '/' + a.name}))
  const feed = await buildUpdateFeed([{tag_name: tag, assets}], {fetchText: () => assert.fail('unexpected fetch')})
  assert.equal(feed.desktop['win32-x64'].tag, tag)
  assert.equal(feed.desktop['darwin-arm64'], undefined)
})

test('macOS checks PRs and verifies the tested checksums before publishing', () => {
  const ci = workflow('macos')
  assert.match(ci, /pull_request:\s+branches: \[main\]/)
  assert.doesNotMatch(ci, /^  push:/m)
  for (const path of ['desktop/Cargo.lock', 'desktop/patches/**', 'core-daemon/go.mod', 'core-daemon/go.sum',
    'desktop/dist/HacBox-v*-macos-arm64.zip.sha256', 'desktop/dist/HacBox-v*-macos-arm64.dmg.sha256']) {
    assert.ok(ci.includes(path), path)
  }
  const publish = workflow('desktop-release').split('  publish-macos:')[1]
  assert.match(publish, /release-notes\/.*\.platforms.*\n\s+export REQUIRE_WINDOWS=true/)
  assert.match(publish, /sha256sum "\$file" \| diff - "\$file\.sha256"/)
})
