import { ANDROID_FEATURES, GALLERY_DATA } from './guide-data.js'

export function initShowcaseAndGuide(onSwitchPlatform) {
  const uiState = {
    lang: 'zh',
    theme: 'light',
    platform: 'desktop',
    groupByPlatform: { desktop: 'styles', android: 'styles' },
    itemByKey: {
      'desktop:styles': 'landmark',
      'desktop:pages': 'policy',
      'android:styles': 'landmark',
      'android:pages': 'policy'
    }
  }

  function renderGallery() {
    const isEn = uiState.lang === 'en'
    const isDark = uiState.theme !== 'light'
    const groupTabsEl = document.querySelector('#galleryGroupTabs')
    const stageEl = document.querySelector('#galleryStage')
    if (!groupTabsEl || !stageEl) return

    const plat = uiState.platform === 'android' ? 'android' : 'desktop'
    const groups = GALLERY_DATA[plat]
    const groupId = uiState.groupByPlatform[plat] || groups[0].id
    const group = groups.find((g) => g.id === groupId) || groups[0]
    const itemKey = `${plat}:${group.id}`
    const activeId = uiState.itemByKey[itemKey] || group.items[0].id
    const activeIdx = Math.max(0, group.items.findIndex((it) => it.id === activeId))
    const active = group.items[activeIdx] || group.items[0]

    groupTabsEl.innerHTML = groups.map((g) => `
      <button type="button" data-group="${g.id}" aria-pressed="${g.id === group.id}">
        ${isEn ? g.labelEn : g.labelZh}
      </button>
    `).join('')

    groupTabsEl.querySelectorAll('button').forEach((btn) => {
      btn.addEventListener('click', () => {
        if (uiState.groupByPlatform[plat] === btn.dataset.group) return
        uiState.groupByPlatform[plat] = btn.dataset.group
        renderGallery()
      })
    })

    const pillsHtml = group.items.map((it) => `
      <button type="button" class="gallery-tab" data-shot="${it.id}" aria-pressed="${it.id === active.id}">
        ${isEn ? it.nameEn : it.nameZh}
      </button>
    `).join('')

    const otherPlat = plat === 'android' ? 'desktop' : 'android'
    const switchLabel = plat === 'android'
      ? (isEn ? 'Switch to Desktop →' : '切换桌面端实拍 →')
      : (isEn ? 'Switch to Android →' : '切换 Android 实拍 →')

    const srcOf = (it) => (isDark ? it.dark : it.light)
    const altOf = (it) => (isEn ? it.altEn : it.altZh)
    const caption = isEn ? active.captionEn : active.captionZh
    const docLinkText = isEn ? 'Read guide →' : '查看使用文档 →'

    let visualHtml = ''
    if (plat === 'android') {
      const prevItem = group.items[(activeIdx - 1 + group.items.length) % group.items.length]
      const nextItem = group.items[(activeIdx + 1) % group.items.length]
      visualHtml = `
        <div class="gallery-phone-stage">
          <button type="button" class="gallery-phone is-side" data-shot="${prevItem.id}" aria-label="${isEn ? prevItem.nameEn : prevItem.nameZh}">
            <img src="${srcOf(prevItem)}" width="${prevItem.w}" height="${prevItem.h}" alt="${altOf(prevItem)}" />
          </button>
          <div class="gallery-phone is-center">
            <img src="${srcOf(active)}" width="${active.w}" height="${active.h}" alt="${altOf(active)}" />
          </div>
          <button type="button" class="gallery-phone is-side" data-shot="${nextItem.id}" aria-label="${isEn ? nextItem.nameEn : nextItem.nameZh}">
            <img src="${srcOf(nextItem)}" width="${nextItem.w}" height="${nextItem.h}" alt="${altOf(nextItem)}" />
          </button>
        </div>
      `
    } else {
      visualHtml = `
        <div class="gallery-frame">
          <img src="${srcOf(active)}" width="${active.w}" height="${active.h}" alt="${altOf(active)}" decoding="async" />
        </div>
      `
    }

    stageEl.innerHTML = `
      <div class="gallery-wrap${plat === 'android' ? ' is-android' : ''}">
        <div class="gallery-tabbar">
          <div class="gallery-tabs" role="group" aria-label="${isEn ? group.labelEn : group.labelZh}">
            ${pillsHtml}
          </div>
          <button type="button" class="gallery-plat-link" data-switch-plat="${otherPlat}">${switchLabel}</button>
        </div>
        <figure class="gallery-figure">
          ${visualHtml}
          <figcaption class="gallery-foot">
            <span>${caption}</span>
            <a href="${active.doc}" class="gallery-doc-link">${docLinkText}</a>
          </figcaption>
        </figure>
      </div>
    `

    stageEl.querySelector('[data-switch-plat]')?.addEventListener('click', (e) => {
      const nextPlat = e.currentTarget.dataset.switchPlat
      if (onSwitchPlatform) {
        onSwitchPlatform(nextPlat)
      } else {
        uiState.platform = nextPlat
        renderGallery()
      }
    })

    stageEl.querySelectorAll('[data-shot]').forEach((el) => {
      el.addEventListener('click', () => {
        if (uiState.itemByKey[itemKey] === el.dataset.shot) return
        uiState.itemByKey[itemKey] = el.dataset.shot
        renderGallery()
      })
    })
  }

  function renderAndroidFeatures() {
    const list = document.querySelector('#androidFeatureList')
    if (!list) return
    const isEn = uiState.lang === 'en'
    const openIds = Array.from(list.querySelectorAll('details[open]')).map((d) => d.dataset.feat)
    list.replaceChildren()
    for (const feat of ANDROID_FEATURES) {
      const row = document.createElement('details')
      row.dataset.feat = feat.id
      row.open = openIds.length ? openIds.includes(feat.id) : feat.id === ANDROID_FEATURES[0].id
      row.innerHTML = `
        <summary>
          <span class="android-feat-tag">${isEn ? feat.tagEn : feat.tagZh}</span>
          <span class="android-feat-title">${isEn ? feat.titleEn : feat.titleZh}</span>
        </summary>
        <div class="android-feat-body">
          <p>${isEn ? feat.descEn : feat.descZh}</p>
          <a href="${feat.doc}" class="gallery-doc-link">${isEn ? 'Read docs →' : '查看对应图文文档 →'}</a>
        </div>
      `
      list.appendChild(row)
    }
  }

  return function renderAll(lang, theme, platform) {
    uiState.lang = lang === 'en' ? 'en' : 'zh'
    if (theme) uiState.theme = theme
    if (platform) uiState.platform = platform
    renderGallery()
    renderAndroidFeatures()
  }
}
