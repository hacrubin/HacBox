import { ACKNOWLEDGEMENTS, PALETTES, PROTOCOLS, RELEASES } from './data.js'
import { initWinBridge } from './bridge.js'
import { detectPlatform, installerFor, macArchitecture, refreshPackages } from './downloads.js'

const I18N = {
  zh: {
    pageTitle: 'HacBox — 跨平台代理客户端',
    navProtocols: '协议支持',
    navHighlights: '亮点功能',
    navChangelog: '更新日志',
    navDownload: '下载',
    accentTitle: '强调色',
    themeLight: '浅色',
    themeDark: '深色',
    themeOled: 'OLED',
    heroSub: '基于 sing-box 的跨平台代理客户端',
    preview: 'HacBox 桌面端和 Android 仪表盘',
    chooseDownload: '选择下载版本',
    windows: '下载 Windows 版',
    android: '下载 Android 版',
    mac: '下载 macOS 版',
    otherPlatforms: '其他平台',
    proxy: '代理协议',
    vpn: 'VPN 隧道',
    transport: '传输与安全',
    legacy: '其他方式',
    wbTitle: '透明代理',
    wbDesc: 'Windows 透明代理演示 · 按应用或进程代理，无需虚拟网卡。',
    wbFile: '选择程序',
    wbFolder: '选择目录',
    wbManual: '手动规则',
    wbFilter: '仅看已选',
    wbName: '显示名称',
    wbMode: '匹配粒度',
    wbPattern: '匹配内容 / 路径',
    wbCancel: '取消',
    wbSave: '保存',
    clShowMore: '更多版本',
    clShowLess: '收起',
    dlTitle: '下载 HacBox',
    macTip: 'macOS 首次打开提示无法验证开发者？',
    macSteps: '确认安装包来源后，将 HacBox 拖入「应用程序」，在终端执行以下命令。',
    copyBtn: '复制',
    copiedBtn: '已复制',
    copyFailed: '请手动复制',
    ackLabel: '致谢'
  },
  en: {
    pageTitle: 'HacBox — Cross-platform proxy client',
    navProtocols: 'Protocols',
    navHighlights: 'Highlights',
    navChangelog: 'Changelog',
    navDownload: 'Download',
    accentTitle: 'Accent color',
    themeLight: 'Light',
    themeDark: 'Dark',
    themeOled: 'OLED',
    heroSub: 'A cross-platform proxy client built on sing-box',
    preview: 'HacBox desktop and Android dashboards',
    chooseDownload: 'Choose a download',
    windows: 'Download for Windows',
    android: 'Download for Android',
    mac: 'Download for macOS',
    otherPlatforms: 'Other platforms',
    proxy: 'Proxy',
    vpn: 'VPN tunnels',
    transport: 'Transport & security',
    legacy: 'Other options',
    wbTitle: 'App Bridge',
    wbDesc: 'Windows demo · Route selected apps or processes without a virtual network adapter.',
    wbFile: 'Pick App',
    wbFolder: 'Pick Folder',
    wbManual: 'Manual Rule',
    wbFilter: 'Selected Only',
    wbName: 'Display Name',
    wbMode: 'Match Scope',
    wbPattern: 'Pattern / Path',
    wbCancel: 'Cancel',
    wbSave: 'Save',
    clShowMore: 'More versions',
    clShowLess: 'Show less',
    dlTitle: 'Download HacBox',
    macTip: 'Can’t verify the developer on macOS?',
    macSteps: 'Check the download source, drag HacBox into Applications and run this command in Terminal.',
    copyBtn: 'Copy',
    copiedBtn: 'Copied',
    copyFailed: 'Copy manually',
    ackLabel: 'Credits'
  }
}

function preference(key) {
  try {
    return localStorage.getItem(key)
  } catch {
    return null
  }
}

function savePreference(key, value) {
  try {
    localStorage.setItem(key, value)
  } catch {
    // Downloads and preferences still work for this visit when storage is disabled.
  }
}

const state = {
  lang: preference('hb_site_lang') === 'en' ? 'en' : 'zh',
  theme: preference('hb_site_theme') || (window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'),
  accentIdx: Number(preference('hb_site_accent')) || 0,
  platform: detectPlatform(navigator),
  architecture: null,
  changelogExpanded: false
}

const $ = (sel) => document.querySelector(sel)
const $$ = (sel) => Array.from(document.querySelectorAll(sel))
const t = (key) => I18N[state.lang][key]

function hexToRgb(hex) {
  const n = parseInt(hex.replace('#', ''), 16)
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255]
}

