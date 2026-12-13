const assert = require('node:assert/strict')
const { EventEmitter, once } = require('node:events')
const { join } = require('node:path')
const { app, BrowserWindow, ipcMain } = require('electron')

/**
 * Run from desktop after npm run build:
 *   npx --no-install electron scripts/test-tray.cjs
 *
 * Exercise the built preload and React menu in a hidden window. All IPC stays
 * local to this test so clicking a menu item never starts the core or changes
 * the user's system proxy.
 */
const out = join(__dirname, '..', 'out')
const events = new EventEmitter()
const settings = { language: 'EN', themeMode: 'LIGHT', selectedProfileId: 14 }
const status = { state: 'STOPPED' }

async function checkMenu(win, snapshot, pushed) {
  const contents = win.webContents
  await contents.loadURL('about:blank')
  const requested = once(events, 'request')
  const measured = once(events, 'resize')

  await win.loadFile(join(out, 'renderer', 'index.html'), { hash: 'tray' })
  const [reply] = await requested
  assert.equal(events.listenerCount('resize'), 1, 'Menu measured before receiving its first snapshot')

  // Hold the initial reply until a newer push has already populated the menu.
  if (pushed) {
    contents.send('hacbox:trayState', pushed)
  } else {
    reply(snapshot)
  }

  const [size] = await measured
  assert.ok(size.width > 0 && size.height > 0)
  if (pushed) reply(snapshot)

  // Allow the renderer to commit the late reply before checking the selected node.
  const text = await contents.executeJavaScript(`
    new Promise((resolve) => {
      requestAnimationFrame(() => requestAnimationFrame(() => resolve(document.body.innerText)))
    })
  `)
  assert.ok(text.length > 0, 'The tray menu rendered without content')
  if (pushed) assert.match(text, /Profile 14/)

  const clicked = once(events, 'action')
  await contents.executeJavaScript('document.querySelector("button").click()')
  const [action] = await clicked
  assert.equal(action.type, 'showMain')
}

async function run() {
  ipcMain.handle('hacbox:tray:getState', () => {
    return new Promise((resolve) => events.emit('request', resolve))
  })
  ipcMain.handle('hacbox:tray:resize', (_event, size) => {
    events.emit('resize', size)
  })
  ipcMain.handle('hacbox:tray:action', (_event, action) => {
    events.emit('action', action)
  })
  ipcMain.handle('hacbox:tray:failed', () => {
    console.error('Tray renderer failed')
    app.exit(1)
  })

  const win = new BrowserWindow({
    show: false,
    frame: false,
    transparent: true,
    webPreferences: {
      preload: join(out, 'preload', 'index.js'),
      partition: 'tray-test',
      sandbox: false,
      contextIsolation: true,
      nodeIntegration: false,
      backgroundThrottling: false
    }
  })

  // Offline core, legacy empty list, current empty list and an out-of-order
  // snapshot with the selected profile beyond the quick picker's first 12 rows.
  await checkMenu(win, null)
  await checkMenu(win, { settings, status, profiles: null })
  await checkMenu(win, { settings, status, profiles: [] })

  const profiles = Array.from({ length: 14 }, (_, i) => ({ id: i + 1, name: `Profile ${i + 1}` }))
  await checkMenu(win, { settings, status, profiles: [] }, { settings, status, profiles })
  console.log('Tray menu regression checks passed')
}

setTimeout(() => {
  console.error('Timed out waiting for the tray renderer')
  app.exit(1)
}, 20_000)

app.whenReady()
  .then(run)
  .then(() => app.exit(0))
  .catch((error) => {
    console.error(error)
    app.exit(1)
  })
