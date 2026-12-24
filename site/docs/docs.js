import { PALETTES } from '../data.js'
import { DOC_GROUPS, DOC_PAGES } from './docs-content.js'

const I18N = {
  zh: {
    pageTitle: 'HacBox 使用文档',
    docsWord: '使用文档',
    backHome: '返回官网',
    accentTitle: '强调色',
    themeLight: '浅色',
    themeDark: '深色',
    themeOled: 'OLED',
    searchPlaceholder: '搜索文档内容...',
    noMatch: '没有找到匹配的文档章节',
    onThisPage: '本页目录',
    backTop: '回到顶部 ↑',
    prev: '上一篇',
    next: '下一篇',
    copy: '复制',
    copied: '已复制',
    copyFailed: '手动复制',
    desktop: '桌面端',
    android: 'Android'
  },
  en: {
    pageTitle: 'HacBox Documentation',
    docsWord: 'Docs',
    backHome: 'Home',
    accentTitle: 'Accent color',
    themeLight: 'Light',
    themeDark: 'Dark',
    themeOled: 'OLED',
    searchPlaceholder: 'Search docs...',
    noMatch: 'No matching sections',
    onThisPage: 'On this page',
    backTop: 'Back to top ↑',
    prev: 'Previous',
    next: 'Next',
    copy: 'Copy',
    copied: 'Copied',
    copyFailed: 'Copy manually',
    desktop: 'Desktop',
    android: 'Android'
  }
}

const GROUP_ICONS = {
  start: 'M13 2 3 14h9l-1 8 10-12h-9l1-8Z',
  core: 'M4 6h16M4 12h10M4 18h14',
  capture: 'M12 2 20 5v6c0 5-3.5 9-8 11-4.5-2-8-6-8-11V5l8-3Z',
  connect: 'M12 3a3 3 0 1 0 0 6 3 3 0 0 0 0-6ZM5 15a3 3 0 1 0 0 6 3 3 0 0 0 0-6Zm14 0a3 3 0 1 0 0 6 3 3 0 0 0 0-6ZM9.8 8.2 6.8 15m7.4-6.8 3 6.8',
  ops: 'M12 3v18m-7-7 7 7 7-7'
}

function pref(key) {
  try { return localStorage.getItem(key) } catch { return null }
}
function savePref(key, val) {
  try { localStorage.setItem(key, val) } catch {}
}

const state = {
  lang: pref('hb_site_lang') === 'en' ? 'en' : 'zh',
  theme: pref('hb_site_theme') || (window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'),
  accentIdx: Number(pref('hb_site_accent')) || 0,
  pageId: DOC_PAGES[0].id,
  query: '',
  shotPlatform: {}
}

const $ = (sel) => document.querySelector(sel)
const $$ = (sel) => Array.from(document.querySelectorAll(sel))
const t = (key) => I18N[state.lang][key]

function hexToRgb(hex) {
  const n = parseInt(hex.replace('#', ''), 16)
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255]
}