function applyTheme() {
  const root = document.documentElement
  const isDark = state.theme !== 'light'
  const idx = Math.max(0, Math.min(PALETTES.length - 1, state.accentIdx))
  const pal = PALETTES[idx]
  const primary = isDark ? pal.primaryDark : pal.primaryLight
  const [r, g, b] = hexToRgb(primary)
  const lum = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255

  root.dataset.theme = state.theme
  root.style.setProperty('--hb-primary', primary)
  root.style.setProperty('--hb-primary-rgb', `${r}, ${g}, ${b}`)
  root.style.setProperty('--hb-on-primary', lum > 0.56 ? '#141416' : '#FFFFFF')

  const themeLabels = { light: t('themeLight'), dark: t('themeDark'), oled: t('themeOled') }
  $('#themeLabel').textContent = themeLabels[state.theme]
  savePreference('hb_site_theme', state.theme)
  savePreference('hb_site_accent', String(idx))
  renderSwatches()
}

function renderSwatches() {
  const isDark = state.theme !== 'light'
  const grid = $('#swatchGrid')
  grid.innerHTML = ''
  PALETTES.forEach((p, idx) => {
    const btn = document.createElement('button')
    btn.type = 'button'
    btn.className = `swatch-btn${idx === state.accentIdx ? ' active' : ''}`
    btn.title = state.lang === 'zh' ? p.labelZh : p.name
    btn.setAttribute('aria-label', btn.title)
    btn.setAttribute('aria-pressed', String(idx === state.accentIdx))
    const dot = document.createElement('span')
    dot.className = 'swatch-circle'
    dot.style.background = isDark ? p.primaryDark : p.primaryLight
    btn.appendChild(dot)
    btn.addEventListener('click', () => {
      state.accentIdx = idx
      applyTheme()
      closePalette()
    })
    grid.appendChild(btn)
  })
}

function applyI18n() {
  document.documentElement.lang = state.lang === 'zh' ? 'zh-CN' : 'en'
  document.title = t('pageTitle')
  $('#langToggle').textContent = state.lang === 'zh' ? 'EN' : '中文'
  $('#accentTrigger').title = t('accentTitle')
  $('#accentTrigger').setAttribute('aria-label', t('accentTitle'))
  $('.hero-preview img').alt = t('preview')
  savePreference('hb_site_lang', state.lang)

  $$('[data-i18n]').forEach((el) => {
    el.textContent = t(el.dataset.i18n)
  })

  applyTheme()
  renderDownload()
  renderProtocols()
  renderWinBridge(state.lang)
  renderChangelog()
}

function renderDownload() {
  const button = $('#heroDownload')
  const suffix = installerFor(state.platform, state.architecture)
  const link = suffix && $(`#download [data-package="${suffix}"]`)
  const chooseMac = state.platform === 'mac' && !link

  button.hidden = chooseMac
  button.href = link ? link.href : '#download'
  button.title = link ? link.href.split('/').pop() : ''
  $('#heroDownloadLabel').textContent = t(state.platform || 'chooseDownload')
  $('#otherDownloads').hidden = !state.platform

  $('#macChoices').hidden = !chooseMac
  if (chooseMac) {
    for (const choice of $$('#macChoices a')) {
      choice.href = $(`#download [data-package="${choice.dataset.installer}"]`).href
    }
  }
}

// Show the names first. Detailed transport options stay inside their own group.
const protocolIcons = {
  proxy: 'M2 12h20M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20M12 2c-6 6-6 14 0 20 6-6 6-14 0-20Z',
  vpn: 'm12 2 8 3v6c0 5-4 9-8 11-4-2-8-6-8-11V5l8-3Zm-4 9 3 3 5-5',
  transport: 'M3 7h18l-5-5m5 15H3l5 5',
  legacy: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 17.5h7m-3.5-3.5v7'
}

function renderProtocols() {
  const grid = $('#protocolGrid')
  const open = $$('#protocolGrid details[open]').map((row) => row.dataset.group)
  grid.replaceChildren()
  for (const [group, path] of Object.entries(protocolIcons)) {
    const items = PROTOCOLS.filter((item) => item.cat === group)
    const name = (item) => state.lang === 'en' && item.nameEn ? item.nameEn : item.name
    const row = document.createElement('details')
    row.dataset.group = group
    row.open = open.includes(group)
    row.innerHTML = `
      <summary>
        <span class="group-title">
          <svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="${path}" /></svg>
          ${t(group)}
        </span>
        <span class="protocol-names">${items.map((p) => `<span>${name(p)}</span>`).join('')}</span>
      </summary>
      <dl>${items.map((p) => `<dt>${name(p)}</dt><dd>${p[state.lang]}</dd>`).join('')}</dl>
    `
    grid.appendChild(row)
  }
}

