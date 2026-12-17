const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const path = require('node:path')
const { readDesktopMeta, stampWindowsExecutable } = require('./stamp-win-pe.cjs')

function isMachO(filePath) {
  let fd
  try {
    fd = fs.openSync(filePath, 'r')
    const buf = Buffer.alloc(8)
    const n = fs.readSync(fd, buf, 0, 8, 0)
    if (n < 4) return false
    const magic = buf.readUInt32BE(0)
    if (
      magic === 0xfeedface ||
      magic === 0xcefaedfe ||
      magic === 0xfeedfacf ||
      magic === 0xcffaedfe ||
      magic === 0xcafebabf ||
      magic === 0xbfbafeca
    ) {
      return true
    }
    if (magic === 0xcafebabe || magic === 0xbebafeca) {
      // Distinguish Universal/Fat Mach-O from Java .class files via nfat_arch.
      if (n < 8) return false
      const nfat = magic === 0xcafebabe ? buf.readUInt32BE(4) : buf.readUInt32LE(4)
      return nfat >= 1 && nfat <= 20
    }
    return false
  } catch {
    return false
  } finally {
    if (fd !== undefined) {
      try { fs.closeSync(fd) } catch {}
    }
  }
}

function readBundleExecutable(plistPath, fallbackName) {
  try {
    const xml = fs.readFileSync(plistPath, 'utf8')
    const m = xml.match(/<key>\s*CFBundleExecutable\s*<\/key>\s*<string>\s*([^<]+?)\s*<\/string>/)
    if (m && m[1]) return m[1]
  } catch {}
  return fallbackName
}

// Collect nested Mach-O binaries and sub-bundles in post-order (inside-out) so
// codesign seals every subcomponent before signing its enclosing bundle.
function collectAdHocSignTargets(bundlePath) {
  const targets = []
  const isFramework = bundlePath.endsWith('.framework')
  const fallbackName = path.basename(bundlePath, path.extname(bundlePath))
  const mainExecutables = new Set()

  if (isFramework) {
    const versionsDir = path.join(bundlePath, 'Versions')
    if (fs.existsSync(versionsDir)) {
      for (const ver of fs.readdirSync(versionsDir)) {
        const verDir = path.join(versionsDir, ver)
        const vst = fs.lstatSync(verDir)
        if (vst.isSymbolicLink() || !vst.isDirectory()) continue
        const exeName = readBundleExecutable(path.join(verDir, 'Resources', 'Info.plist'), fallbackName)
        mainExecutables.add(path.join(verDir, exeName))
      }
    } else {
      const exeName = readBundleExecutable(path.join(bundlePath, 'Resources', 'Info.plist'), fallbackName)
      mainExecutables.add(path.join(bundlePath, exeName))
    }
  } else {
    const exeName = readBundleExecutable(path.join(bundlePath, 'Contents', 'Info.plist'), fallbackName)
    mainExecutables.add(path.join(bundlePath, 'Contents', 'MacOS', exeName))
  }

  function walk(dir) {
    for (const name of fs.readdirSync(dir).sort()) {
      const full = path.join(dir, name)
      const st = fs.lstatSync(full)
      if (st.isSymbolicLink()) continue
      if (st.isDirectory()) {
        if (name.endsWith('.framework') || name.endsWith('.app') || name.endsWith('.xpc')) {
          targets.push(...collectAdHocSignTargets(full))
        } else if (name !== '_CodeSignature') {
          walk(full)
        }
      } else if (st.isFile() && !mainExecutables.has(full) && isMachO(full)) {
        targets.push(full)
      }
    }
  }

  walk(bundlePath)
  targets.push(bundlePath)
  return targets
}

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
  if (context.electronPlatformName === 'darwin') {
    // Localized resources and the bundled core are final at this point.
    // Leave Developer ID builds to electron-builder's signing phase.
    if (context.packager.platformSpecificBuildOptions.identity === null) {
      const bundle = path.join(context.appOutDir, `${context.packager.appInfo.productFilename}.app`)
      const sign = (file) => execFileSync('/usr/bin/codesign', ['--force', '--sign', '-', file])
      const targets = collectAdHocSignTargets(bundle)
      for (const target of targets) sign(target)
      execFileSync('/usr/bin/codesign', ['--verify', '--deep', '--strict', bundle])
      console.log(`[afterPack] Ad-hoc signed ${targets.length} Mach-O/bundle targets -> ${bundle}`)
    }
    return
  }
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