function escHtml(str) {
  return String(str).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

function highlightCode(raw, lang) {
  const isJson = lang === 'json' || raw.trim().startsWith('{')
  const esc = escHtml(raw)
  if (isJson) {
    return esc
      .replace(/(&quot;|")([^"\n]+)(&quot;|")(\s*:)/g, '<span class="syn-key">"$2"</span>$4')
      .replace(/(:\s*)(&quot;|")([^"\n]*)(&quot;|")/g, '$1<span class="syn-str">"$3"</span>')
  }
  return esc.split('\n').map((line) => {
    if (line.trim().startsWith('#')) {
      return `<span class="syn-comment">${line}</span>`
    }
    return line
      .replace(/(\s)(--?[a-zA-Z0-9-]+)/g, '$1<span class="syn-flag">$2</span>')
      .replace(/(&lt;[^&]+&gt;)/g, '<span class="syn-str">$1</span>')
  }).join('\n')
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

  const labels = { light: t('themeLight'), dark: t('themeDark'), oled: t('themeOled') }
  $('#themeLabel').textContent = labels[state.theme]
  savePref('hb_site_theme', state.theme)
  savePref('hb_site_accent', String(idx))
  renderSwatches()
  renderArticle()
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

function shotSrc(name, fixed = false) {
  if (fixed) return `../shots/${name}.webp`
  const suffix = state.theme === 'light' ? 'light' : 'dark'
  return `../shots/${name}-${suffix}.webp`
}

function renderSidebar() {
  const nav = $('#docsNavTree')
  const isEn = state.lang === 'en'
  nav.innerHTML = DOC_GROUPS.map((group) => {
    const pages = DOC_PAGES.filter((p) => p.group === group.id)
    return `
      <div class="docs-nav-group">
        <div class="docs-nav-group-title">${isEn ? group.titleEn : group.titleZh}</div>
        <ul class="docs-nav-list">
          ${pages.map((p) => `
            <li>
              <a href="#${p.id}" class="docs-nav-link" data-doc="${p.id}" ${p.id === state.pageId ? 'aria-current="page"' : ''}>
                ${isEn ? (p.navEn || p.titleEn) : (p.navZh || p.titleZh)}
              </a>
            </li>
          `).join('')}
        </ul>
      </div>
    `
  }).join('')

  nav.querySelectorAll('.docs-nav-link').forEach((link) => {
    link.addEventListener('click', (e) => {
      e.preventDefault()
      selectPage(link.dataset.doc, true)
      closeDrawer()
    })
  })
}

function renderSearchResults() {
  const box = $('#docsSearchResults')
  const q = state.query.trim().toLowerCase()
  if (!q) {
    box.hidden = true
    box.innerHTML = ''
    return
  }
  const isEn = state.lang === 'en'
  const hits = []
  for (const page of DOC_PAGES) {
    const group = DOC_GROUPS.find((g) => g.id === page.group)
    const gTitle = group ? (isEn ? group.titleEn : group.titleZh) : ''
    const pTitle = isEn ? page.titleEn : page.titleZh
    const pLead = isEn ? page.leadEn : page.leadZh
    const matchedSec = page.sections.find((s) =>
      `${s.headingZh} ${s.headingEn} ${JSON.stringify(s.blocks)}`.toLowerCase().includes(q)
    )
    if (`${page.titleZh} ${page.titleEn} ${page.leadZh} ${page.leadEn}`.toLowerCase().includes(q) || matchedSec) {
      hits.push({
        pageId: page.id,
        secId: matchedSec ? `sec-${matchedSec.id}` : null,
        group: gTitle,
        title: pTitle,
        sub: matchedSec ? (isEn ? matchedSec.headingEn : matchedSec.headingZh) : pLead
      })
    }
  }
  box.hidden = false
  if (!hits.length) {
    box.innerHTML = `<div class="docs-search-empty">${t('noMatch')}</div>`
    return
  }
  box.innerHTML = hits.map((h) => `
    <button type="button" class="docs-search-hit" data-doc="${h.pageId}" data-sec="${h.secId || ''}">
      <span class="docs-search-hit-group">${escHtml(h.group)}</span>
      <span class="docs-search-hit-title">${escHtml(h.title)}</span>
      <span class="docs-search-hit-sub">${escHtml(h.sub)}</span>
    </button>
  `).join('')

  box.querySelectorAll('.docs-search-hit').forEach((btn) => {
    btn.addEventListener('click', () => {
      const docId = btn.dataset.doc
      const secId = btn.dataset.sec
      state.query = ''
      $('#docsSearch').value = ''
      box.hidden = true
      selectPage(docId, true)
      if (secId) {
        requestAnimationFrame(() => {
          document.getElementById(secId)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
        })
      }
    })
  })
}

function renderSingleShot(shot, cap, mobile = false, fixed = false) {
  const src = shotSrc(shot, fixed)
  return `
    <figure class="doc-shot${mobile ? ' is-mobile' : ''}${fixed ? ' is-compact-shot' : ''}">
      <div class="doc-shot-frame" data-lightbox-src="${src}" data-lightbox-cap="${escHtml(cap)}">
        <img src="${src}" alt="${escHtml(cap)}" loading="lazy" decoding="async" />
      </div>
      <figcaption>${cap}</figcaption>
    </figure>
  `
}

function renderBlock(block, isEn, blockKey) {
  if (block.type === 'p') {
    return `<p>${isEn ? block.en : block.zh}</p>`
  }
  if (block.type === 'ul' || block.type === 'ol') {
    const items = isEn ? block.itemsEn : block.itemsZh
    return `<${block.type}>${items.map((it) => `<li>${it}</li>`).join('')}</${block.type}>`
  }
  if (block.type === 'note') {
    return `
      <div class="doc-note">
        <svg class="doc-note-icon" width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="10"/><path d="M12 16v-4M12 8h.01"/></svg>
        <div>${isEn ? block.en : block.zh}</div>
      </div>
    `
  }
  if (block.type === 'code') {
    const isJson = block.lang === 'json' || block.code.trim().startsWith('{')
    const label = block.label || (isJson ? 'JSON' : 'Terminal')
    return `
      <div class="doc-code">
        <div class="doc-code-head">
          <span class="doc-code-lang">${label}</span>
          <button type="button" class="doc-copy" data-raw="${escHtml(block.code).replace(/"/g, '&quot;')}">
            <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>
            <span>${t('copy')}</span>
          </button>
        </div>
        <pre><code class="hb-mono">${highlightCode(block.code, isJson ? 'json' : 'bash')}</code></pre>
      </div>
    `
  }
  if (block.type === 'table') {
    const head = isEn ? block.headEn : block.headZh
    const rows = isEn ? block.rowsEn : block.rowsZh
    return `
      <div class="doc-table-wrap">
        <table class="doc-table">
          <thead><tr>${head.map((h) => `<th>${h}</th>`).join('')}</tr></thead>
          <tbody>${rows.map((r) => `<tr>${r.map((c) => `<td>${c}</td>`).join('')}</tr>`).join('')}</tbody>
        </table>
      </div>
    `
  }
  if (block.type === 'shot') {
    return renderSingleShot(block.shot, isEn ? block.captionEn : block.captionZh, Boolean(block.mobile), Boolean(block.fixed))
  }
  if (block.type === 'shot-pair') {
    const chosen = state.shotPlatform[blockKey] || 'desktop'
    const item = chosen === 'android' ? block.android : block.desktop
    return `
      <div class="doc-platform-block">
        <div class="doc-platform-tabs" role="group">
          <button type="button" data-pb="${blockKey}" data-plat="desktop" aria-pressed="${chosen === 'desktop'}">${t('desktop')}</button>
          <button type="button" data-pb="${blockKey}" data-plat="android" aria-pressed="${chosen === 'android'}">${t('android')}</button>
        </div>
        ${renderSingleShot(item.shot, isEn ? item.captionEn : item.captionZh, chosen === 'android')}
      </div>
    `
  }
  if (block.type === 'shot-grid') {
    const hasAndroid = Array.isArray(block.androidItems) && block.androidItems.length > 0
    const chosen = hasAndroid ? (state.shotPlatform[blockKey] || 'desktop') : 'desktop'
    const items = chosen === 'android' ? block.androidItems : block.items
    const tabs = hasAndroid ? `
      <div class="doc-platform-tabs" role="group">
        <button type="button" data-pb="${blockKey}" data-plat="desktop" aria-pressed="${chosen === 'desktop'}">${t('desktop')}</button>
        <button type="button" data-pb="${blockKey}" data-plat="android" aria-pressed="${chosen === 'android'}">${t('android')}</button>
      </div>
    ` : ''
    return `
      ${tabs}
      <div class="doc-shot-grid${chosen === 'android' ? ' is-mobile-grid' : ''}">
        ${items.map((it) => renderSingleShot(it.shot, isEn ? it.captionEn : it.captionZh, false)).join('')}
      </div>
    `
  }
  return ''
}

function renderArticle() {
  const isEn = state.lang === 'en'
  const idx = Math.max(0, DOC_PAGES.findIndex((p) => p.id === state.pageId))
  const page = DOC_PAGES[idx]
  const group = DOC_GROUPS.find((g) => g.id === page.group)
  const article = $('#docsArticle')
  const toc = $('#docsTocList')
  const pager = $('#docsPager')

  const groupTitle = group ? (isEn ? group.titleEn : group.titleZh) : ''
  const title = isEn ? page.titleEn : page.titleZh
  const lead = isEn ? page.leadEn : page.leadZh
  document.title = `${title} — ${t('pageTitle')}`

  const sectionsHtml = page.sections.map((sec, sIdx) => `
    <h2 id="sec-${sec.id}">${isEn ? sec.headingEn : sec.headingZh}</h2>
    ${sec.blocks.map((b, bIdx) => renderBlock(b, isEn, `${page.id}-${sIdx}-${bIdx}`)).join('')}
  `).join('')

  article.innerHTML = `
    <div class="docs-crumb">
      <span>${groupTitle}</span>
      <span class="docs-crumb-sep" aria-hidden="true">/</span>
      <span class="docs-crumb-cur">${title}</span>
    </div>
    <h1>${title}</h1>
    <p class="docs-lead">${lead}</p>
    ${sectionsHtml}
  `

  article.querySelectorAll('.doc-copy').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const code = btn.parentElement.parentElement.querySelector('code').textContent
      const labelEl = btn.querySelector('span')
      try {
        await navigator.clipboard.writeText(code)
        labelEl.textContent = t('copied')
      } catch {
        labelEl.textContent = t('copyFailed')
      }
      window.setTimeout(() => { labelEl.textContent = t('copy') }, 1500)
    })
  })

  article.querySelectorAll('.doc-platform-tabs button').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.shotPlatform[btn.dataset.pb] = btn.dataset.plat
      renderArticle()
    })
  })

  const lb = $('#docsLightbox')
  article.querySelectorAll('.doc-shot-frame').forEach((frame) => {
    frame.addEventListener('click', () => {
      $('#docsLightboxImg').src = frame.dataset.lightboxSrc
      $('#docsLightboxImg').alt = frame.dataset.lightboxCap
      $('#docsLightboxCap').textContent = frame.dataset.lightboxCap
      lb.showModal()
    })
  })

  toc.innerHTML = page.sections.map((sec, i) => `
    <li><a href="#sec-${sec.id}" class="${i === 0 ? 'active' : ''}">${isEn ? sec.headingEn : sec.headingZh}</a></li>
  `).join('')

  const prev = idx > 0 ? DOC_PAGES[idx - 1] : null
  const next = idx < DOC_PAGES.length - 1 ? DOC_PAGES[idx + 1] : null
  pager.innerHTML = `
    ${prev ? `<button type="button" class="docs-pager-btn prev" data-doc="${prev.id}"><span>← ${t('prev')}</span><strong>${isEn ? prev.titleEn : prev.titleZh}</strong></button>` : ''}
    ${next ? `<button type="button" class="docs-pager-btn next" data-doc="${next.id}"><span>${t('next')} →</span><strong>${isEn ? next.titleEn : next.titleZh}</strong></button>` : ''}
  `
  pager.querySelectorAll('button').forEach((btn) => {
    btn.addEventListener('click', () => selectPage(btn.dataset.doc, true))
  })
}

