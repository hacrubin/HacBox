import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  buildUpdateFeed,
  classifyDesktopAssetKey,
  desktopTargetForAssetKey,
  isTrustedReleaseDownloadUrl,
  isTrustedReleaseHtmlUrl
} from './generate_update_feed.mjs'

const REPO = 'hacrubin/HacBox'
const BASE = `https://github.com/${REPO}/releases/download`
const HASH_A = 'a'.repeat(64)
const HASH_B = 'b'.repeat(64)
const HASH_C = 'c'.repeat(64)
const HASH_D = 'd'.repeat(64)
const HASH_E = 'e'.repeat(64)
const HASH_F = 'f'.repeat(64)

test('trusted release URL validation rejects foreign hosts, http, userinfo and path traversal', () => {
  assert.equal(isTrustedReleaseDownloadUrl(`${BASE}/v0.2.8/HacBox-v0.2.8-arm64-v8a.apk`, REPO), true)
  assert.equal(isTrustedReleaseDownloadUrl(`http://github.com/${REPO}/releases/download/v0.2.8/a.apk`, REPO), false)
  assert.equal(isTrustedReleaseDownloadUrl('https://evil.example/hacrubin/HacBox/releases/download/v0.2.8/a.apk', REPO), false)
  assert.equal(isTrustedReleaseDownloadUrl(`https://user@github.com/${REPO}/releases/download/v0.2.8/a.apk`, REPO), false)
  assert.equal(isTrustedReleaseDownloadUrl(`https://github.com/${REPO}/releases/download/v0.2.8/../../other/a.apk`, REPO), false)
  assert.equal(isTrustedReleaseHtmlUrl(`https://github.com/${REPO}/releases/tag/v0.2.8`, REPO), true)
  assert.equal(isTrustedReleaseHtmlUrl('https://evil.example/releases', REPO), false)
})

test('Windows-only hotfix keeps latest Android APK separate and resolves checksums from metadata/sums', async () => {
  const releases = [
    {
      tag_name: 'v0.2.9.1',
      name: 'HacBox v0.2.9.1',
      body: 'Windows hotfix',
      draft: false,
      prerelease: false,
      published_at: '2026-12-18T10:00:00Z',
      html_url: `https://github.com/${REPO}/releases/tag/v0.2.9.1`,
      assets: [
        {
          id: 201,
          name: 'HacBox-v0.2.9.1-win-x64.zip',
          size: 90000000,
          browser_download_url: `${BASE}/v0.2.9.1/HacBox-v0.2.9.1-win-x64.zip`,
          digest: ''
        },
        {
          id: 202,
          name: 'desktop-release-meta.json',
          size: 512,
          browser_download_url: `${BASE}/v0.2.9.1/desktop-release-meta.json`
        }
      ]
    },
    {
      tag_name: 'v0.2.9',
      name: 'HacBox v0.2.9',
      body: 'Full release',
      draft: false,
      prerelease: false,
      published_at: '2026-12-17T10:00:00Z',
      html_url: `https://github.com/${REPO}/releases/tag/v0.2.9`,
      assets: [
        {
          id: 101,
          name: 'HacBox-v0.2.9-arm64-v8a.apk',
          size: 65000000,
          browser_download_url: `${BASE}/v0.2.9/HacBox-v0.2.9-arm64-v8a.apk`,
          digest: ''
        },
        {
          id: 102,
          name: 'release-meta.json',
          size: 400,
          browser_download_url: `${BASE}/v0.2.9/release-meta.json`
        },
        {
          id: 103,
          name: 'SHA256SUMS.txt',
          size: 100,
          browser_download_url: `${BASE}/v0.2.9/SHA256SUMS.txt`
        },
        {
          id: 104,
          name: 'HacBox-v0.2.9-win-x64.msi',
          size: 95000000,
          browser_download_url: `${BASE}/v0.2.9/HacBox-v0.2.9-win-x64.msi`,
          digest: `sha256:${HASH_C}`
        }
      ]
    }
  ]

  const remoteFiles = {
    [`${BASE}/v0.2.9.1/desktop-release-meta.json`]: JSON.stringify({
      version: '0.2.9.1',
      singBoxVersion: '1.14.6',
      assets: {
        'win32-x64-zip': { name: 'HacBox-v0.2.9.1-win-x64.zip', sha256: HASH_B }
      }
    }),
    [`${BASE}/v0.2.9/release-meta.json`]: JSON.stringify({
      version: '0.2.9',
      versionCode: 20999,
      apkName: 'HacBox-v0.2.9-arm64-v8a.apk'
    }),
    [`${BASE}/v0.2.9/SHA256SUMS.txt`]: `${HASH_A}  HacBox-v0.2.9-arm64-v8a.apk\n`
  }

  const feed = await buildUpdateFeed(releases, {
    repository: REPO,
    generatedAt: '2026-12-18T12:00:00Z',
    fetchText: async (url) => {
      if (!(url in remoteFiles)) throw new Error(`unexpected fetch ${url}`)
      return remoteFiles[url]
    }
  })

  assert.equal(feed.schemaVersion, 1)
  assert.equal(feed.android.tag, 'v0.2.9')
  assert.equal(feed.android.versionCode, 20999)
  assert.equal(feed.android.assets[0].sha256, HASH_A)
  assert.equal(feed.desktop['win32-x64'].tag, 'v0.2.9.1')
  assert.equal(feed.desktop['win32-x64'].assets['win32-x64-zip'].sha256, HASH_B)
  assert.equal(feed.desktop['linux-x64'], undefined)
  assert.equal(feed.desktop['darwin-arm64'], undefined)
  assert.equal(feed.desktop['darwin-x64'], undefined)
})

