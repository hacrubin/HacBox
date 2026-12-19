const repository = 'hacrubin/HacBox'
const tagPattern = /^v\d+\.\d+\.\d+(?:\.\d+)?$/
const downloadPrefix = `https://github.com/${repository}/releases/download/`

const STATIC_FEED_KEY = {
  'win32-x64.zip': ['desktop', 'win32-x64', 'win32-x64-zip'],
  'win-x64.zip': ['desktop', 'win32-x64', 'win32-x64-zip'],
  'win-x64.msi': ['desktop', 'win32-x64', 'win32-x64-msi'],
  'linux-x64.AppImage': ['desktop', 'linux-x64', 'linux-x64-appimage'],
  'linux-x64.deb': ['desktop', 'linux-x64', 'linux-x64-deb'],
  'linux-x64.tar.gz': ['desktop', 'linux-x64', 'linux-x64-tar.gz']
}

const RELEASE_SUFFIX_ALIASES = {
  'win32-x64.zip': ['win32-x64.zip', 'win-x64.zip'],
  'win-x64.zip': ['win32-x64.zip', 'win-x64.zip'],
  'win-x64.msi': ['win-x64.msi'],
  'arm64-v8a.apk': ['arm64-v8a.apk'],
  'linux-x64.AppImage': ['linux-x64.AppImage', 'linux-x86_64.AppImage', 'linux-amd64.AppImage'],
  'linux-x64.deb': ['linux-x64.deb', 'linux-amd64.deb', 'linux-x86_64.deb'],
  'linux-x64.tar.gz': ['linux-x64.tar.gz', 'linux-x86_64.tar.gz', 'linux-amd64.tar.gz']
}

export function detectPlatform({ userAgentData, userAgent = '', platform = '', maxTouchPoints = 0 }) {
  const os = userAgentData?.platform || platform
  if (/iPhone|iPad|iPod|Windows Phone|CrOS/i.test(userAgent) || (/^Mac/i.test(os) && maxTouchPoints > 1)) return null
  if (/Android/i.test(os) || /Android/i.test(userAgent)) return 'android'
  if (/^Win/i.test(os) || /Windows NT/i.test(userAgent)) return 'windows'
  if (/Linux|X11/i.test(os) || (/Linux/i.test(userAgent) && !/Android/i.test(userAgent))) return 'linux'
  return null
}

export function installerFor(platform) {
  if (platform === 'windows') return 'win32-x64.zip'
  if (platform === 'linux') return 'linux-x64.AppImage'
  if (platform === 'android') return 'arm64-v8a.apk'
  return null
}

function isTrustedDownloadUrl(url) {
  return typeof url === 'string' && url.startsWith(downloadPrefix) && !url.includes('..')
}

function tagFromDownloadUrl(href) {
  if (!isTrustedDownloadUrl(href)) return ''
  const tag = href.split('/').at(-2) || ''
  return tagPattern.test(tag) ? tag : ''
}

function newerTag(candidate, current) {
  if (!tagPattern.test(candidate)) return false
  if (!current || !tagPattern.test(current)) return true
  const parts = current.slice(1).split('.').map(Number)
  const next = candidate.slice(1).split('.').map(Number)
  for (let index = 0; index < 4; index++) {
    const diff = (next[index] || 0) - (parts[index] || 0)
    if (diff !== 0) return diff > 0
  }
  return false
}

export function latestPackages(releases, packages) {
  // Platform-specific hotfixes must not hide the latest Android APK, Windows ZIP, or Linux packages.
  const latest = new Map(
    Array.from(packages, ([suffix, current]) => [
      suffix,
      typeof current === 'string' ? { tag: current, url: '' } : { tag: current?.tag || '', url: current?.url || '' }
    ])
  )
  for (const release of releases) {
    const tag = release.tag_name
    if (release.draft || release.prerelease || !tagPattern.test(tag) || !Array.isArray(release.assets)) continue

    for (const [suffix, current] of latest) {
      if (!newerTag(tag, current.tag)) continue
      const aliases = RELEASE_SUFFIX_ALIASES[suffix] || [suffix]
      const expectedNames = new Set(aliases.map((alias) => `HacBox-${tag}-${alias}`.toLowerCase()))
      const match = release.assets.find(
        (asset) =>
          typeof asset.name === 'string' &&
          expectedNames.has(asset.name.toLowerCase()) &&
          (!asset.state || asset.state === 'uploaded') &&
          Number(asset.size || 0) > 0
      )
      if (match) {
        const url = isTrustedDownloadUrl(match.browser_download_url)
          ? match.browser_download_url
          : `${downloadPrefix}${tag}/${match.name}`
        latest.set(suffix, { tag, url })
      }
    }
  }
  return latest
}

export function applyStaticFeed(feed, links) {
  if (!feed || feed.schemaVersion !== 1) return false
  let resolvedCount = 0
  for (const link of links) {
    const suffix = link.dataset.package
    let downloadUrl = ''
    if (suffix === 'arm64-v8a.apk') {
      const apk = feed.android?.assets?.find((asset) => String(asset?.name || '').toLowerCase().endsWith('.apk'))
      downloadUrl = apk?.downloadUrl || ''
    } else if (suffix in STATIC_FEED_KEY) {
      const [section, target, key] = STATIC_FEED_KEY[suffix]
      downloadUrl = feed[section]?.[target]?.assets?.[key]?.downloadUrl || ''
    }
    if (isTrustedDownloadUrl(downloadUrl)) {
      const currentTag = tagFromDownloadUrl(link.href)
      const nextTag = tagFromDownloadUrl(downloadUrl)
      if (nextTag && newerTag(nextTag, currentTag)) {
        link.href = downloadUrl
      }
      resolvedCount++
    }
  }
  return resolvedCount === links.length && links.length > 0
}

export async function refreshPackages(links) {
  // Prefer same-origin static update feed generated at deploy time (zero GitHub API rate limit).
  try {
    const feedController = new AbortController()
    const feedTimer = setTimeout(() => feedController.abort(), 2000)
    try {
      const feedRes = await fetch('./updates/latest.json', {
        signal: feedController.signal,
        credentials: 'omit'
      })
      if (feedRes.ok) {
        const feed = await feedRes.json()
        if (applyStaticFeed(feed, links)) return
      }
    } finally {
      clearTimeout(feedTimer)
    }
  } catch {
    // Fall back to GitHub Releases API when static feed is unavailable (e.g. local preview).
  }

  // Keep verified links in the page when GitHub is slow or rate-limited.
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

    const versions = new Map(links.map((link) => [link.dataset.package, tagFromDownloadUrl(link.href)]))
    const latest = latestPackages(releases, versions)
    for (const link of links) {
      const suffix = link.dataset.package
      const entry = latest.get(suffix)
      if (!entry || !entry.url || entry.tag === versions.get(suffix)) continue
      link.href = entry.url
    }
  } catch {
    // Keep the bundled links when the API is unavailable.
  } finally {
    clearTimeout(timer)
  }
}
