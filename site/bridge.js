import { WINBRIDGE_BUNDLES, WINBRIDGE_INSTALLED, WINBRIDGE_RUNNING } from './data.js'

const labels = {
  zh: {
    bundles: '常用应用', installed: '已安装', running: '运行中', selected: '已选',
    ai_ide: 'AI 与 IDE', dev_tools: '开发工具', chat_media: '通讯协作', browser: '浏览器', gaming: '游戏平台',
    count: (n) => `已选 ${n} 项`,
    search: '搜索名称、地址或路径…', refresh: '刷新', sync: '同步配置', synced: '已同步',
    processes: '匹配进程', installPath: '安装路径', syncedProxy: '同步代理',
    remove: '删除', tag: '应用套件', empty: '暂未选择应用', noMatch: '没有匹配的应用',
    file: '选择示例程序', folder: '选择示例目录', manual: '手动规则',
    dir_prefix: '安装目录', bundle_prefix: '.app 应用包', exact_path: '精确路径',
    process_name: '进程名', regex: '正则表达式'
  },
  en: {
    bundles: 'Common Apps', installed: 'Installed', running: 'Running', selected: 'Selected',
    ai_ide: 'AI & IDEs', dev_tools: 'Dev Tools', chat_media: 'Chat & Docs', browser: 'Browsers', gaming: 'Gaming',
    count: (n) => `${n} selected`,
    search: 'Search name, host, or path…', refresh: 'Refresh', sync: 'Sync Config', synced: 'Synced',
    processes: 'Processes', installPath: 'Install Path', syncedProxy: 'Synced Proxy',
    remove: 'Delete', tag: 'Bundle', empty: 'No apps selected', noMatch: 'No matching apps',
    file: 'Pick a sample app', folder: 'Pick a sample folder', manual: 'Manual Rule',
    dir_prefix: 'Folder', bundle_prefix: '.app Bundle', exact_path: 'Exact Path',
    process_name: 'Process Name', regex: 'Regex'
  }
}

const categories = ['ai_ide', 'dev_tools', 'chat_media', 'browser', 'gaming']
const matchModes = ['dir_prefix', 'bundle_prefix', 'exact_path', 'process_name', 'regex']
const filename = (path) => path.split('\\').pop()
const installed = WINBRIDGE_INSTALLED
const running = WINBRIDGE_RUNNING.map(({ id, pid }) => {
  const app = installed.find((item) => item.id === id)
  return { ...app, name: filename(app.path), pid }
})

// Some programs keep their executable in a subfolder of the installation.
function directory(path) {
  const app = installed.find((item) => item.path === path)
  return app?.installDir || path.slice(0, path.lastIndexOf('\\'))
}

function element(tag, className, text) {
  const el = document.createElement(tag)
  el.className = className
  if (text !== undefined) el.textContent = text
  return el
}

function icon(name, size = 16) {
  const ns = 'http://www.w3.org/2000/svg'
  const svg = document.createElementNS(ns, 'svg')
  svg.setAttribute('width', size)
  svg.setAttribute('height', size)
  svg.setAttribute('aria-hidden', 'true')
  const use = document.createElementNS(ns, 'use')
  use.setAttribute('href', `./bridge-icons.svg#${name}`)
  svg.appendChild(use)
  return svg
}

function button(className, action, label) {
  const control = element('button', className, label)
  control.type = 'button'
  control.addEventListener('click', action)
  return control
}

function cardLabel(name, hint, badge) {
  const copy = element('span', 'bridge-copy')
  const title = element('span', 'bridge-name')
  title.appendChild(element('span', '', name))
  if (badge) title.appendChild(badge)
  copy.append(title, element('span', 'bridge-hint hb-mono', hint))
  return copy
}

function bundleDetails(item, strings, isSynced) {
  const tip = element('div', 'bridge-tooltip')
  tip.id = 'wbTooltip'
  tip.setAttribute('role', 'tooltip')
  const heading = element('div', 'bridge-tooltip-title', item.name)
  if (item.installPath) {
    const badge = element('span', 'bridge-tooltip-badge', strings.installed)
    badge.prepend(element('span', 'bridge-dot'))
    heading.appendChild(badge)
  }
  tip.appendChild(heading)

  const processes = element('div', '')
  const chips = element('div', 'bridge-tooltip-processes hb-mono')
  chips.append(...item.hints.map((hint) => element('span', '', hint)))
  processes.append(element('div', 'bridge-tooltip-label', strings.processes), chips)
  tip.appendChild(processes)

  if (item.installPath) {
    const path = element('div', '')
    path.append(
      element('div', 'bridge-tooltip-label', strings.installPath),
      element('div', 'bridge-tooltip-path hb-mono', item.installPath)
    )
    tip.appendChild(path)
  }
  if (isSynced) {
    const proxy = element('div', 'bridge-tooltip-proxy')
    proxy.append(
      element('span', 'bridge-tooltip-label', strings.syncedProxy),
      element('span', 'hb-mono', 'http://127.0.0.1:7890')
    )
    tip.appendChild(proxy)
  }
  return tip
}

