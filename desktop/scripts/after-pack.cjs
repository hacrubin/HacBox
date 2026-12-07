const fs = require('node:fs')
const path = require('node:path')
const { readDesktopMeta, stampWindowsExecutable } = require('./stamp-win-pe.cjs')

/**
 * electron-builder afterPack hook:
 * Stamps Windows PE VersionInfo and multi-DPI app icon onto both HacBox.exe
 * and resources/bin/hacbox-core.exe using pure-JS `resedit`.
 *
 * Keeping FileDescription = "HacBox" ensures Windows Task Manager displays
 * "HacBox (N)" instead of "Electron (N)" or a long npm package description,
 * and ensures Windows Explorer & Startup Apps show the HacBox icon and publisher.
 */
module.exports = async function afterPack(context) {
  if (context.electronPlatformName !== 'win32') return

  const desktopDir = context.packager.projectDir
  const iconPath = path.join(desktopDir, 'build', 'icon.ico')
  if (!fs.existsSync(iconPath)) {
    throw new Error(`[afterPack] Missing Windows icon at ${iconPath} (run npm run build:icons first)`)
  }

  const meta = readDesktopMeta(desktopDir)
  const productFilename = `${context.packager.appInfo.productFilename}.exe`
  const mainExePath = path.join(context.appOutDir, productFilename)

  stampWindowsExecutable({
    exePath: mainExePath,
    iconPath,
    version: meta.version,
    fileDescription: meta.productName,
    productName: meta.productName,
    companyName: meta.companyName,
    legalCopyright: meta.copyright,
    originalFilename: productFilename,
    internalName: context.packager.appInfo.productFilename
  })
  console.log(`[afterPack] Stamped PE metadata & icon -> ${mainExePath} (v${meta.version})`)

  const coreExePath = path.join(context.appOutDir, 'resources', 'bin', 'hacbox-core.exe')
  if (fs.existsSync(coreExePath)) {
    stampWindowsExecutable({
      exePath: coreExePath,
      iconPath,
      version: meta.version,
      fileDescription: `${meta.productName} Core`,
      productName: meta.productName,
      companyName: meta.companyName,
      legalCopyright: meta.copyright,
      originalFilename: 'hacbox-core.exe',
      internalName: 'hacbox-core'
    })
    console.log(`[afterPack] Stamped PE metadata & icon -> ${coreExePath} (v${meta.version})`)
  }
}