function selectPage(id, pushHash = false) {
  if (!DOC_PAGES.some((p) => p.id === id)) id = DOC_PAGES[0].id
  state.pageId = id
  if (pushHash && window.location.hash !== `#${id}`) {
    history.pushState(null, '', `#${id}`)
  }
  renderSidebar()
  renderArticle()
  window.scrollTo({ top: 0, behavior: 'instant' })
}

function applyI18n() {
  document.documentElement.lang = state.lang === 'zh' ? 'zh-CN' : 'en'
  $('#langToggle').textContent = state.lang === 'zh' ? 'EN' : '中文'
  $('#docsSearch').placeholder = t('searchPlaceholder')
  $('#accentTrigger').title = t('accentTitle')
  $('#accentTrigger').setAttribute('aria-label', t('accentTitle'))
  savePref('hb_site_lang', state.lang)
  $$('[data-i18n]').forEach((el) => { el.textContent = t(el.dataset.i18n) })
  applyTheme()
  renderSidebar()
}

function closePalette() {
  $('#accentPopover').classList.remove('open')
  $('#accentTrigger').setAttribute('aria-expanded', 'false')
}

function openDrawer() {
  $('#docsSidebar').classList.add('open')
  $('#docsBackdrop').hidden = false
  $('#docsMenuBtn').setAttribute('aria-expanded', 'true')
}
function closeDrawer() {
  $('#docsSidebar').classList.remove('open')
  $('#docsBackdrop').hidden = true
  $('#docsMenuBtn').setAttribute('aria-expanded', 'false')
}

