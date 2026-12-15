const repository = 'hacrubin/HacBox'
const tagPattern = /^v\d+\.\d+\.\d+(?:\.\d+)?$/

export function detectPlatform({ userAgentData, userAgent = '', platform = '', maxTouchPoints = 0 }) {
  const os = userAgentData?.platform || platform
  if (/iPhone|iPad|iPod|Windows Phone/i.test(userAgent) || (/^Mac/i.test(os) && maxTouchPoints > 1)) return null
  if (/Android/i.test(os) || /Android/i.test(userAgent)) return 'android'
  if (/^Win/i.test(os) || /Windows NT/i.test(userAgent)) return 'windows'
  if (/^Mac/i.test(os) || /Macintosh/i.test(userAgent)) return 'mac'
  return null
}

export function installerFor(platform, architecture) {
  if (platform === 'windows') return 'win-x64.msi'
  if (platform === 'android') return 'arm64-v8a.apk'
  if (platform === 'mac') {
    if (architecture === 'arm' || architecture === 'arm64') return 'macos-arm64.dmg'
    if (architecture === 'x86' || architecture === 'x64') return 'macos-x64.dmg'
  }
  return null
}

export async function macArchitecture(browser) {
  // Apple Silicon can also report "Intel Mac" in the UA. Leave the choice open without a hint.
  try {
    const hints = await browser.userAgentData?.getHighEntropyValues?.(['architecture'])
    return hints?.architecture
  } catch {
    return undefined
  }
}

function newerTag(candidate, current) {
  const parts = current.slice(1).split('.').map(Number)
  const next = candidate.slice(1).split('.').map(Number)
  for (let index = 0; index < 4; index++) {
    const diff = (next[index] || 0) - (parts[index] || 0)
    if (diff !== 0) return diff > 0
  }
  return false
}

export function latestPackages(releases, packages) {
  // A Windows-only hotfix must not hide the latest APK or DMG.
  const latest = new Map(packages)
  for (const release of releases) {
    const tag = release.tag_name
    if (release.draft || release.prerelease || !tagPattern.test(tag) || !Array.isArray(release.assets)) continue

    for (const [suffix, current] of latest) {
      if (!newerTag(tag, current)) continue
      const name = `HacBox-${tag}-${suffix}`
      const found = release.assets.some((asset) => asset.name === name && asset.state === 'uploaded' && asset.size > 0)
      if (found) latest.set(suffix, tag)
    }
  }
  return latest
}

export async function refreshPackages(links) {
  // Start with the verified links in the page, including when GitHub is slow or rate-limited.
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), 2500)
  try {
    const response = await fetch(`https://api.github.com/repos/${repository}/releases?per_page=20`, {
      signal: controller.signal,
      credentials: 'omit',
      referrerPolicy: 'no-referrer'
    })
    if (!response.ok) return
    const releases = await response.json()
    if (!Array.isArray(releases)) return

    const versions = new Map(links.map((link) => [link.dataset.package, link.href.split('/').at(-2)]))
    const latest = latestPackages(releases, versions)
    for (const link of links) {
      const suffix = link.dataset.package
      const tag = latest.get(suffix)
      if (tag === versions.get(suffix)) continue
      link.href = `https://github.com/${repository}/releases/download/${tag}/HacBox-${tag}-${suffix}`
    }
  } catch {
    // Keep the bundled links when the API is unavailable.
  } finally {
    clearTimeout(timer)
  }
}