test('Desktop asset classification matches Rust hacbox-platform keys and rejects sidecars and retired macOS', () => {
  // Windows x64 (both pure-Rust `-win32-x64.zip` and legacy `-win-x64.zip` / `.msi`)
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-win32-x64.zip'), 'win32-x64-zip')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.9.1-win-x64.zip'), 'win32-x64-zip')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.9-win-x64.msi'), 'win32-x64-msi')
  assert.equal(desktopTargetForAssetKey('win32-x64-zip'), 'win32-x64')
  assert.equal(desktopTargetForAssetKey('win32-x64-msi'), 'win32-x64')

  // Linux x64 (key `linux-x64-tar.gz` matches desktop/crates/hacbox-platform/src/target.rs)
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.AppImage'), 'linux-x64-appimage')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x86_64.AppImage'), 'linux-x64-appimage')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.deb'), 'linux-x64-deb')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-amd64.deb'), 'linux-x64-deb')
  assert.equal(classifyDesktopAssetKey('hacbox_0.3.0_amd64.deb'), 'linux-x64-deb')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.tar.gz'), 'linux-x64-tar.gz')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x86_64.tar.gz'), 'linux-x64-tar.gz')
  assert.equal(desktopTargetForAssetKey('linux-x64-appimage'), 'linux-x64')
  assert.equal(desktopTargetForAssetKey('linux-x64-deb'), 'linux-x64')
  assert.equal(desktopTargetForAssetKey('linux-x64-tar.gz'), 'linux-x64')

  // Checksum, signature, and metadata sidecars must NEVER classify as installers.
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-win32-x64.zip.sha256'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.AppImage.sha256'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.deb.sha256'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.tar.gz.sha256'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.tar.gz.sha512'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.tar.gz.sha256sum'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.AppImage.sig'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.AppImage.zsync'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-x64.deb.asc'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-arm64.AppImage'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-linux-arm64.deb'), '')

  // Retired macOS assets must be ignored on the active feed.
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-macos-arm64.dmg'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-macos-arm64.zip'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-macos-x64.dmg'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-darwin-x64.zip'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.0-macos-arm64.dmg'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.2-macos-arm64.zip'), 'darwin-arm64-zip')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.2.1-darwin-arm64.dmg'), 'darwin-arm64-dmg')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.2.1-darwin-x64.dmg'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.3-macos-x64.zip'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.3.3-macos-x64.zip.sha256'), '')
  assert.equal(desktopTargetForAssetKey('darwin-arm64-dmg'), 'darwin-arm64')
  assert.equal(desktopTargetForAssetKey('darwin-x64-zip'), '')
})