function syncHash() {
  const raw = window.location.hash.replace(/^#/, '')
  if (raw.startsWith('sec-')) return
  state.pageId = DOC_PAGES.some((p) => p.id === raw) ? raw : DOC_PAGES[0].id
  renderSidebar()
  renderArticle()
}

window.addEventListener('scroll', () => {
  const headings = $$('#docsArticle h2[id]')
  if (!headings.length) return
  let activeId = headings[0].id
  for (const h of headings) {
    if (h.getBoundingClientRect().top <= 116) activeId = h.id
  }
  $$('#docsTocList a').forEach((a) => {
    a.classList.toggle('active', a.getAttribute('href') === `#${activeId}`)
  })
}, { passive: true })

$('#accentTrigger').addEventListener('click', () => {
  const open = $('#accentPopover').classList.toggle('open')
  $('#accentTrigger').setAttribute('aria-expanded', String(open))
})
document.addEventListener('click', (e) => {
  if (!e.target.closest('.accent-wrap')) closePalette()
  if (!e.target.closest('.docs-search-wrap')) $('#docsSearchResults').hidden = true
})
document.addEventListener('keydown', (e) => {
  if (e.key === '/' && document.activeElement.tagName !== 'INPUT') {
    e.preventDefault()
    $('#docsSearch').focus()
  }
  if (e.key === 'Escape') {
    closePalette()
    closeDrawer()
    $('#docsSearchResults').hidden = true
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
$('#docsSearch').addEventListener('input', (e) => {
  state.query = e.target.value
  renderSearchResults()
})
$('#docsSearch').addEventListener('focus', () => {
  if (state.query.trim()) renderSearchResults()
})
$('#docsMenuBtn').addEventListener('click', () => {
  if ($('#docsSidebar').classList.contains('open')) closeDrawer()
  else openDrawer()
})
$('#docsBackdrop').addEventListener('click', closeDrawer)
$('#docsBackTop').addEventListener('click', () => window.scrollTo({ top: 0, behavior: 'smooth' }))
$('#docsLightboxClose').addEventListener('click', () => $('#docsLightbox').close())
$('#docsLightbox').addEventListener('click', (e) => {
  if (e.target === $('#docsLightbox')) $('#docsLightbox').close()
})
window.addEventListener('hashchange', syncHash)

syncHash()
applyI18n()