function positionDetails(tip, card) {
  const rect = card.getBoundingClientRect()
  const margin = 10
  const gap = 8
  const minTop = document.querySelector('.site-header').getBoundingClientRect().bottom + margin
  const maxTop = window.innerHeight - tip.offsetHeight - margin
  const below = rect.bottom + gap
  const above = rect.top - gap - tip.offsetHeight
  const left = rect.left + (rect.width - tip.offsetWidth) / 2
  const maxLeft = window.innerWidth - tip.offsetWidth - margin

  const top = below <= maxTop ? below : Math.max(above, minTop)
  tip.style.left = Math.round(Math.max(margin, Math.min(left, maxLeft))) + 'px'
  tip.style.top = Math.round(Math.max(margin, Math.min(maxTop, top))) + 'px'
}

// State lives only in this demo. Paths, processes and sync switches are all examples.
export function initWinBridge() {
  const root = document.querySelector('#highlights')
  const content = root.querySelector('#wbContent')
  const tabs = root.querySelectorAll('[data-wbtab]')
  const filter = root.querySelector('#wbFilter')
  const search = root.querySelector('#wbSearch')
  const refresh = root.querySelector('#wbRefresh')
  const dialog = root.querySelector('#wbDialog')
  const form = root.querySelector('#wbForm')
  const selected = new Set(['antigravity', 'cursor', 'codex_claude', 'git'])
  const synced = new Set(['git'])
  const entries = new Map()
  let tab = 'bundles'
  let onlySelected = false
  let strings = labels.zh

  // One active popover for the entire grid, including while focus moves to a sync button.
  let timer
  let tip
  let trigger

  function dismissDetails() {
    clearTimeout(timer)
    trigger?.removeAttribute('aria-describedby')
    tip?.remove()
    trigger = null
    tip = null
  }

  function bindDetails(card, item) {
    let held = false

    function schedule(target, touch = false) {
      dismissDetails()
      timer = setTimeout(() => {
        held = touch
        trigger = target
        tip = bundleDetails(item, strings, synced.has(item.id))
        document.body.appendChild(tip)
        positionDetails(tip, card)
        trigger.setAttribute('aria-describedby', tip.id)
      }, touch ? 450 : 260)
    }

    card.addEventListener('pointerenter', (event) => {
      if (event.pointerType !== 'touch') schedule(card.querySelector('.bridge-toggle'))
    })
    card.addEventListener('pointerleave', (event) => {
      if (event.pointerType !== 'touch') dismissDetails()
    })
    card.addEventListener('focusin', (event) => {
      if (event.target.matches(':focus-visible')) schedule(event.target)
    })
    card.addEventListener('focusout', dismissDetails)

    // A long press inspects the card without changing the demo selection.
    card.addEventListener('pointerdown', (event) => {
      held = false
      if (event.pointerType === 'touch') schedule(event.target.closest('button') || card, true)
    })
    card.addEventListener('pointercancel', dismissDetails)
    card.addEventListener('pointerup', (event) => {
      if (event.pointerType === 'touch') clearTimeout(timer)
    })
    card.addEventListener('click', (event) => {
      if (held && event.detail > 0) {
        held = false
        event.stopPropagation()
        return
      }
      dismissDetails()
    }, true)
  }

  document.addEventListener('pointerdown', dismissDetails, true)
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape') dismissDetails()
  })
  // Scrolling a card into view can fire just after pointerenter or focusin.
  // Let the pending timer run unless the pointer or focus leaves the card.
  window.addEventListener('scroll', () => {
    if (tip) dismissDetails()
  }, true)
  window.addEventListener('resize', dismissDetails)
  window.addEventListener('blur', dismissDetails)

  function updateCounts() {
    const active = [...entries.values()].filter((entry) => entry.enabled).length
    root.querySelector('#wbSelectedCount').textContent = strings.count(selected.size + active)
    // The selected tab includes paused custom rules. The header counts active rules only.
    const counts = {
      bundles: WINBRIDGE_BUNDLES.length,
      installed: installed.length,
      running: running.length,
      selected: selected.size + entries.size
    }
    tabs.forEach((control) => {
      const key = control.dataset.wbtab
      control.textContent = `${strings[key]} (${counts[key]})`
      control.setAttribute('aria-pressed', String(tab === key))
    })
  }

  function matchingEntry(item) {
    return [...entries.values()].find((entry) =>
      entry.path === item.path || entry.pattern === item.path || (!item.pid && entry.pattern === directory(item.path))
    )
  }

  function addEntry(name, path, mode, pattern = path) {
    const id = `${mode}:${pattern.toLowerCase()}`
    entries.set(id, { id, name, path, mode, pattern, enabled: true })
  }

  function toggleItem(item) {
    if (item.hints) {
      if (selected.has(item.id)) selected.delete(item.id)
      else selected.add(item.id)
    } else {
      const existing = matchingEntry(item)
      if (existing) entries.delete(existing.id)
      else if (item.pid) addEntry(item.name, item.path, 'exact_path')
      else addEntry(item.name, item.path, 'dir_prefix', directory(item.path))
    }
  }

  function renderCard(item) {
    const bundle = Boolean(item.hints)
    const isSelected = () => bundle ? selected.has(item.id) : Boolean(matchingEntry(item))
    const card = element('div', 'bridge-card')
    const hint = bundle
      ? item.hints.slice(0, 2).join(' · ') + (item.hints.length > 2 ? ` +${item.hints.length - 2}` : '')
      : item.pid ? item.path : directory(item.path)
    const toggle = button('bridge-toggle', () => {
      toggleItem(item)
      if (onlySelected && !isSelected() && !(bundle && synced.has(item.id))) return render()
      toggle.setAttribute('aria-pressed', String(isSelected()))
      updateCounts()
    })
    toggle.setAttribute('aria-pressed', String(isSelected()))
    if (bundle) bindDetails(card, item)
    else toggle.title = item.path
    let badge
    if (item.pid) badge = element('span', 'bridge-tag', `PID ${item.pid}`)
    if (item.installPath) badge = element('span', 'bridge-dot')
    const check = element('span', 'bridge-check')
    check.appendChild(icon('Check', 13))
    toggle.append(icon(item.id, 36), cardLabel(item.name, hint, badge))
    card.appendChild(toggle)

    if (item.sync) {
      // Local CLI configuration is independent of process interception.
      const sync = button('bridge-sync', () => {
        if (synced.has(item.id)) synced.delete(item.id)
        else synced.add(item.id)
        if (onlySelected && !isSelected() && !synced.has(item.id)) return render()
        updateSync()
      })
      function updateSync() {
        const active = synced.has(item.id)
        sync.setAttribute('aria-pressed', String(active))
        sync.setAttribute('aria-label', `${item.name} · ${strings.sync}`)
        sync.replaceChildren()
        if (active) sync.appendChild(icon('Check', 11))
        sync.append(active ? strings.synced : strings.sync)
      }
      updateSync()
      card.appendChild(sync)
    }
    toggle.appendChild(check)
    return card
  }

  function populateModes(select, mode) {
    select.replaceChildren(...matchModes.map((key) => new Option(strings[key], key)))
    select.value = mode
  }

  function selectedCard(item) {
    const card = element('div', 'bridge-card bridge-rule')
    const remove = button('bridge-delete', () => {
      if (item.hints) selected.delete(item.id)
      else entries.delete(item.id)
      render()
    })
    remove.setAttribute('aria-label', `${strings.remove} ${item.name}`)
    remove.appendChild(icon('Delete', 17))

    if (item.hints) {
      const tag = element('span', 'bridge-tag', strings.tag)
      card.append(icon(item.id, 34), cardLabel(item.name, item.hints.join(' · '), tag), remove)
    } else {
      const label = cardLabel(item.name, item.pattern)
      const select = element('select', 'bridge-mode')
      select.setAttribute('aria-label', `${item.name} · ${root.querySelector('[data-i18n="wbMode"]').textContent}`)
      populateModes(select, item.mode)
      select.addEventListener('change', () => {
        item.mode = select.value
        if (item.mode === 'exact_path') item.pattern = item.path
        if (item.mode === 'process_name') item.pattern = filename(item.path)
        if (item.mode === 'dir_prefix') {
          item.pattern = /\\[^\\]+\.exe$/i.test(item.path) ? directory(item.path) : item.path
        }
        label.querySelector('.bridge-hint').textContent = item.pattern
      })
      const enabled = button('bridge-switch', () => {
        item.enabled = !item.enabled
        enabled.setAttribute('aria-checked', String(item.enabled))
        updateCounts()
      })
      enabled.setAttribute('role', 'switch')
      enabled.setAttribute('aria-label', item.name)
      enabled.setAttribute('aria-checked', String(item.enabled))
      card.append(label, select, enabled, remove)
    }
    return card
  }

  function appendGrid(items, kind, title) {
    if (!items.length) return
    if (title) content.appendChild(element('h4', 'bridge-group', title))
    const grid = element('div', `bridge-grid ${kind}`)
    grid.append(...items.map(tab === 'selected' ? selectedCard : renderCard))
    content.appendChild(grid)
  }

  const bundles = WINBRIDGE_BUNDLES.map((bundle) => {
    const app = installed.find((item) => item.id === bundle.id)
    return { ...bundle, installPath: app ? directory(app.path) : '' }
  })

  function render() {
    dismissDetails()
    updateCounts()
    filter.hidden = tab === 'selected'
    filter.setAttribute('aria-pressed', String(onlySelected))
    const query = search.value.trim().toLowerCase()
    const matches = (text) => text.toLowerCase().includes(query)
    const filtered = bundles.filter((item) => matches([item.name, item.id, item.installPath, ...item.hints].join(' ')))
    const offset = content.scrollTop
    content.replaceChildren()
    if (tab === 'bundles') {
      for (const cat of categories) {
        const items = filtered.filter((item) =>
          item.cat === cat && (!onlySelected || selected.has(item.id) || synced.has(item.id))
        )
        items.sort((a, b) => Number(Boolean(b.installPath)) - Number(Boolean(a.installPath)))
        appendGrid(items, cat, strings[cat])
      }
    } else if (tab === 'selected') {
      appendGrid(filtered.filter((item) => selected.has(item.id)), 'picked')
      const custom = [...entries.values()].reverse().filter((item) => matches(item.name + ' ' + item.pattern))
      appendGrid(custom, 'custom')
    } else {
      const apps = tab === 'installed' ? installed : running
      const items = apps.filter((item) =>
        (!onlySelected || matchingEntry(item)) && matches(item.name + ' ' + item.path)
      )
      appendGrid(items, tab)
    }
    if (!content.childElementCount) {
      content.appendChild(element('p', 'bridge-empty', query ? strings.noMatch : strings.empty))
    }
    content.scrollTop = offset
  }

  function openPicker(action) {
    const manual = action === 'manual'
    root.querySelector('#wbDialogTitle').textContent = strings[action]
    const fields = root.querySelector('#wbManualFields')
    const paths = root.querySelector('#wbPathList')
    form.reset()
    fields.disabled = fields.hidden = !manual
    root.querySelector('#wbSave').hidden = !manual
    paths.hidden = manual
    paths.replaceChildren()
    if (manual) {
      populateModes(form.elements.mode, 'process_name')
    } else {
      const folder = action === 'folder'
      for (const item of installed) {
        const path = folder ? directory(item.path) : item.path
        const pick = button('bridge-pick', () => {
          addEntry(filename(path), path, folder ? 'dir_prefix' : 'exact_path')
          showSelected()
        })
        pick.append(icon(item.id, 28), cardLabel(filename(path), path))
        paths.appendChild(pick)
      }
    }
    dialog.showModal()
  }

  function showSelected() {
    dialog.close()
    tab = 'selected'
    search.value = ''
    content.scrollTop = 0
    render()
  }

  form.addEventListener('submit', (event) => {
    event.preventDefault()
    const pattern = form.elements.pattern.value.trim()
    if (!pattern) return
    addEntry(form.elements.label.value.trim() || pattern, pattern, form.elements.mode.value)
    showSelected()
  })

  root.querySelector('#wbCancel').addEventListener('click', () => dialog.close())
  root.querySelectorAll('[data-action]').forEach((control) => {
    control.addEventListener('click', () => openPicker(control.dataset.action))
  })
  tabs.forEach((control) => {
    control.addEventListener('click', () => {
      tab = control.dataset.wbtab
      content.scrollTop = 0
      render()
    })
  })
  filter.addEventListener('click', () => {
    onlySelected = !onlySelected
    content.scrollTop = 0
    render()
  })
  search.addEventListener('input', () => {
    content.scrollTop = 0
    render()
  })
  refresh.addEventListener('click', () => {
    if (!window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      refresh.firstElementChild.animate({ transform: ['rotate(0)', 'rotate(360deg)'] }, 360)
    }
    render()
  })

  return (lang) => {
    strings = labels[lang]
    search.placeholder = strings.search
    search.setAttribute('aria-label', strings.search)
    refresh.title = strings.refresh
    refresh.setAttribute('aria-label', strings.refresh)
    render()
  }
}
