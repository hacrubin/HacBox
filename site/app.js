import { ACKNOWLEDGEMENTS, MEMORY_BENCHMARKS, PALETTES, PROTOCOLS, RELEASES } from './data.js'
import { initWinBridge } from './bridge.js'
import { initShowcaseAndGuide } from './showcase-guide.js'
import { detectPlatform, installerFor, refreshPackages } from './downloads.js'

const I18N = {
  zh: {
    pageTitle: 'HacBox — 跨平台代理客户端',
    navGallery: '界面实拍',
    navProtocols: '协议支持',
    navHighlights: '透明代理',
    navMemory: '内存占用',
    navAndroidFeatures: '原生特性',
    navGuide: '使用文档',
    navChangelog: '更新日志',
    navDownload: '下载',
    platformDesktop: '桌面端',
    platformAndroid: 'Android',
    accentTitle: '强调色',
    themeLight: '浅色',
    themeDark: '深色',
    themeOled: 'OLED',
    heroSubDesktop: '纯 Rust 原生界面，基于 <span class="nowrap">sing-box</span> 的跨平台代理客户端',
    heroSubAndroid: 'Android 原生界面，基于 <span class="nowrap">sing-box</span> 的跨平台代理客户端',
    galleryTitle: '界面实拍',
    androidFeatTitle: 'Android 原生特性',
    androidDocsLink: '查看 Android 使用文档 →',
    preview: 'HacBox 地标全景仪表盘实拍',
    chooseDownload: '选择下载版本',
    windows: '下载 Windows 版',
    linux: '下载 Linux 版',
    android: '下载 Android 版',
    otherPlatforms: '其他平台',
    proxy: '代理协议',
    vpn: 'VPN 隧道',
    transport: '传输与安全',
    legacy: '其他方式',
    wbTitle: '透明代理',
    wbDesc: 'Windows 透明代理交互演示，按应用或进程代理且无需虚拟网卡。',
    wbFile: '选择程序',
    wbFolder: '选择目录',
    wbManual: '手动规则',
    wbFilter: '仅看已选',
    wbName: '显示名称',
    wbMode: '匹配粒度',
    wbPattern: '匹配内容 / 路径',
    wbCancel: '取消',
    wbSave: '保存',
    memTitle: '内存占用',
    memSub: 'Windows 同窗口尺寸、真实逛完代理 / 订阅 / 规则 / 设置页实测，越低越轻快',
    memTabWindow: '前台交互',
    memTabBg: '后台常驻',
    memUnit: '单位：MB（专用工作集，越低越好 ↓）',
    memLegendTypical: '交互后常驻',
    memLegendPeak: '交互峰值',
    memLegendCore: '纯内核轻量',
    memLegendTray: '关窗托盘（释放 GPU）',
    memLegendOther: '其他客户端',
    memPeakPrefix: '峰值',
    memMethodSummary: '测试口径与环境说明',
    memMethodItems: [
      '<strong>统一配置与窗口</strong>：所有客户端使用官方便携版、固定相同逻辑窗口尺寸，加载同一份 50 节点与 4 策略组标准 Clash 配置，关闭系统代理与 TUN，并确认核心已实际加载全部节点。',
      '<strong>真实交互路径</strong>：并非仅停留在初始首页，而是依次真实点击并滚动浏览代理节点（50 节点）、订阅配置、规则 / 工具与设置等复杂页面，最后切回主页静置 22 秒以上。',
      '<strong>高频整树统计</strong>：通过 Windows 原生 <code>PROCESS_MEMORY_COUNTERS_EX2</code> 按 250ms 间隔递归采样完整进程树专用工作集（Private Working Set，与任务管理器一致），包含主进程、所有 WebView2 / Electron 子进程、代理核心及临时辅助子进程。',
      '<strong>客观说明</strong>：实色柱体为交互完静置后的常驻中位数，上方斜纹段为全程最高交互峰值；FlClash v0.9.7 在 200% 高分屏与默认动效下峰值较高，不同显卡或缩放比下可能更低；Clash Nyanpasu 关窗时默认销毁 WebView2 前端，再次开窗需重新加载页面。'
    ],
    clShowMore: '更多版本',
    clShowLess: '收起',
    dlTitle: '下载 HacBox',
    comingSoon: '暂未发布',
    linuxTip: 'Linux 使用 AppImage 或 DEB 安装提示',
    linuxSteps: 'AppImage 下载后赋予可执行权限即可直接运行；Debian / Ubuntu 用户也可直接安装 .deb 包。',
    copyBtn: '复制',
    copiedBtn: '已复制',
    copyFailed: '请手动复制',
    ackLabel: '致谢'
  },
  en: {
    pageTitle: 'HacBox — Cross-platform proxy client',
    navGallery: 'Gallery',
    navProtocols: 'Protocols',
    navHighlights: 'App Bridge',
    navMemory: 'Memory',
    navAndroidFeatures: 'Android',
    navGuide: 'Docs',
    navChangelog: 'Changelog',
    navDownload: 'Download',
    platformDesktop: 'Desktop',
    platformAndroid: 'Android',
    accentTitle: 'Accent color',
    themeLight: 'Light',
    themeDark: 'Dark',
    themeOled: 'OLED',
    heroSubDesktop: 'Native Rust UI, cross-platform proxy client powered by <span class="nowrap">sing-box</span>',
    heroSubAndroid: 'Native Android UI, cross-platform proxy client powered by <span class="nowrap">sing-box</span>',
    galleryTitle: 'Interface Gallery',
    androidFeatTitle: 'Built Natively for Android',
    androidDocsLink: 'Read Android docs →',
    preview: 'HacBox Landmark dashboard real screenshot',
    chooseDownload: 'Choose a download',
    windows: 'Download for Windows',
    linux: 'Download for Linux',
    android: 'Download for Android',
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
    memTitle: 'Memory Footprint',
    memSub: 'Windows real interactive walkthrough across Proxies, Profiles, Rules & Settings — lower is lighter',
    memTabWindow: 'Interactive',
    memTabBg: 'Background',
    memUnit: 'MB · Private Working Set (lower is better ↓)',
    memLegendTypical: 'Post-Use Settled',
    memLegendPeak: 'Interactive Peak',
    memLegendCore: 'Core-Only',
    memLegendTray: 'Tray (GPU Released)',
    memLegendOther: 'Other Clients',
    memPeakPrefix: 'Peak',
    memMethodSummary: 'Benchmark environment & methodology',
    memMethodItems: [
      '<strong>Identical Workload & Window</strong>: Official portable builds normalized to the same logical window size on Windows 11 x64 (200% HiDPI, integrated GPU), loading the exact same 50-node, 4-policy-group Clash profile with System Proxy and TUN off.',
      '<strong>Real Interactive Walkthrough</strong>: Rather than idling on the landing screen, each client was navigated and scrolled through Proxies (50 nodes), Profiles, Rules/Tools, and Settings pages before resting 22 s+ back on the home view.',
      '<strong>250 ms Full Process-Tree Sampling</strong>: Measured via native Win32 <code>PROCESS_MEMORY_COUNTERS_EX2</code> Private Working Set (matching Task Manager), summing the main UI, all WebView2 / Electron child processes, proxy core, and any transient helper subprocesses.',
      '<strong>Fair Notes</strong>: Solid bars show post-interaction settled medians; hatched caps show the highest observed interactive peak. FlClash v0.9.7 peaks higher under 200% HiDPI shader effects and may vary on other GPUs; Clash Nyanpasu destroys WebView2 on close, cold-reloading on reopen.'
    ],
    clShowMore: 'More versions',
    clShowLess: 'Show less',
    dlTitle: 'Download HacBox',
    comingSoon: 'Coming soon',
    linuxTip: 'Installing on Linux (AppImage / DEB)',
    linuxSteps: 'Mark the AppImage as executable to run directly, or install the .deb package on Debian / Ubuntu.',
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

const detectedPlatform = detectPlatform(navigator)
const state = {
  lang: preference('hb_site_lang') === 'en' ? 'en' : 'zh',
  theme: preference('hb_site_theme') || (window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'),
  accentIdx: Number(preference('hb_site_accent')) || 0,
  platform: detectedPlatform,
  viewPlatform: detectedPlatform === 'android' ? 'android' : 'desktop',
  memoryTab: 'window',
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
  const suffix = isDark ? 'dark' : 'light'
  const heroImg = $('#heroPreviewImg')
  if (heroImg) heroImg.src = `./shots/landmark-${suffix}.webp`
  const phL = $('#heroPhoneLeft')
  const phC = $('#heroPhoneCenter')
  const phR = $('#heroPhoneRight')
  if (phL) phL.src = `./shots/android-policy-${suffix}.webp`
  if (phC) phC.src = `./shots/android-landmark-${suffix}.webp`
  if (phR) phR.src = `./shots/android-traffic-${suffix}.webp`
  savePreference('hb_site_theme', state.theme)
  savePreference('hb_site_accent', String(idx))
  renderSwatches()
  renderShowcaseGuide(state.lang, state.theme, state.viewPlatform)
}

function applyPlatformView() {
  const isAndroid = state.viewPlatform === 'android'
  $$('#platformSwitch button').forEach((btn) => {
    btn.setAttribute('aria-pressed', String(btn.dataset.viewPlatform === state.viewPlatform))
  })
  const heroSub = $('#heroSub')
  if (heroSub) {
    heroSub.innerHTML = isAndroid ? t('heroSubAndroid') : t('heroSubDesktop')
  }
  const desktopPreview = $('#heroDesktopPreview')
  const androidPreview = $('#heroAndroidPreview')
  if (desktopPreview) desktopPreview.hidden = isAndroid
  if (androidPreview) androidPreview.hidden = !isAndroid
  $$('[data-platform-only]').forEach((el) => {
    el.hidden = el.dataset.platformOnly !== state.viewPlatform
  })
  renderDownload()
  renderShowcaseGuide(state.lang, state.theme, state.viewPlatform)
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
  applyPlatformView()
  renderProtocols()
  renderWinBridge(state.lang)
  renderMemory()
  renderChangelog()
}

function isDirectReleaseLink(link) {
  const href = link?.getAttribute('href') || ''
  return /\/releases\/download\//.test(href)
}

function isAvailableReleaseLink(link) {
  const href = link?.getAttribute('href') || ''
  return /\/releases\/(?:download\/|latest(?:$|[?#]))/.test(href)
}

function renderDownload() {
  const rows = $$('#download .download-row')
  for (const row of rows) {
    const links = Array.from(row.querySelectorAll('[data-package]'))
    let rowAvailable = 0
    for (const link of links) {
      const ok = isAvailableReleaseLink(link)
      link.classList.toggle('is-unavailable', !ok)
      if (ok) {
        link.removeAttribute('aria-disabled')
        link.removeAttribute('tabindex')
        rowAvailable++
      } else {
        link.setAttribute('aria-disabled', 'true')
        link.setAttribute('tabindex', '-1')
        link.removeAttribute('href')
      }
    }
    row.classList.toggle('is-row-unavailable', rowAvailable === 0)
    const note = row.querySelector('.dl-row-note')
    if (note) note.hidden = rowAvailable > 0
  }

  const linuxTip = $('#linuxPlatformTip')
  if (linuxTip) {
    const linuxRow = $('[data-dl-row="linux"]')
    linuxTip.hidden = Boolean(linuxRow?.classList.contains('is-row-unavailable'))
  }

  const button = $('#heroDownload')
  const targetPlatform = state.viewPlatform === 'android'
    ? 'android'
    : (state.platform === 'windows' || state.platform === 'linux' ? state.platform : null)
  const suffix = installerFor(targetPlatform)
  const preferredLink = suffix && $(`#download [data-package="${suffix}"]`)
  const fallbackLink = targetPlatform && Array.from($$(`#download [data-dl-row="${targetPlatform}"] [data-package]`))
    .find((el) => isAvailableReleaseLink(el))
  const link = (preferredLink && isAvailableReleaseLink(preferredLink)) ? preferredLink : fallbackLink
  const hasAvailableDownload = Boolean(link && isAvailableReleaseLink(link))
  const hasDirectDownload = Boolean(link && isDirectReleaseLink(link))

  button.hidden = false
  button.href = hasAvailableDownload ? link.href : '#download'
  button.title = hasDirectDownload ? link.href.split('/').pop() : ''
  $('#heroDownloadLabel').textContent = t(hasAvailableDownload ? targetPlatform : 'chooseDownload')
  $('#otherDownloads').hidden = !hasAvailableDownload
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

function renderBenchIcon(icon, label) {
  if (icon === 'hacbox') {
    return `<svg class="mem-app-icon" viewBox="0 0 72 72" aria-hidden="true"><use href="#bench-hacbox-icon" /></svg>`
  }
  return `<img class="mem-app-icon" src="${icon}" width="36" height="36" alt="${label}" loading="lazy" decoding="async" />`
}

function renderMemory() {
  const dataset = MEMORY_BENCHMARKS[state.memoryTab] || MEMORY_BENCHMARKS.window
  const isEn = state.lang === 'en'
  const chart = $('#memoryChart')
  const legend = $('#memoryLegend')
  const detailBar = $('#memoryDetail')
  if (!chart) return

  $$('#memoryTabs button').forEach((btn) => {
    btn.setAttribute('aria-pressed', String(btn.dataset.memtab === state.memoryTab))
  })

  if (dataset.hasPeak) {
    legend.innerHTML = `
      <span class="mem-legend-item"><i class="swatch-solid"></i>${t('memLegendTypical')}</span>
      <span class="mem-legend-item"><i class="swatch-peak"></i>${t('memLegendPeak')}</span>
    `
  } else {
    legend.innerHTML = `
      <span class="mem-legend-item"><i class="swatch-solid"></i>${t('memLegendCore')}</span>
      <span class="mem-legend-item"><i class="swatch-soft"></i>${t('memLegendTray')}</span>
      <span class="mem-legend-item"><i class="swatch-neutral"></i>${t('memLegendOther')}</span>
    `
  }

  const defaultSummary = isEn ? dataset.summaryEn : dataset.summaryZh
  detailBar.textContent = defaultSummary

  const ticksHtml = dataset.ticks.map((tick) => {
    const bottomPct = (tick / dataset.yMax) * 100
    return `
      <div class="mem-gridline${tick === 0 ? ' is-base' : ''}" style="bottom:${bottomPct}%">
        <span class="hb-mono">${tick}</span>
      </div>
    `
  }).join('')

  const colsHtml = dataset.rows.map((row) => {
    const name = isEn ? row.nameEn : row.nameZh
    const tag = isEn ? row.tagEn : row.tagZh
    const tip = isEn ? row.detailEn : row.detailZh
    const typicalPct = Math.max(3.5, Math.round((row.mb / dataset.yMax) * 1000) / 10)
    const peakVal = row.peakMb || row.mb
    const peakPct = Math.max(typicalPct, Math.round((peakVal / dataset.yMax) * 1000) / 10)
    const showPeak = dataset.hasPeak && row.peakMb && row.peakMb > row.mb
    const baseFillInPeak = Math.min(100, Math.round((typicalPct / peakPct) * 1000) / 10)
    const valStr = row.mb.toFixed(1)
    const peakStr = showPeak ? `${t('memPeakPrefix')} ${row.peakMb.toFixed(1)}` : ''
    const mobileLabel = row.icon === 'hacbox' ? `${name} ${tag}` : name

    return `
      <button type="button" class="mem-col tone-${row.tone}" data-tip="${tip.replace(/"/g, '&quot;')}">
        <div class="mem-col-plot">
          <div class="mem-pillar-wrap" style="--peak:${peakPct}%; --typical:${typicalPct}%">
            <div class="mem-readout" data-mobile-label="${mobileLabel}">
              <span class="mem-num hb-mono">${valStr}</span>
              ${peakStr ? `<span class="mem-peak-tag hb-mono">${peakStr}</span>` : ''}
            </div>
            <div class="mem-pillar">
              ${showPeak ? `<span class="mem-pillar-peak"></span>` : ''}
              <span class="mem-pillar-base" style="height:${showPeak ? baseFillInPeak : 100}%"></span>
            </div>
          </div>
        </div>
        <div class="mem-col-meta">
          <span class="mem-icon-frame">${renderBenchIcon(row.icon, name)}</span>
          <span class="mem-col-title">${name}</span>
          <span class="mem-col-sub">${tag}</span>
        </div>
      </button>
    `
  }).join('')

  chart.innerHTML = `
    <div class="mem-canvas">
      <div class="mem-grid" aria-hidden="true">${ticksHtml}</div>
      <div class="mem-cols">${colsHtml}</div>
    </div>
  `

  const colsWrap = chart.querySelector('.mem-cols')
  const cols = Array.from(chart.querySelectorAll('.mem-col'))
  let pinned = null

  const showCol = (col) => {
    colsWrap.classList.toggle('has-focus', Boolean(col))
    cols.forEach((c) => c.classList.toggle('is-active', c === col))
    detailBar.textContent = col ? col.dataset.tip : defaultSummary
  }

  cols.forEach((col) => {
    col.addEventListener('mouseenter', () => {
      if (!pinned) showCol(col)
    })
    col.addEventListener('focus', () => showCol(col))
    col.addEventListener('blur', () => {
      if (!pinned) showCol(null)
    })
    col.addEventListener('click', () => {
      pinned = pinned === col ? null : col
      showCol(pinned)
    })
  })
  colsWrap.addEventListener('mouseleave', () => {
    if (!pinned) showCol(null)
  })

  const methodList = $('#memoryMethodList')
  methodList.innerHTML = t('memMethodItems').map((item) => `<li>${item}</li>`).join('')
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
    const link = event.target.closest('#heroDownload, [data-package]')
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

  $$('#platformSwitch button').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (state.viewPlatform === btn.dataset.viewPlatform) return
      state.viewPlatform = btn.dataset.viewPlatform
      applyPlatformView()
    })
  })

  $$('#memoryTabs button').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (state.memoryTab === btn.dataset.memtab) return
      state.memoryTab = btn.dataset.memtab
      renderMemory()
    })
  })

  $('#copyLinuxCmd').addEventListener('click', async () => {
    const button = $('#copyLinuxCmd')
    try {
      await navigator.clipboard.writeText($('.platform-command code').textContent)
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
const renderShowcaseGuide = initShowcaseAndGuide((nextPlat) => {
  if (state.viewPlatform === nextPlat) return
  state.viewPlatform = nextPlat
  applyPlatformView()
})
renderAcknowledgements()
initEvents()
applyI18n()

initDownloads()