function renderChangelog() {
  const list = $('#changelogList')
  const open = $$('#changelogList details[open]').map((row) => row.dataset.version)
  const visible = state.changelogExpanded ? RELEASES : RELEASES.slice(0, 4)
  list.replaceChildren()

  for (const release of visible) {
    const row = document.createElement('details')
    const notes = state.lang === 'zh' ? release.notesZh : release.notesEn
    const title = state.lang === 'zh' ? release.titleZh : release.titleEn
    row.dataset.version = release.version
    row.open = open.includes(release.version)
    row.innerHTML = `
      <summary>
        <span class="hb-mono">${release.version}</span>
        <span>${title}</span>
      </summary>
      <ul>${notes.map((note) => `<li>${note.replace(/\x60([^\x60]+)\x60/g, '<code>$1</code>')}</li>`).join('')}</ul>
    `
    list.appendChild(row)
  }

  const toggle = $('#changelogToggleBtn')
  toggle.textContent = state.changelogExpanded ? t('clShowLess') : t('clShowMore')
  toggle.setAttribute('aria-expanded', String(state.changelogExpanded))
}

function renderAcknowledgements() {
  const wrap = $('#ackWrap')
  wrap.innerHTML = ''
  ACKNOWLEDGEMENTS.forEach((a) => {
    const link = document.createElement('a')
    link.href = a.url
    link.target = '_blank'
    link.rel = 'noopener'
    link.textContent = a.name
    wrap.appendChild(link)
  })
}

function closePalette() {
  $('#accentPopover').classList.remove('open')
  $('#accentTrigger').setAttribute('aria-expanded', 'false')
}

async function initDownloads() {
  // A click during the first release check should use the same result as later clicks.
  let pendingLink = null
  function waitForPackages(event) {
    if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
    const link = event.target.closest('#heroDownload, [data-installer], [data-package]')
    if (!link || link.hash === '#download') return

    event.preventDefault()
    pendingLink?.removeAttribute('aria-busy')
    pendingLink = link
    link.setAttribute('aria-busy', 'true')
  }

  document.addEventListener('click', waitForPackages)
  try {
    await refreshPackages($$('[data-package]'))
    renderDownload()
  } finally {
    document.removeEventListener('click', waitForPackages)
    pendingLink?.removeAttribute('aria-busy')
  }
  if (pendingLink) window.location.assign(pendingLink.href)
}

function initEvents() {
  $('#accentTrigger').addEventListener('click', () => {
    const open = $('#accentPopover').classList.toggle('open')
    $('#accentTrigger').setAttribute('aria-expanded', String(open))
  })
  document.addEventListener('click', (event) => {
    if (!event.target.closest('.accent-wrap')) closePalette()
  })
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && $('#accentPopover').classList.contains('open')) {
      closePalette()
      $('#accentTrigger').focus()
    }
  })

  $('#themeToggle').addEventListener('click', () => {
    const order = ['light', 'dark', 'oled']
    state.theme = order[(order.indexOf(state.theme) + 1) % order.length]
    applyTheme()
  })

  $('#langToggle').addEventListener('click', () => {
    state.lang = state.lang === 'zh' ? 'en' : 'zh'
    applyI18n()
  })

  $('#changelogToggleBtn').addEventListener('click', () => {
    state.changelogExpanded = !state.changelogExpanded
    renderChangelog()
  })

  $('#copyMacCmd').addEventListener('click', async () => {
    const button = $('#copyMacCmd')
    try {
      await navigator.clipboard.writeText($('.mac-command code').textContent)
      button.textContent = t('copiedBtn')
    } catch {
      button.textContent = t('copyFailed')
    }
    window.setTimeout(() => {
      button.textContent = t('copyBtn')
    }, 1500)
  })
}

const renderWinBridge = initWinBridge()
renderAcknowledgements()
initEvents()
applyI18n()

initDownloads()
if (state.platform === 'mac') {
  macArchitecture(navigator).then((architecture) => {
    state.architecture = architecture
    renderDownload()
  })
}