test('Linux x64 and pure-Rust Windows ZIP resolve independently of Android with sidecar/meta/sums verification', async () => {
  const releases = [
    {
      tag_name: 'v0.3.0.1',
      name: 'HacBox v0.3.0.1',
      body: 'Linux hotfix',
      draft: false,
      prerelease: false,
      published_at: '2026-12-20T10:00:00Z',
      html_url: `https://github.com/${REPO}/releases/tag/v0.3.0.1`,
      assets: [
        {
          id: 301,
          name: 'HacBox-v0.3.0.1-linux-x64.AppImage',
          size: 26000000,
          browser_download_url: `${BASE}/v0.3.0.1/HacBox-v0.3.0.1-linux-x64.AppImage`,
          digest: ''
        },
        {
          id: 302,
          name: 'HacBox-v0.3.0.1-linux-x64.AppImage.sha256',
          size: 100,
          browser_download_url: `${BASE}/v0.3.0.1/HacBox-v0.3.0.1-linux-x64.AppImage.sha256`
        },
        {
          id: 303,
          name: 'HacBox-v0.3.0.1-linux-x64.deb',
          size: 24000000,
          browser_download_url: `${BASE}/v0.3.0.1/HacBox-v0.3.0.1-linux-x64.deb`,
          digest: ''
        },
        {
          id: 304,
          name: 'HacBox-v0.3.0.1-linux-x64.tar.gz',
          size: 25000000,
          browser_download_url: `${BASE}/v0.3.0.1/HacBox-v0.3.0.1-linux-x64.tar.gz`,
          digest: ''
        },
        {
          id: 305,
          name: 'HacBox-v0.3.0.1-linux-x64.tar.gz.sha256',
          size: 100,
          browser_download_url: `${BASE}/v0.3.0.1/HacBox-v0.3.0.1-linux-x64.tar.gz.sha256`
        },
        {
          id: 306,
          name: 'desktop-release-meta.json',
          size: 512,
          browser_download_url: `${BASE}/v0.3.0.1/desktop-release-meta.json`
        },
        {
          id: 307,
          name: 'SHA256SUMS-desktop.txt',
          size: 256,
          browser_download_url: `${BASE}/v0.3.0.1/SHA256SUMS-desktop.txt`
        }
      ]
    },
    {
      tag_name: 'v0.3.0',
      name: 'HacBox v0.3.0',
      body: 'Pure-Rust Rune Desktop + Android release',
      draft: false,
      prerelease: false,
      published_at: '2026-12-19T10:00:00Z',
      html_url: `https://github.com/${REPO}/releases/tag/v0.3.0`,
      assets: [
        {
          id: 401,
          name: 'HacBox-v0.3.0-arm64-v8a.apk',
          size: 55000000,
          browser_download_url: `${BASE}/v0.3.0/HacBox-v0.3.0-arm64-v8a.apk`,
          digest: `sha256:${HASH_A}`
        },
        {
          id: 402,
          name: 'release-meta.json',
          size: 300,
          browser_download_url: `${BASE}/v0.3.0/release-meta.json`
        },
        {
          id: 403,
          name: 'HacBox-v0.3.0-win32-x64.zip',
          size: 28000000,
          browser_download_url: `${BASE}/v0.3.0/HacBox-v0.3.0-win32-x64.zip`,
          digest: `sha256:${HASH_C}`
        },
        {
          id: 404,
          name: 'HacBox-v0.3.0-win32-x64.zip.sha256',
          size: 100,
          browser_download_url: `${BASE}/v0.3.0/HacBox-v0.3.0-win32-x64.zip.sha256`
        },
        {
          id: 405,
          name: 'HacBox-v0.3.0-linux-x64.AppImage.sha256',
          size: 100,
          browser_download_url: `${BASE}/v0.3.0/HacBox-v0.3.0-linux-x64.AppImage.sha256`
        },
        {
          id: 406,
          name: 'HacBox-v0.3.0-macos-arm64.dmg',
          size: 99000000,
          browser_download_url: `${BASE}/v0.3.0/HacBox-v0.3.0-macos-arm64.dmg`,
          digest: `sha256:${HASH_D}`
        }
      ]
    }
  ]

  const remoteFiles = {
    [`${BASE}/v0.3.0.1/desktop-release-meta.json`]: JSON.stringify({
      version: '0.3.0.1',
      singBoxVersion: '1.14.6',
      assets: {
        'linux-x64-appimage': { name: 'HacBox-v0.3.0.1-linux-x64.AppImage', sha256: HASH_D }
      }
    }),
    [`${BASE}/v0.3.0.1/SHA256SUMS-desktop.txt`]: `${HASH_E}  HacBox-v0.3.0.1-linux-x64.deb\n`,
    [`${BASE}/v0.3.0.1/HacBox-v0.3.0.1-linux-x64.tar.gz.sha256`]: `${HASH_F}  HacBox-v0.3.0.1-linux-x64.tar.gz\n`,
    [`${BASE}/v0.3.0/release-meta.json`]: JSON.stringify({
      version: '0.3.0',
      versionCode: 30099,
      apkName: 'HacBox-v0.3.0-arm64-v8a.apk'
    })
  }

  const feed = await buildUpdateFeed(releases, {
    repository: REPO,
    generatedAt: '2026-12-20T12:00:00Z',
    fetchText: async (url) => {
      if (!(url in remoteFiles)) throw new Error(`unexpected fetch ${url}`)
      return remoteFiles[url]
    }
  })

  assert.equal(feed.android.tag, 'v0.3.0')
  assert.equal(feed.android.versionCode, 30099)
  assert.equal(feed.desktop['win32-x64'].tag, 'v0.3.0')
  assert.deepEqual(Object.keys(feed.desktop['win32-x64'].assets), ['win32-x64-zip'])
  assert.equal(feed.desktop['win32-x64'].assets['win32-x64-zip'].sha256, HASH_C)

  const linux = feed.desktop['linux-x64']
  assert.ok(linux)
  assert.equal(linux.tag, 'v0.3.0.1')
  assert.equal(linux.version, '0.3.0.1')
  assert.equal(linux.singBoxVersion, '1.14.6')
  assert.deepEqual(Object.keys(linux.assets).sort(), ['linux-x64-appimage', 'linux-x64-deb', 'linux-x64-tar.gz'])
  assert.equal(linux.assets['linux-x64-appimage'].sha256, HASH_D)
  assert.equal(linux.assets['linux-x64-deb'].sha256, HASH_E)
  assert.equal(linux.assets['linux-x64-tar.gz'].sha256, HASH_F)
  assert.equal(feed.desktop['darwin-arm64'], undefined)
  assert.equal(feed.desktop['darwin-x64'], undefined)
})

test('Linux release with mismatched .sha256 sidecar filename fails instead of accepting bad checksum', async () => {
  await assert.rejects(
    buildUpdateFeed(
      [
        {
          tag_name: 'v0.3.1',
          draft: false,
          prerelease: false,
          assets: [
            {
              id: 501,
              name: 'HacBox-v0.3.1-linux-x64.tar.gz',
              browser_download_url: `${BASE}/v0.3.1/HacBox-v0.3.1-linux-x64.tar.gz`,
              digest: ''
            },
            {
              id: 502,
              name: 'HacBox-v0.3.1-linux-x64.tar.gz.sha256',
              browser_download_url: `${BASE}/v0.3.1/HacBox-v0.3.1-linux-x64.tar.gz.sha256`
            }
          ]
        }
      ],
      {
        repository: REPO,
        fetchText: async () => `${HASH_F}  HacBox-v0.3.1-linux-x64.AppImage\n`
      }
    ),
    /SHA-256/
  )
})

test('Android SHA-256 fallback ignores Linux per-artifact .sha256 sidecars', async () => {
  const fetched = []
  await assert.rejects(
    buildUpdateFeed(
      [
        {
          tag_name: 'v0.3.2',
          draft: false,
          prerelease: false,
          assets: [
            {
              id: 601,
              name: 'HacBox-v0.3.2-arm64-v8a.apk',
              browser_download_url: `${BASE}/v0.3.2/HacBox-v0.3.2-arm64-v8a.apk`,
              digest: ''
            },
            {
              id: 602,
              name: 'HacBox-v0.3.2-linux-x64.AppImage',
              browser_download_url: `${BASE}/v0.3.2/HacBox-v0.3.2-linux-x64.AppImage`,
              digest: `sha256:${HASH_D}`
            },
            {
              id: 603,
              name: 'HacBox-v0.3.2-linux-x64.AppImage.sha256',
              browser_download_url: `${BASE}/v0.3.2/HacBox-v0.3.2-linux-x64.AppImage.sha256`
            }
          ]
        }
      ],
      {
        repository: REPO,
        fetchText: async (url) => {
          fetched.push(url)
          return `${HASH_D}\n`
        }
      }
    ),
    /SHA-256/
  )
  assert.deepEqual(fetched, [])
})

test('skips prereleases and rejects missing checksums or failed advertised metadata instead of downgrading', async () => {
  // Exact extension matching must reject checksum sidecars like .zip.sha256.
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-win-x64.zip'), 'win32-x64-zip')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-win-x64.zip.sha256'), '')
  assert.equal(classifyDesktopAssetKey('HacBox-v0.2.8-win-x64.msi.sig'), '')

  // Prerelease-only repository must not emit an update on the stable channel.
  const preOnly = await buildUpdateFeed(
    [
      {
        tag_name: 'v0.3.0-beta.1',
        draft: false,
        prerelease: true,
        assets: [
          {
            id: 1,
            name: 'HacBox-v0.3.0-beta.1-arm64-v8a.apk',
            browser_download_url: `${BASE}/v0.3.0-beta.1/HacBox-v0.3.0-beta.1-arm64-v8a.apk`,
            digest: `sha256:${HASH_A}`
          }
        ]
      },
      {
        tag_name: 'v0.3.0-rc.1',
        draft: false,
        prerelease: false,
        assets: [
          {
            id: 2,
            name: 'HacBox-v0.3.0-rc.1-win-x64.zip',
            browser_download_url: `${BASE}/v0.3.0-rc.1/HacBox-v0.3.0-rc.1-win-x64.zip`,
            digest: `sha256:${HASH_B}`
          }
        ]
      }
    ],
    { repository: REPO, fetchText: async () => '' }
  )
  assert.equal(preOnly.android, null)
  assert.equal(preOnly.desktop['win32-x64'], undefined)

  // Latest stable release with unreachable advertised release-meta.json must fail rather than emitting versionCode=0 or downgrading.
  await assert.rejects(
    buildUpdateFeed(
      [
        {
          tag_name: 'v0.2.10',
          draft: false,
          prerelease: false,
          assets: [
            {
              id: 10,
              name: 'HacBox-v0.2.10-arm64-v8a.apk',
              browser_download_url: `${BASE}/v0.2.10/HacBox-v0.2.10-arm64-v8a.apk`,
              digest: `sha256:${HASH_A}`
            },
            {
              id: 11,
              name: 'release-meta.json',
              url: `https://api.github.com/repos/${REPO}/releases/assets/11`,
              browser_download_url: `${BASE}/v0.2.10/release-meta.json`
            }
          ]
        },
        {
          tag_name: 'v0.2.8',
          draft: false,
          prerelease: false,
          assets: [
            {
              id: 12,
              name: 'HacBox-v0.2.8-arm64-v8a.apk',
              browser_download_url: `${BASE}/v0.2.8/HacBox-v0.2.8-arm64-v8a.apk`,
              digest: `sha256:${HASH_B}`
            }
          ]
        }
      ],
      {
        repository: REPO,
        fetchText: async () => {
          throw new Error('timeout')
        }
      }
    ),
    /release-meta\.json/
  )

  // Latest stable release with missing SHA-256 must fail rather than silently falling back to an older version.
  await assert.rejects(
    buildUpdateFeed(
      [
        {
          tag_name: 'v0.2.10',
          draft: false,
          prerelease: false,
          assets: [
            {
              id: 20,
              name: 'HacBox-v0.2.10-arm64-v8a.apk',
              browser_download_url: `${BASE}/v0.2.10/HacBox-v0.2.10-arm64-v8a.apk`,
              digest: ''
            }
          ]
        },
        {
          tag_name: 'v0.2.8',
          draft: false,
          prerelease: false,
          assets: [
            {
              id: 21,
              name: 'HacBox-v0.2.8-arm64-v8a.apk',
              browser_download_url: `${BASE}/v0.2.8/HacBox-v0.2.8-arm64-v8a.apk`,
              digest: `sha256:${HASH_B}`
            }
          ]
        }
      ],
      { repository: REPO, fetchText: async () => '' }
    ),
    /SHA-256/
  )

  // Asset API URL falls back to browser_download_url when the API call fails.
  const fetched = []
  const recovered = await buildUpdateFeed(
    [
      {
        tag_name: 'v0.2.8',
        draft: false,
        prerelease: false,
        assets: [
          {
            id: 30,
            name: 'HacBox-v0.2.8-arm64-v8a.apk',
            browser_download_url: `${BASE}/v0.2.8/HacBox-v0.2.8-arm64-v8a.apk`,
            digest: `sha256:${HASH_B}`
          },
          {
            id: 31,
            name: 'release-meta.json',
            url: `https://api.github.com/repos/${REPO}/releases/assets/31`,
            browser_download_url: `${BASE}/v0.2.8/release-meta.json`
          },
          {
            id: 32,
            name: 'HacBox-v0.2.8-win-x64.zip',
            browser_download_url: 'https://evil.example/HacBox-v0.2.8-win-x64.zip',
            digest: `sha256:${HASH_C}`
          }
        ]
      }
    ],
    {
      repository: REPO,
      fetchText: async (url) => {
        fetched.push(url)
        if (url.includes('api.github.com')) throw new Error('503')
        return JSON.stringify({ version: '0.2.8', versionCode: 20899 })
      }
    }
  )
  assert.equal(recovered.android.tag, 'v0.2.8')
  assert.equal(recovered.android.versionCode, 20899)
  assert.equal(recovered.desktop['win32-x64'], undefined)
  assert.equal(fetched.length, 2)
})

test('Windows v0.3.0 release layout without .zip.sha256 sidecar stays 100% compatible with legacy v0.2.4-v0.2.8 includes() classifier under reversed asset order', async () => {
  // Exact asset set published by desktop-release.yml (Windows ZIP + meta + SHA256SUMS-desktop.txt, no .zip.sha256).
  const winReleaseAssets = [
    {
      id: 703,
      name: 'SHA256SUMS-desktop.txt',
      size: 100,
      browser_download_url: `${BASE}/v0.3.0/SHA256SUMS-desktop.txt`
    },
    {
      id: 702,
      name: 'desktop-release-meta.json',
      size: 320,
      browser_download_url: `${BASE}/v0.3.0/desktop-release-meta.json`
    },
    {
      id: 701,
      name: 'HacBox-v0.3.0-win-x64.zip',
      size: 29000000,
      browser_download_url: `${BASE}/v0.3.0/HacBox-v0.3.0-win-x64.zip`,
      digest: ''
    }
  ]

  // Legacy v0.2.4–v0.2.8 classifier used `includes('-win-x64.zip')` and picked the first match.
  const legacyClassify = (name) => {
    const lower = String(name || '').toLowerCase()
    if (lower.includes('-win-x64.msi') || (lower.endsWith('.msi') && !lower.includes('arm64'))) return 'win32-x64-msi'
    if (lower.includes('-win-x64.zip')) return 'win32-x64-zip'
    return ''
  }
  for (const ordered of [winReleaseAssets, [...winReleaseAssets].reverse()]) {
    const firstMatch = ordered.find((a) => legacyClassify(a.name) === 'win32-x64-zip')
    assert.equal(firstMatch?.name, 'HacBox-v0.3.0-win-x64.zip')
  }

  // New feed generator resolves SHA-256 cleanly from desktop-release-meta.json / SHA256SUMS-desktop.txt without a sidecar.
  const feed = await buildUpdateFeed(
    [
      {
        tag_name: 'v0.3.0',
        name: 'HacBox v0.3.0',
        body: 'v0.3.0 release',
        draft: false,
        prerelease: false,
        published_at: '2026-12-25T10:00:00Z',
        html_url: `https://github.com/${REPO}/releases/tag/v0.3.0`,
        assets: winReleaseAssets
      }
    ],
    {
      repository: REPO,
      fetchText: async (url) => {
        if (url.endsWith('/desktop-release-meta.json')) {
          return JSON.stringify({
            version: '0.3.0',
            singBoxVersion: '1.14.6',
            assets: { 'win32-x64-zip': { name: 'HacBox-v0.3.0-win-x64.zip', sha256: HASH_C } }
          })
        }
        throw new Error(`unexpected fetch ${url}`)
      }
    }
  )
  assert.equal(feed.desktop['win32-x64'].tag, 'v0.3.0')
  assert.equal(feed.desktop['win32-x64'].assets['win32-x64-zip'].name, 'HacBox-v0.3.0-win-x64.zip')
  assert.equal(feed.desktop['win32-x64'].assets['win32-x64-zip'].sha256, HASH_C)
})
