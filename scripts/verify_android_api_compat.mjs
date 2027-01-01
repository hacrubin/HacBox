// Verifies Android minSdk compatibility via two layers:
//   Layer A (--source): Kotlin source static analysis for API > minSdk type leaks into Compose
//     remember/state slots, unannotated signatures, and missing SDK_INT guards.
//   Layer B (--apk): Pure-JS DEX bytecode CFG reachability verifier (+ optional R8 mapping.txt)
//     checking API levels [minSdk .. compileSdk - 1] against Android SDK api-versions.xml.
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs'
import { join, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { inflateRawSync } from 'node:zlib'

const ANDROID_VERSION_CODES = {
  BASE: 1,
  O: 26,
  O_MR1: 27,
  P: 28,
  Q: 29,
  R: 30,
  S: 31,
  S_V2: 32,
  TIRAMISU: 33,
  UPSIDE_DOWN_CAKE: 34,
  VANILLA_ICE_CREAM: 35,
  BAKLAVA: 36,
}

// Curated fallback for environments without ANDROID_HOME (Layer A & pure-JS unit tests).
// When api-versions.xml is available, all ~1,865+ API > minSdk classes and 42k+ methods are loaded.
const BUILTIN_HIGH_API_CLASSES = new Map([
  ['android/content/pm/SigningInfo', 28],
  ['android/graphics/ImageDecoder', 28],
  ['android/graphics/drawable/AnimatedImageDrawable', 28],
  ['android/hardware/biometrics/BiometricPrompt', 28],
  ['android/view/DisplayCutout', 28],
  ['android/graphics/BlendMode', 29],
  ['android/graphics/BlendModeColorFilter', 29],
  ['android/graphics/RecordingCanvas', 29],
  ['android/graphics/RenderNode', 29],
  ['android/graphics/text/MeasuredText', 29],
  ['android/view/contentcapture/ContentCaptureSession', 29],
  ['android/content/pm/InstallSourceInfo', 30],
  ['android/os/ext/SdkExtensions', 30],
  ['android/view/WindowInsetsAnimation', 30],
  ['android/view/WindowInsetsController', 30],
  ['android/view/WindowMetrics', 30],
  ['android/graphics/RenderEffect', 31],
  ['android/view/RoundedCorner', 31],
  ['android/view/ScrollCaptureCallback', 31],
  ['android/content/pm/PackageManager$ApplicationInfoFlags', 33],
  ['android/content/pm/PackageManager$ComponentInfoFlags', 33],
  ['android/content/pm/PackageManager$PackageInfoFlags', 33],
  ['android/content/pm/PackageManager$ResolveInfoFlags', 33],
  ['android/graphics/RuntimeShader', 33],
  ['android/window/OnBackInvokedCallback', 33],
  ['android/window/OnBackInvokedDispatcher', 33],
  ['android/graphics/Gainmap', 34],
  ['android/credentials/CredentialManager', 34],
  ['android/health/connect/HealthConnectManager', 34],
])

const COMPOSE_STATE_CONSTRUCTORS = new Set([
  'remember',
  'rememberSaveable',
  'mutableStateOf',
  'derivedStateOf',
  'produceState',
  'rememberUpdatedState',
  'compositionLocalOf',
  'staticCompositionLocalOf',
])

export function getBuiltinHighApiClasses() {
  return new Map(BUILTIN_HIGH_API_CLASSES)
}

export function readMinSdkFromGradle(gradleText) {
  const m = gradleText.match(/\bminSdk\s*=\s*(\d+)/)
  return m ? Number(m[1]) : 26
}

export function readCompileSdkFromGradle(gradleText) {
  const m = gradleText.match(/\bcompileSdk\s*=\s*(\d+)/)
  return m ? Number(m[1]) : 35
}

export function findApiVersionsXml(explicitPath, compileSdk = 35) {
  if (explicitPath) {
    if (!existsSync(explicitPath)) throw new Error(`api-versions.xml not found at: ${explicitPath}`)
    return explicitPath
  }
  const sdkRoots = [
    process.env.ANDROID_HOME,
    process.env.ANDROID_SDK_ROOT,
  ].filter(Boolean)
  for (const root of sdkRoots) {
    const preferred = join(root, 'platforms', `android-${compileSdk}`, 'data', 'api-versions.xml')
    if (existsSync(preferred)) return preferred
    const platformsDir = join(root, 'platforms')
    if (existsSync(platformsDir)) {
      const dirs = readdirSync(platformsDir)
        .filter(d => /^android-\d+$/.test(d))
        .sort((a, b) => Number(b.slice(8)) - Number(a.slice(8)))
      for (const d of dirs) {
        const candidate = join(platformsDir, d, 'data', 'api-versions.xml')
        if (existsSync(candidate)) return candidate
      }
    }
  }
  return null
}

export function parseApiVersionsXml(xmlText) {
  const classSince = new Map()
  const classSuper = new Map()
  const methodSince = new Map()
  const fieldSince = new Map()

  let curCls = null
  let curClsSince = 1
  const tagRe = /<(class|extends|implements|method|field)\b([^>]*)\/?>/g
  const attrRe = /(\w+)="([^"]*)"/g

  let tm
  while ((tm = tagRe.exec(xmlText)) !== null) {
    const tag = tm[1]
    const attrs = {}
    attrRe.lastIndex = 0
    let a
    while ((a = attrRe.exec(tm[2])) !== null) attrs[a[1]] = a[2]

    if (tag === 'class' && attrs.name) {
      curCls = `L${attrs.name};`
      curClsSince = attrs.since ? Number(attrs.since) : 1
      classSince.set(curCls, curClsSince)
      classSuper.set(curCls, [])
    } else if ((tag === 'extends' || tag === 'implements') && curCls && attrs.name) {
      classSuper.get(curCls).push(`L${attrs.name};`)
    } else if (tag === 'method' && curCls && attrs.name) {
      methodSince.set(`${curCls}->${attrs.name}`, attrs.since ? Number(attrs.since) : curClsSince)
    } else if (tag === 'field' && curCls && attrs.name) {
      fieldSince.set(`${curCls}->${attrs.name}`, attrs.since ? Number(attrs.since) : curClsSince)
    }
  }

  return createApiDb({ classSince, classSuper, methodSince, fieldSince })
}

export function createBuiltinApiDb() {
  const classSince = new Map()
  for (const [internal, since] of BUILTIN_HIGH_API_CLASSES) {
    classSince.set(`L${internal};`, since)
  }
  return createApiDb({
    classSince,
    classSuper: new Map(),
    methodSince: new Map(),
    fieldSince: new Map(),
  })
}

function createApiDb({ classSince, classSuper, methodSince, fieldSince }) {
  const methodCache = new Map()
  const fieldCache = new Map()

  function lookupTypeSince(desc) {
    let d = desc
    while (d.startsWith('[')) d = d.slice(1)
    return classSince.get(d) || 1
  }

  function lookupMethodSince(cls, sig) {
    const ck = `${cls}->${sig}`
    if (methodCache.has(ck)) return methodCache.get(ck)
    const visited = new Set()
    const queue = [cls]
    let best = null
    while (queue.length > 0) {
      const c = queue.shift()
      if (visited.has(c)) continue
      visited.add(c)
      const key = `${c}->${sig}`
      if (methodSince.has(key)) {
        const s = methodSince.get(key)
        if (best === null || s < best) best = s
      }
      const supers = classSuper.get(c)
      if (supers) {
        for (const sup of supers) queue.push(sup)
      }
    }
    const result = best || 1
    methodCache.set(ck, result)
    return result
  }

  function lookupFieldSince(cls, name) {
    const ck = `${cls}->${name}`
    if (fieldCache.has(ck)) return fieldCache.get(ck)
    const visited = new Set()
    const queue = [cls]
    let best = null
    while (queue.length > 0) {
      const c = queue.shift()
      if (visited.has(c)) continue
      visited.add(c)
      const key = `${c}->${name}`
      if (fieldSince.has(key)) {
        const s = fieldSince.get(key)
        if (best === null || s < best) best = s
      }
      const supers = classSuper.get(c)
      if (supers) {
        for (const sup of supers) queue.push(sup)
      }
    }
    const result = best || 1
    fieldCache.set(ck, result)
    return result
  }

  function getDotHighApiClasses(minSdk) {
    const out = new Map()
    for (const [desc, since] of classSince) {
      if (since > minSdk && desc.startsWith('L') && desc.endsWith(';')) {
        const internal = desc.slice(1, -1)
        out.set(internal.replace(/\//g, '.').replace(/\$/g, '.'), since)
      }
    }
    for (const [internal, since] of BUILTIN_HIGH_API_CLASSES) {
      if (since > minSdk) {
        const dot = internal.replace(/\//g, '.').replace(/\$/g, '.')
        if (!out.has(dot)) out.set(dot, since)
      }
    }
    return out
  }

  return {
    classSince,
    classSuper,
    methodSince,
    fieldSince,
    lookupTypeSince,
    lookupMethodSince,
    lookupFieldSince,
    getDotHighApiClasses,
  }
}

// ============================================================================
// Layer A: Kotlin Source Static Compatibility Verifier
// ============================================================================

function parseApiLevelExpr(expr) {
  const trimmed = expr.trim()
  const numMatch = trimmed.match(/^(?:api\s*=\s*|value\s*=\s*)?(\d+)$/)
  if (numMatch) return Number(numMatch[1])
  const codeMatch = trimmed.match(/^(?:api\s*=\s*|value\s*=\s*)?(?:android\.os\.)?(?:Build\.VERSION_CODES\.)?([A-Z0-9_]+)$/)
  if (codeMatch && Object.hasOwn(ANDROID_VERSION_CODES, codeMatch[1])) {
    return ANDROID_VERSION_CODES[codeMatch[1]]
  }
  return null
}

// Strips Kotlin comments and string/char literals while replacing stripped chars with spaces
// (preserving exact line breaks and character indices for accurate line reporting).
function stripKotlinCommentsAndStrings(src) {
  const out = new Array(src.length)
  let i = 0
  const n = src.length
  while (i < n) {
    const ch = src[i]
    const next = src[i + 1]
    // Line comment
    if (ch === '/' && next === '/') {
      while (i < n && src[i] !== '\n') {
        out[i] = ' '
        i++
      }
      continue
    }
    // Nested block comment
    if (ch === '/' && next === '*') {
      let depth = 1
      out[i++] = ' '
      out[i++] = ' '
      while (i < n && depth > 0) {
        if (src[i] === '/' && src[i + 1] === '*') {
          depth++
          out[i++] = ' '
          out[i++] = ' '
        } else if (src[i] === '*' && src[i + 1] === '/') {
          depth--
          out[i++] = ' '
          out[i++] = ' '
        } else {
          out[i] = src[i] === '\n' ? '\n' : ' '
          i++
        }
      }
      continue
    }
    // Raw multiline string """ ... """
    if (ch === '"' && next === '"' && src[i + 2] === '"') {
      out[i++] = ' '
      out[i++] = ' '
      out[i++] = ' '
      while (i < n) {
        if (src[i] === '"' && src[i + 1] === '"' && src[i + 2] === '"') {
          out[i++] = ' '
          out[i++] = ' '
          out[i++] = ' '
          break
        }
        out[i] = src[i] === '\n' ? '\n' : ' '
        i++
      }
      continue
    }
    // Normal string literal
    if (ch === '"') {
      out[i++] = ' '
      while (i < n && src[i] !== '\n') {
        if (src[i] === '\\' && i + 1 < n) {
          out[i++] = ' '
          out[i++] = ' '
          continue
        }
        const end = src[i] === '"'
        out[i++] = ' '
        if (end) break
      }
      continue
    }
    // Char literal
    if (ch === "'") {
      out[i++] = ' '
      while (i < n && src[i] !== '\n') {
        if (src[i] === '\\' && i + 1 < n) {
          out[i++] = ' '
          out[i++] = ' '
          continue
        }
        const end = src[i] === "'"
        out[i++] = ' '
        if (end) break
      }
      continue
    }
    out[i] = ch
    i++
  }
  return out.join('')
}

function buildLineStarts(text) {
  const starts = [0]
  for (let i = 0; i < text.length; i++) {
    if (text[i] === '\n') starts.push(i + 1)
  }
  return starts
}

function offsetToLine(lineStarts, offset) {
  let lo = 0
  let hi = lineStarts.length - 1
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (lineStarts[mid] <= offset) lo = mid + 1
    else hi = mid - 1
  }
  return hi + 1
}

function findMatchingDelim(text, openPos, openChar, closeChar) {
  let depth = 0
  for (let i = openPos; i < text.length; i++) {
    if (text[i] === openChar) depth++
    else if (text[i] === closeChar) {
      depth--
      if (depth === 0) return i
    }
  }
  return -1
}

function findDeclarationEnd(text, startIdx) {
  let parenDepth = 0
  let angleDepth = 0
  let sawParamsOrNewline = false
  for (let i = startIdx; i < text.length; i++) {
    const ch = text[i]
    if (ch === '(') parenDepth++
    else if (ch === ')') {
      parenDepth = Math.max(0, parenDepth - 1)
      if (parenDepth === 0) sawParamsOrNewline = true
    } else if (ch === '<') angleDepth++
    else if (ch === '>') angleDepth = Math.max(0, angleDepth - 1)
    else if (parenDepth === 0 && angleDepth === 0) {
      if (ch === '{') {
        const end = findMatchingDelim(text, i, '{', '}')
        return end >= 0 ? end + 1 : text.length
      }
      if (ch === '=') {
        // Expression body: scan until next top-level blank line or top-level declaration keyword
        let j = i + 1
        let dBrace = 0
        let dParen = 0
        while (j < text.length) {
          if (text[j] === '{') dBrace++
          else if (text[j] === '}') dBrace = Math.max(0, dBrace - 1)
          else if (text[j] === '(') dParen++
          else if (text[j] === ')') dParen = Math.max(0, dParen - 1)
          else if (dBrace === 0 && dParen === 0 && text[j] === '\n') {
            const rest = text.slice(j + 1)
            if (/^\s*(?:@|private\b|internal\b|public\b|protected\b|override\b|suspend\b|inline\b|fun\b|val\b|var\b|class\b|object\b|interface\b|typealias\b|\})/.test(rest)) {
              return j
            }
          }
          j++
        }
        return text.length
      }
      if (ch === '\n') {
        sawParamsOrNewline = true
        const rest = text.slice(i + 1)
        if (sawParamsOrNewline && /^\s*(?:@|private\b|internal\b|public\b|protected\b|override\b|suspend\b|inline\b|fun\b|val\b|var\b|class\b|object\b|interface\b|typealias\b|\})/.test(rest)) {
          return i
        }
      }
    }
  }
  return text.length
}

function findTopLevelSdkGuards(text) {
  const guards = []
  const re = /\b(?:Build\.VERSION\.)?SDK_INT\s*(>=|>|<=|<)\s*(?:(?:android\.os\.)?Build\.VERSION_CODES\.([A-Z0-9_]+)|(\d+))/g
  let m
  while ((m = re.exec(text)) !== null) {
    const op = m[1]
    const rawLevel = m[2] ? ANDROID_VERSION_CODES[m[2]] : Number(m[3])
    if (!Number.isFinite(rawLevel)) continue
    let effectiveMinApi = rawLevel
    if (op === '>') effectiveMinApi = rawLevel + 1
    else if (op === '<=') effectiveMinApi = rawLevel + 1
    guards.push({ offset: m.index, op, effectiveMinApi })
  }
  return guards
}

export function verifySourceText(filePath, content, options = {}) {
  const minSdk = options.minSdk ?? 26
  const dotHighApiClasses = options.dotHighApiClasses ?? createBuiltinApiDb().getDotHighApiClasses(minSdk)
  const violations = []

  const stripped = stripKotlinCommentsAndStrings(content)
  const lineStarts = buildLineStarts(stripped)

  // 1. Collect imported high-API Android symbols and outer Android classes (for nested types like PackageManager.PackageInfoFlags)
  const importedHighSymbols = new Map() // localName -> { fullName, since, kind: 'android' }
  const importedOuterAndroid = [] // { fullName, shortName }

  const importRe = /^\s*import\s+([A-Za-z0-9_.]+)(?:\s+as\s+([A-Za-z_][A-Za-z0-9_]*))?/gm
  let im
  while ((im = importRe.exec(stripped)) !== null) {
    const full = im[1]
    const alias = im[2] || full.split('.').pop()
    if (dotHighApiClasses.has(full)) {
      importedHighSymbols.set(alias, { fullName: full, since: dotHighApiClasses.get(full), kind: 'android' })
    } else {
      const parts = full.split('.')
      for (let j = parts.length - 1; j >= 2; j--) {
        const prefix = parts.slice(0, j).join('.')
        if (dotHighApiClasses.has(prefix)) {
          importedHighSymbols.set(alias, { fullName: prefix, since: dotHighApiClasses.get(prefix), kind: 'android' })
          break
        }
      }
      if (full.startsWith('android.')) {
        importedOuterAndroid.push({ fullName: full, shortName: alias })
      }
    }
  }

  // Build map of nested high-API expressions reachable via imported outer classes (e.g. PackageManager.PackageInfoFlags)
  const nestedHighRefs = new Map() // "PackageManager.PackageInfoFlags" -> { fullName, since }
  for (const { fullName, shortName } of importedOuterAndroid) {
    const prefix = `${fullName}.`
    for (const [dotCls, since] of dotHighApiClasses) {
      if (dotCls.startsWith(prefix)) {
        const suffix = dotCls.slice(prefix.length)
        nestedHighRefs.set(`${shortName}.${suffix}`, { fullName: dotCls, since })
      }
    }
  }

  // 2. Locate all @RequiresApi / @TargetApi annotated declarations and their spans
  const requiresApiSpans = [] // { start, end, api, kind, name }
  const localHighTypes = new Map() // class/object name -> { since, isObject }
  const annRe = /@(?:(?:androidx\.annotation\.)?RequiresApi|(?:android\.annotation\.)?TargetApi)\s*\(([^)]+)\)/g
  let am
  while ((am = annRe.exec(stripped)) !== null) {
    const api = parseApiLevelExpr(am[1])
    if (api === null || api <= minSdk) continue
    const afterAnn = am.index + am[0].length
    // Allow chained annotations / modifiers before class/object/interface/fun
    const tail = stripped.slice(afterAnn, Math.min(stripped.length, afterAnn + 400))
    const declMatch = tail.match(/^(?:\s*(?:@[A-Za-z0-9_.]+(?:\s*\([^)]*\))?|\b(?:private|internal|public|protected|open|final|abstract|sealed|data|value|inline|suspend|override|companion)\b))*\s*(class|object|interface|fun)\s+([A-Za-z_][A-Za-z0-9_]*)/)
    if (!declMatch) continue
    const declKind = declMatch[1]
    const declName = declMatch[2]
    const declStart = afterAnn + declMatch.index + declMatch[0].length
    const declEnd = findDeclarationEnd(stripped, declStart)
    requiresApiSpans.push({ start: am.index, end: declEnd, api, kind: declKind, name: declName })
    if (declKind === 'class' || declKind === 'object' || declKind === 'interface') {
      localHighTypes.set(declName, { since: api, isObject: declKind === 'object', kind: declKind })
    }
  }

  function enclosingRequiresApi(offset) {
    let best = minSdk
    for (const sp of requiresApiSpans) {
      if (offset >= sp.start && offset < sp.end && sp.api > best) best = sp.api
    }
    return best
  }

  // Helper: scan a text slice for references to high-API Android classes or @RequiresApi(>minSdk) local classes
  function findHighApiRefsInSlice(slice, baseOffset) {
    const refs = []
    // Qualified android.* references
    const fqnRe = /\b(android(?:\.[a-z0-9_]+)+\.[A-Z][A-Za-z0-9_]*(?:\.[A-Z][A-Za-z0-9_]*)*)\b/g
    let fm
    while ((fm = fqnRe.exec(slice)) !== null) {
      const cls = fm[1]
      if (dotHighApiClasses.has(cls)) {
        refs.push({
          symbol: cls,
          fullName: cls,
          since: dotHighApiClasses.get(cls),
          kind: 'android',
          isObject: false,
          offset: baseOffset + fm.index,
        })
      }
    }
    // Nested refs like PackageManager.PackageInfoFlags
    for (const [needle, info] of nestedHighRefs) {
      const re = new RegExp(`\\b${needle.replace(/\./g, '\\.')}\\b`, 'g')
      let nm
      while ((nm = re.exec(slice)) !== null) {
        refs.push({
          symbol: needle,
          fullName: info.fullName,
          since: info.since,
          kind: 'android',
          isObject: false,
          offset: baseOffset + nm.index,
        })
      }
    }
    // Imported high-API Android classes
    for (const [shortName, info] of importedHighSymbols) {
      const re = new RegExp(`(?<![.\\w])${shortName}\\b`, 'g')
      let sm
      while ((sm = re.exec(slice)) !== null) {
        // Ignore the import statement itself
        const lineStart = stripped.lastIndexOf('\n', baseOffset + sm.index) + 1
        const linePrefix = stripped.slice(lineStart, baseOffset + sm.index)
        if (/^\s*import\s+/.test(linePrefix)) continue
        refs.push({
          symbol: shortName,
          fullName: info.fullName,
          since: info.since,
          kind: 'android',
          isObject: false,
          offset: baseOffset + sm.index,
        })
      }
    }
    // Local @RequiresApi(>minSdk) classes/objects
    for (const [name, info] of localHighTypes) {
      const re = new RegExp(`(?<![.\\w])${name}\\b`, 'g')
      let lm
      while ((lm = re.exec(slice)) !== null) {
        refs.push({
          symbol: name,
          fullName: name,
          since: info.since,
          kind: info.isObject ? 'local-object' : 'local-class',
          isObject: info.isObject,
          offset: baseOffset + lm.index,
        })
      }
    }
    return refs
  }

  // 3. Check A1: Compose remember / mutableStateOf / derivedStateOf / produceState slots
  const composeCallRe = /\b(remember|rememberSaveable|mutableStateOf|derivedStateOf|produceState|rememberUpdatedState|compositionLocalOf|staticCompositionLocalOf)\b/g
  let cm
  while ((cm = composeCallRe.exec(stripped)) !== null) {
    const callName = cm[1]
    const callStart = cm.index
    if (enclosingRequiresApi(callStart) > minSdk) continue

    // Make sure this is an actual invocation (followed by optional <...>, optional (...), or {)
    let cursor = callStart + callName.length
    while (cursor < stripped.length && /\s/.test(stripped[cursor])) cursor++

    let typeArgSlice = ''
    let typeArgOffset = cursor
    if (stripped[cursor] === '<') {
      const closeAngle = findMatchingDelim(stripped, cursor, '<', '>')
      if (closeAngle < 0) continue
      typeArgSlice = stripped.slice(cursor + 1, closeAngle)
      typeArgOffset = cursor + 1
      cursor = closeAngle + 1
      while (cursor < stripped.length && /\s/.test(stripped[cursor])) cursor++
    }

    let argsEnd = cursor
    if (stripped[cursor] === '(') {
      const closeParen = findMatchingDelim(stripped, cursor, '(', ')')
      if (closeParen < 0) continue
      argsEnd = closeParen + 1
      cursor = argsEnd
      while (cursor < stripped.length && /\s/.test(stripped[cursor])) cursor++
    }

    let callEnd = argsEnd
    if (stripped[cursor] === '{') {
      const closeBrace = findMatchingDelim(stripped, cursor, '{', '}')
      if (closeBrace < 0) continue
      callEnd = closeBrace + 1
    } else if (argsEnd === callStart + callName.length) {
      continue // plain identifier, not a call
    }

    // Check preceding val/var explicit type annotation on the same declaration line
    const lineStart = stripped.lastIndexOf('\n', callStart) + 1
    const beforeCall = stripped.slice(lineStart, callStart)
    const explicitTypeMatch = beforeCall.match(/\b(?:val|var)\s+[A-Za-z_][A-Za-z0-9_]*\s*:\s*([^=]+?)\s*(?:=|by)\s*$/)
    const explicitTypeText = explicitTypeMatch ? explicitTypeMatch[1].trim() : null

    const bodySlice = stripped.slice(callStart, callEnd)
    const refsInCall = findHighApiRefsInSlice(bodySlice, callStart)
    const refsInExplicitType = explicitTypeText
      ? findHighApiRefsInSlice(explicitTypeText, lineStart + (explicitTypeMatch.index ?? 0))
      : []

    // Any high-API type in explicit var type or explicit type arg is always a violation
    for (const ref of [...refsInExplicitType, ...(typeArgSlice ? findHighApiRefsInSlice(typeArgSlice, typeArgOffset) : [])]) {
      violations.push({
        layer: 'source',
        rule: 'compose-state-high-api-type',
        file: filePath,
        line: offsetToLine(lineStarts, ref.offset),
        requiredApi: ref.since,
        message: `${callName} holds API ${ref.since} type '${ref.fullName}' outside @RequiresApi(${ref.since}); Kotlin emits an unguarded check-cast that crashes on API ${minSdk}..${ref.since - 1}.`,
      })
    }

    // Any direct high-API Android class or @RequiresApi class inside remember/state lambda body
    // (or @RequiresApi object without an explicit API-safe type annotation on val/var) is a violation
    const seen = new Set()
    for (const ref of refsInCall) {
      if (ref.isObject && explicitTypeText && refsInExplicitType.length === 0) continue
      const key = `${ref.fullName}@${offsetToLine(lineStarts, ref.offset)}`
      if (seen.has(key)) continue
      seen.add(key)
      violations.push({
        layer: 'source',
        rule: 'compose-remember-high-api-leak',
        file: filePath,
        line: offsetToLine(lineStarts, ref.offset),
        requiredApi: ref.since,
        message: `${callName} references API ${ref.since} symbol '${ref.fullName}' directly; Kotlin type inference can emit an unguarded check-cast outside SDK_INT >= ${ref.since}. Isolate behind an @RequiresApi(${ref.since}) factory helper returning an API-${minSdk}-safe interface/type.`,
      })
    }
  }

  // 4. Check A2 & A3: Non-@RequiresApi function/class declarations & missing/insufficient SDK_INT guards
  // Scan all functions in the file that are NOT inside an @RequiresApi(>minSdk) span
  const funRe = /\bfun\s+(?:<[^>]+>\s*)?(?:[A-Za-z0-9_.]+\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(/g
  let fnm
  while ((fnm = funRe.exec(stripped)) !== null) {
    const funStart = fnm.index
    const funName = fnm[1]
    const encApi = enclosingRequiresApi(funStart)
    const openParen = stripped.indexOf('(', funStart)
    const closeParen = findMatchingDelim(stripped, openParen, '(', ')')
    if (closeParen < 0) continue

    // Find body start ('{' or '=') and end
    let bodyMarker = closeParen + 1
    while (bodyMarker < stripped.length && stripped[bodyMarker] !== '{' && stripped[bodyMarker] !== '=' && stripped[bodyMarker] !== '\n') {
      bodyMarker++
    }
    // Signature may span multiple lines before '{' or '='
    let sigEnd = closeParen + 1
    let depthP = 0
    while (sigEnd < stripped.length) {
      const ch = stripped[sigEnd]
      if (ch === '(') depthP++
      else if (ch === ')') depthP = Math.max(0, depthP - 1)
      else if (depthP === 0 && (ch === '{' || ch === '=')) break
      else if (depthP === 0 && ch === '\n') {
        const nextLine = stripped.slice(sigEnd + 1)
        if (/^\s*(?:@|private\b|internal\b|public\b|protected\b|override\b|suspend\b|fun\b|val\b|var\b|class\b|object\b|interface\b|\})/.test(nextLine)) {
          break // abstract/interface method without body
        }
      }
      sigEnd++
    }

    const sigSlice = stripped.slice(funStart, sigEnd)
    for (const ref of findHighApiRefsInSlice(sigSlice, funStart)) {
      if (ref.since > encApi) {
        violations.push({
          layer: 'source',
          rule: 'unguarded-signature-high-api',
          file: filePath,
          line: offsetToLine(lineStarts, ref.offset),
          requiredApi: ref.since,
          message: `Function '${funName}' signature references API ${ref.since} type '${ref.fullName}' without @RequiresApi(${ref.since}).`,
        })
      }
    }

    if (stripped[sigEnd] !== '{' && stripped[sigEnd] !== '=') continue
    const funEnd = findDeclarationEnd(stripped, sigEnd)
    const bodySlice = stripped.slice(sigEnd, funEnd)
    const bodyRefs = findHighApiRefsInSlice(bodySlice, sigEnd)
    if (bodyRefs.length === 0) continue

    const guards = findTopLevelSdkGuards(bodySlice)
    const maxGuardApi = guards.reduce((mx, g) => Math.max(mx, g.effectiveMinApi), minSdk)

    for (const ref of bodyRefs) {
      // Skip references inside nested @RequiresApi declarations
      const refEncApi = enclosingRequiresApi(ref.offset)
      if (ref.since <= refEncApi) continue
      if (maxGuardApi < ref.since) {
        violations.push({
          layer: 'source',
          rule: 'missing-sdk-int-guard',
          file: filePath,
          line: offsetToLine(lineStarts, ref.offset),
          requiredApi: ref.since,
          message: `Function '${funName}' references API ${ref.since} symbol '${ref.fullName}' without an SDK_INT >= ${ref.since} guard (highest guard found: ${maxGuardApi}).`,
        })
      }
    }
  }

  // 5. Check A4: Non-@RequiresApi property type annotations and class/interface supertype headers
  const propRe = /\b(?:val|var)\s+[A-Za-z_][A-Za-z0-9_]*\s*:\s*([^=\n{]+)/g
  let pm
  while ((pm = propRe.exec(stripped)) !== null) {
    const encApi = enclosingRequiresApi(pm.index)
    const typeOff = pm.index + pm[0].indexOf(pm[1])
    for (const ref of findHighApiRefsInSlice(pm[1], typeOff)) {
      if (ref.since > encApi) {
        violations.push({
          layer: 'source',
          rule: 'unguarded-property-high-api',
          file: filePath,
          line: offsetToLine(lineStarts, ref.offset),
          requiredApi: ref.since,
          message: `Property type references API ${ref.since} type '${ref.fullName}' outside @RequiresApi(${ref.since}).`,
        })
      }
    }
  }

  const classHeaderRe = /\b(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)[^{]*?:\s*([^{]+)/g
  let chm
  while ((chm = classHeaderRe.exec(stripped)) !== null) {
    const encApi = enclosingRequiresApi(chm.index)
    const superOff = chm.index + chm[0].lastIndexOf(chm[2])
    for (const ref of findHighApiRefsInSlice(chm[2], superOff)) {
      if (ref.since > encApi) {
        violations.push({
          layer: 'source',
          rule: 'unguarded-supertype-high-api',
          file: filePath,
          line: offsetToLine(lineStarts, ref.offset),
          requiredApi: ref.since,
          message: `Type '${chm[1]}' extends/implements API ${ref.since} type '${ref.fullName}' without @RequiresApi(${ref.since}).`,
        })
      }
    }
  }

  // Deduplicate identical violations
  const unique = []
  const seenKey = new Set()
  for (const v of violations) {
    const k = `${v.rule}|${v.file}|${v.line}|${v.message}`
    if (!seenKey.has(k)) {
      seenKey.add(k)
      unique.push(v)
    }
  }
  return unique
}

function walkKotlinFiles(dir) {
  const out = []
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name)
    if (entry.isDirectory()) out.push(...walkKotlinFiles(full))
    else if (entry.name.endsWith('.kt')) out.push(full)
  }
  return out.sort()
}

export function verifySourceDirectory(srcDir, options = {}) {
  const minSdk = options.minSdk ?? 26
  const apiDb = options.apiDb ?? createBuiltinApiDb()
  const dotHighApiClasses = apiDb.getDotHighApiClasses(minSdk)
  const files = walkKotlinFiles(srcDir)
  const violations = []
  for (const file of files) {
    const rel = options.repoRoot ? relative(options.repoRoot, file).replace(/\\/g, '/') : file
    const content = readFileSync(file, 'utf8')
    violations.push(...verifySourceText(rel, content, { minSdk, dotHighApiClasses }))
  }
  return { filesChecked: files.length, violations }
}

// ============================================================================
// Layer B: Compiled APK DEX + R8 mapping.txt CFG Reachability Verifier
// ============================================================================

export function parseMappingTxt(text) {
  const obfToOrigClass = new Map()
  let start = 0
  const len = text.length
  while (start < len) {
    let end = text.indexOf('\n', start)
    if (end < 0) end = len
    const ch = text.charCodeAt(start)
    // Only top-level class mapping lines (non-indented, non-comment, non-empty)
    if (ch !== 32 && ch !== 9 && ch !== 35 && ch !== 13 && ch !== 10) {
      const lineEnd = end > start && text.charCodeAt(end - 1) === 13 ? end - 1 : end
      const arrow = text.indexOf(' -> ', start)
      if (arrow > start && arrow < lineEnd && text.charCodeAt(lineEnd - 1) === 58) {
        const orig = text.slice(start, arrow)
        const obf = text.slice(arrow + 4, lineEnd - 1)
        obfToOrigClass.set(`L${obf.replace(/\./g, '/')};`, orig)
      }
    }
    start = end + 1
  }
  return { obfToOrigClass }
}

export function readDexEntriesFromApk(buf) {
  let eocd = -1
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 65557); i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocd = i
      break
    }
  }
  if (eocd < 0) throw new Error('Invalid APK/ZIP archive: EOCD signature not found')

  const cdCount = buf.readUInt16LE(eocd + 10)
  const cdOffset = buf.readUInt32LE(eocd + 16)
  const entries = new Map()
  let off = cdOffset

  for (let i = 0; i < cdCount; i++) {
    if (buf.readUInt32LE(off) !== 0x02014b50) {
      throw new Error(`Invalid ZIP central directory header at offset ${off}`)
    }
    const method = buf.readUInt16LE(off + 10)
    const compSize = buf.readUInt32LE(off + 20)
    const nameLen = buf.readUInt16LE(off + 28)
    const extraLen = buf.readUInt16LE(off + 30)
    const commentLen = buf.readUInt16LE(off + 32)
    const localOff = buf.readUInt32LE(off + 42)
    const name = buf.subarray(off + 46, off + 46 + nameLen).toString('utf8')
    off += 46 + nameLen + extraLen + commentLen

    if (/^classes\d*\.dex$/.test(name)) {
      if (buf.readUInt32LE(localOff) !== 0x04034b50) {
        throw new Error(`Invalid ZIP local header for ${name} at offset ${localOff}`)
      }
      const lNameLen = buf.readUInt16LE(localOff + 26)
      const lExtraLen = buf.readUInt16LE(localOff + 28)
      const dataOff = localOff + 30 + lNameLen + lExtraLen
      const comp = buf.subarray(dataOff, dataOff + compSize)
      if (method === 0) entries.set(name, comp)
      else if (method === 8) entries.set(name, inflateRawSync(comp))
      else throw new Error(`Unsupported ZIP compression method ${method} for ${name}`)
    }
  }
  if (entries.size === 0) throw new Error('No classes*.dex entries found inside APK')
  return entries
}

function readUleb128(buf, pos) {
  let result = 0
  let shift = 0
  while (true) {
    const b = buf[pos.off++]
    result |= (b & 0x7f) << shift
    if ((b & 0x80) === 0) break
    shift += 7
  }
  return result
}

function readSleb128(buf, pos) {
  let result = 0
  let shift = 0
  let b
  do {
    b = buf[pos.off++]
    result |= (b & 0x7f) << shift
    shift += 7
  } while (b & 0x80)
  if (shift < 32 && (b & 0x40)) result |= -(1 << shift)
  return result
}

export function parseDexBuffer(buf) {
  if (buf.length < 112 || buf.subarray(0, 4).toString('ascii') !== 'dex\n') {
    throw new Error('Invalid DEX buffer: missing dex\\n magic')
  }
  const sSz = buf.readUInt32LE(56), sOff = buf.readUInt32LE(60)
  const tSz = buf.readUInt32LE(64), tOff = buf.readUInt32LE(68)
  const pSz = buf.readUInt32LE(72), pOff = buf.readUInt32LE(76)
  const fSz = buf.readUInt32LE(80), fOff = buf.readUInt32LE(84)
  const mSz = buf.readUInt32LE(88), mOff = buf.readUInt32LE(92)
  const cSz = buf.readUInt32LE(96), cOff = buf.readUInt32LE(100)

  const strings = new Array(sSz)
  for (let i = 0; i < sSz; i++) {
    const pos = { off: buf.readUInt32LE(sOff + i * 4) }
    readUleb128(buf, pos)
    let end = pos.off
    while (buf[end] !== 0) end++
    strings[i] = buf.subarray(pos.off, end).toString('utf8')
  }

  const types = new Array(tSz)
  for (let i = 0; i < tSz; i++) types[i] = strings[buf.readUInt32LE(tOff + i * 4)]

  const protos = new Array(pSz)
  for (let i = 0; i < pSz; i++) {
    const off = pOff + i * 12
    const ret = types[buf.readUInt32LE(off + 4)]
    const po = buf.readUInt32LE(off + 8)
    const params = []
    if (po !== 0) {
      const sz = buf.readUInt32LE(po)
      for (let j = 0; j < sz; j++) params.push(types[buf.readUInt16LE(po + 4 + j * 2)])
    }
    protos[i] = { ret, params, sig: `(${params.join('')})${ret}` }
  }

  const fields = new Array(fSz)
  for (let i = 0; i < fSz; i++) {
    const off = fOff + i * 8
    fields[i] = {
      cls: types[buf.readUInt16LE(off)],
      type: types[buf.readUInt16LE(off + 2)],
      name: strings[buf.readUInt32LE(off + 4)],
    }
  }

  const methods = new Array(mSz)
  for (let i = 0; i < mSz; i++) {
    const off = mOff + i * 8
    const proto = protos[buf.readUInt16LE(off + 2)]
    const name = strings[buf.readUInt32LE(off + 4)]
    methods[i] = {
      cls: types[buf.readUInt16LE(off)],
      proto,
      name,
      sig: `${name}${proto.sig}`,
    }
  }

  const classDefs = new Array(cSz)
  for (let i = 0; i < cSz; i++) {
    const off = cOff + i * 32
    const clsDesc = types[buf.readUInt32LE(off)]
    const accessFlags = buf.readUInt32LE(off + 4)
    const superIdx = buf.readUInt32LE(off + 8)
    const superDesc = superIdx !== 0xffffffff ? types[superIdx] : null
    const interfacesOff = buf.readUInt32LE(off + 12)
    const interfaces = []
    if (interfacesOff !== 0) {
      const iSz = buf.readUInt32LE(interfacesOff)
      for (let j = 0; j < iSz; j++) interfaces.push(types[buf.readUInt16LE(interfacesOff + 4 + j * 2)])
    }
    const classDataOff = buf.readUInt32LE(off + 24)
    const staticFields = []
    const instanceFields = []
    const directMethods = []
    const virtualMethods = []

    if (classDataOff !== 0) {
      const pos = { off: classDataOff }
      const sfCount = readUleb128(buf, pos)
      const ifCount = readUleb128(buf, pos)
      const dmCount = readUleb128(buf, pos)
      const vmCount = readUleb128(buf, pos)

      let fIdx = 0
      for (let j = 0; j < sfCount; j++) {
        fIdx += readUleb128(buf, pos)
        const flags = readUleb128(buf, pos)
        staticFields.push({ field: fields[fIdx], accessFlags: flags })
      }
      fIdx = 0
      for (let j = 0; j < ifCount; j++) {
        fIdx += readUleb128(buf, pos)
        const flags = readUleb128(buf, pos)
        instanceFields.push({ field: fields[fIdx], accessFlags: flags })
      }
      let mIdx = 0
      for (let j = 0; j < dmCount; j++) {
        mIdx += readUleb128(buf, pos)
        const flags = readUleb128(buf, pos)
        const codeOff = readUleb128(buf, pos)
        directMethods.push({ method: methods[mIdx], accessFlags: flags, codeOff, isDirect: true })
      }
      mIdx = 0
      for (let j = 0; j < vmCount; j++) {
        mIdx += readUleb128(buf, pos)
        const flags = readUleb128(buf, pos)
        const codeOff = readUleb128(buf, pos)
        virtualMethods.push({ method: methods[mIdx], accessFlags: flags, codeOff, isDirect: false })
      }
    }

    classDefs[i] = {
      clsDesc,
      accessFlags,
      superDesc,
      interfaces,
      staticFields,
      instanceFields,
      directMethods,
      virtualMethods,
    }
  }

  return { buf, strings, types, protos, fields, methods, classDefs }
}

// Dalvik bytecode instruction length in 16-bit code units (DEX formats 0x00..0xff)
function getDalvikInsnLen(buf, byteOff, u0) {
  const op = u0 & 0xff
  if (op === 0x00) {
    const hi = (u0 >> 8) & 0xff
    if (hi === 0x01) return buf.readUInt16LE(byteOff + 2) * 2 + 4
    if (hi === 0x02) return buf.readUInt16LE(byteOff + 2) * 4 + 2
    if (hi === 0x03) {
      const ew = buf.readUInt16LE(byteOff + 2)
      const sz = buf.readUInt32LE(byteOff + 4)
      return Math.floor((sz * ew + 1) / 2) + 4
    }
    return 1
  }
  if (op === 0x18) return 5
  if (op === 0xfa || op === 0xfb) return 4
  if (
    op === 0x01 || op === 0x04 || op === 0x07 ||
    (op >= 0x0a && op <= 0x12) ||
    op === 0x1d || op === 0x1e || op === 0x21 || op === 0x27 || op === 0x28 ||
    (op >= 0x3e && op <= 0x43) ||
    (op >= 0x7b && op <= 0x8f) ||
    (op >= 0xb0 && op <= 0xcf)
  ) return 1
  if (
    op === 0x02 || op === 0x05 || op === 0x08 ||
    op === 0x13 || op === 0x15 || op === 0x16 || op === 0x19 || op === 0x1a || op === 0x1c ||
    op === 0x1f || op === 0x20 || op === 0x22 || op === 0x23 || op === 0x29 ||
    (op >= 0x2d && op <= 0x3d) ||
    (op >= 0x44 && op <= 0x6d) ||
    (op >= 0x90 && op <= 0xaf) ||
    (op >= 0xd0 && op <= 0xe2) ||
    op === 0xfe || op === 0xff
  ) return 2
  if (
    op === 0x03 || op === 0x06 || op === 0x09 ||
    op === 0x14 || op === 0x17 || op === 0x1b ||
    op === 0x24 || op === 0x25 || op === 0x26 ||
    op === 0x2a || op === 0x2b || op === 0x2c ||
    (op >= 0x6e && op <= 0x72) ||
    (op >= 0x74 && op <= 0x78) ||
    op === 0xfc || op === 0xfd
  ) return 3
  return 1
}

function isTypeRefOp(op) {
  return op === 0x1c || op === 0x1f || op === 0x20 || op === 0x22 || op === 0x23 || op === 0x24 || op === 0x25
}

function isInvokeOp(op) {
  return (op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)
}

function isFieldOp(op) {
  return op >= 0x52 && op <= 0x6d
}

const WIDE_DEST_OPS = new Set([
  0x04, 0x05, 0x06, // move-wide*
  0x0b, // move-result-wide
  0x16, 0x17, 0x18, 0x19, // const-wide*
  0x45, // aget-wide
  0x53, // iget-wide
  0x61, // sget-wide
  0x7d, 0x7e, 0x80, 0x81, 0x83, 0x85, 0x86, 0x89, 0x8b, 0x8c, // wide unary/cast
  0x9b, 0x9c, 0x9d, 0x9e, 0x9f, 0xa0, 0xa1, 0xa2, 0xa3, 0xa4, 0xa5, // binop long
  0xab, 0xac, 0xad, 0xae, 0xaf, // binop double
  0xbb, 0xbc, 0xbd, 0xbe, 0xbf, 0xc0, 0xc1, 0xc2, 0xc3, 0xc4, 0xc5, // binop/2addr long
  0xcb, 0xcc, 0xcd, 0xce, 0xcf, // binop/2addr double
])

function decodeCodeItem(dex, codeOff) {
  const { buf } = dex
  const triesSize = buf.readUInt16LE(codeOff + 6)
  const insnsSize = buf.readUInt32LE(codeOff + 12)
  const st = codeOff + 16
  const insns = new Map()
  let u = 0
  while (u < insnsSize) {
    const bo = st + u * 2
    const u0 = buf.readUInt16LE(bo)
    const op = u0 & 0xff
    const len = getDalvikInsnLen(buf, bo, u0)
    insns.set(u, { pc: u, bo, u0, op, len })
    u += len
  }

  const handlers = []
  if (triesSize > 0) {
    let off = st + insnsSize * 2
    if (insnsSize % 2 === 1) off += 2
    const triesOff = off
    const handlersBase = triesOff + triesSize * 8
    for (let t = 0; t < triesSize; t++) {
      const startAddr = buf.readUInt32LE(triesOff + t * 8)
      const insnCount = buf.readUInt16LE(triesOff + t * 8 + 4)
      const handlerOff = buf.readUInt16LE(triesOff + t * 8 + 6)
      const pos = { off: handlersBase + handlerOff }
      const size = readSleb128(buf, pos)
      const targets = []
      for (let h = 0; h < Math.abs(size); h++) {
        readUleb128(buf, pos) // type_idx
        targets.push(readUleb128(buf, pos))
      }
      if (size <= 0) targets.push(readUleb128(buf, pos))
      handlers.push({ start: startAddr, end: startAddr + insnCount, targets })
    }
  }
  return { insns, handlers }
}

function analyzeReachabilityAtApi(dex, decoded, simApi, sdkExtMethods) {
  const { buf } = dex
  const { insns, handlers } = decoded
  const states = new Map()
  const queue = [0]
  states.set(0, new Map())
  let qi = 0

  function mergeInto(targetPc, nextState) {
    if (!insns.has(targetPc)) return
    const existing = states.get(targetPc)
    if (!existing) {
      states.set(targetPc, new Map(nextState))
      queue.push(targetPc)
      return
    }
    let changed = false
    for (const [k, v] of existing) {
      if (!nextState.has(k) || nextState.get(k) !== v) {
        existing.delete(k)
        changed = true
      }
    }
    if (changed) queue.push(targetPc)
  }

  const getConst = (st, reg) => {
    const v = st.get(reg)
    return v !== undefined ? v : null
  }
  const setReg = (st, reg, val) => {
    if (val === null || val === undefined) st.delete(reg)
    else st.set(reg, val)
  }

  while (qi < queue.length) {
    const pc = queue[qi++]
    const insn = insns.get(pc)
    if (!insn) continue
    const st = new Map(states.get(pc))
    const { bo, u0, op, len } = insn
    const nextPc = pc + len

    for (const h of handlers) {
      if (pc >= h.start && pc < h.end) {
        for (const t of h.targets) mergeInto(t, st)
      }
    }

    if (isInvokeOp(op)) {
      const tm = dex.methods[buf.readUInt16LE(bo + 2)]
      setReg(st, -1, sdkExtMethods.has(`${tm.cls}->${tm.sig}`) ? 0 : null)
    } else if (op === 0x0a) {
      setReg(st, (u0 >> 8) & 0xff, getConst(st, -1))
      setReg(st, -1, null)
    } else if (op === 0x01 || op === 0x07) {
      setReg(st, (u0 >> 8) & 0xf, getConst(st, (u0 >> 12) & 0xf))
    } else if (op === 0x02 || op === 0x08) {
      setReg(st, (u0 >> 8) & 0xff, getConst(st, buf.readUInt16LE(bo + 2)))
    } else if (op === 0x03 || op === 0x09) {
      setReg(st, buf.readUInt16LE(bo + 2), getConst(st, buf.readUInt16LE(bo + 4)))
    } else if (op === 0x12) {
      let b = (u0 >> 12) & 0xf
      if (b >= 8) b -= 16
      setReg(st, (u0 >> 8) & 0xf, b)
    } else if (op === 0x13) {
      setReg(st, (u0 >> 8) & 0xff, buf.readInt16LE(bo + 2))
    } else if (op === 0x14) {
      setReg(st, (u0 >> 8) & 0xff, buf.readInt32LE(bo + 2))
    } else if (op === 0x15) {
      setReg(st, (u0 >> 8) & 0xff, buf.readInt16LE(bo + 2) << 16)
    } else if (op === 0x60) {
      const a = (u0 >> 8) & 0xff
      const f = dex.fields[buf.readUInt16LE(bo + 2)]
      setReg(st, a, f.cls === 'Landroid/os/Build$VERSION;' && f.name === 'SDK_INT' ? simApi : null)
    } else if (op === 0x04 || op === 0x05 || op === 0x06) {
      const a = op === 0x04 ? ((u0 >> 8) & 0xf) : op === 0x05 ? ((u0 >> 8) & 0xff) : buf.readUInt16LE(bo + 2)
      setReg(st, a, null)
      setReg(st, a + 1, null)
    } else if (
      (op >= 0x0b && op <= 0x0d) || (op >= 0x16 && op <= 0x1d) ||
      op === 0x20 || op === 0x21 || op === 0x22 || op === 0x23 ||
      (op >= 0x2d && op <= 0x31) || (op >= 0x44 && op <= 0x4a) ||
      (op >= 0x52 && op <= 0x58) || (op >= 0x61 && op <= 0x66) ||
      (op >= 0x7b && op <= 0xcf) || (op >= 0xd0 && op <= 0xe2) ||
      op === 0xfe || op === 0xff
    ) {
      const a = (
        op === 0x20 || op === 0x21 || op === 0x23 ||
        (op >= 0x52 && op <= 0x58) ||
        (op >= 0x7b && op <= 0x8f) ||
        (op >= 0xb0 && op <= 0xcf) ||
        (op >= 0xd0 && op <= 0xd7)
      ) ? ((u0 >> 8) & 0xf) : ((u0 >> 8) & 0xff)
      setReg(st, a, null)
      if (WIDE_DEST_OPS.has(op)) setReg(st, a + 1, null)
    }

    if (op === 0x0e || op === 0x0f || op === 0x10 || op === 0x11 || op === 0x27) continue
    if (op === 0x28) { mergeInto(pc + buf.readInt8(bo + 1), st); continue }
    if (op === 0x29) { mergeInto(pc + buf.readInt16LE(bo + 2), st); continue }
    if (op === 0x2a) { mergeInto(pc + buf.readInt32LE(bo + 2), st); continue }
    if (op === 0x2b || op === 0x2c) {
      const pInsn = insns.get(pc + buf.readInt32LE(bo + 2))
      if (pInsn) {
        const pBo = pInsn.bo
        const size = buf.readUInt16LE(pBo + 2)
        if (op === 0x2b) {
          for (let k = 0; k < size; k++) mergeInto(pc + buf.readInt32LE(pBo + 8 + k * 4), st)
        } else {
          for (let k = 0; k < size; k++) mergeInto(pc + buf.readInt32LE(pBo + 4 + size * 4 + k * 4), st)
        }
      }
      mergeInto(nextPc, st)
      continue
    }
    if (op >= 0x32 && op <= 0x37) {
      const a = (u0 >> 8) & 0xf
      const b = (u0 >> 12) & 0xf
      const targetPc = pc + buf.readInt16LE(bo + 2)
      const va = getConst(st, a)
      const vb = getConst(st, b)
      let takeBranch = true
      let takeFall = true
      if (va !== null && vb !== null) {
        const cond =
          op === 0x32 ? va === vb :
          op === 0x33 ? va !== vb :
          op === 0x34 ? va < vb :
          op === 0x35 ? va >= vb :
          op === 0x36 ? va > vb : va <= vb
        takeBranch = cond
        takeFall = !cond
      }
      if (takeBranch) mergeInto(targetPc, st)
      if (takeFall) mergeInto(nextPc, st)
      continue
    }
    if (op >= 0x38 && op <= 0x3d) {
      const a = (u0 >> 8) & 0xff
      const targetPc = pc + buf.readInt16LE(bo + 2)
      const va = getConst(st, a)
      let takeBranch = true
      let takeFall = true
      if (va !== null) {
        const cond =
          op === 0x38 ? va === 0 :
          op === 0x39 ? va !== 0 :
          op === 0x3a ? va < 0 :
          op === 0x3b ? va >= 0 :
          op === 0x3c ? va > 0 : va <= 0
        takeBranch = cond
        takeFall = !cond
      }
      if (takeBranch) mergeInto(targetPc, st)
      if (takeFall) mergeInto(nextPc, st)
      continue
    }
    mergeInto(nextPc, st)
  }

  return states
}

function descriptorToDot(desc) {
  if (desc.startsWith('L') && desc.endsWith(';')) return desc.slice(1, -1).replace(/\//g, '.')
  return desc
}

function isAppClass(origCls, clsDesc, appPackagePrefix) {
  const slashPrefix = `L${appPackagePrefix.replace(/\./g, '/')}/`
  return origCls.startsWith(`${appPackagePrefix}.`) || clsDesc.startsWith(slashPrefix)
}

export function verifyApkBuffers(dexEntries, options = {}) {
  const minSdk = options.minSdk ?? 26
  const compileSdk = options.compileSdk ?? 35
  const appPackagePrefix = options.appPackagePrefix ?? 'com.hacrubin.hacbox'
  const apiDb = options.apiDb ?? createBuiltinApiDb()
  const obfToOrigClass = options.obfToOrigClass ?? new Map()

  const parsedDexes = []
  for (const [dexName, buf] of dexEntries) {
    parsedDexes.push({ dexName, dex: parseDexBuffer(buf) })
  }

  const outlineMethodApi = new Map() // "Lcls;->sig" -> { api, reason }
  const sdkExtMethods = new Set(['Landroid/os/ext/SdkExtensions;->getExtensionVersion(I)I'])
  const appClassStructApi = new Map() // clsDesc -> { api, why, orig }

  // Pass 1: Index all ExternalSyntheticApiModelOutline methods and structural API requirements of app classes
  for (const { dex } of parsedDexes) {
    for (const cdef of dex.classDefs) {
      const orig = obfToOrigClass.get(cdef.clsDesc) || descriptorToDot(cdef.clsDesc)
      if (orig.includes('ExternalSyntheticApiModelOutline')) {
        for (const mdef of [...cdef.directMethods, ...cdef.virtualMethods]) {
          const m = mdef.method
          let reqApi = Math.max(
            apiDb.lookupTypeSince(m.proto.ret),
            ...m.proto.params.map(p => apiDb.lookupTypeSince(p)),
          )
          let reason = reqApi > minSdk ? `proto(${m.proto.sig})` : ''
          if (mdef.codeOff !== 0) {
            const { insns } = decodeCodeItem(dex, mdef.codeOff)
            for (const insn of insns.values()) {
              const { bo, op, len } = insn
              if (len < 2) continue
              const idx = dex.buf.readUInt16LE(bo + 2)
              if (isTypeRefOp(op)) {
                const t = dex.types[idx]
                const s = apiDb.lookupTypeSince(t)
                if (s > reqApi) { reqApi = s; reason = `op_0x${op.toString(16)} ${t}` }
              } else if (isInvokeOp(op)) {
                const tm = dex.methods[idx]
                if (tm.cls === 'Landroid/os/ext/SdkExtensions;' && tm.name === 'getExtensionVersion') {
                  sdkExtMethods.add(`${m.cls}->${m.sig}`)
                }
                const s = Math.max(apiDb.lookupTypeSince(tm.cls), apiDb.lookupMethodSince(tm.cls, tm.sig))
                if (s > reqApi) { reqApi = s; reason = `call ${tm.cls}->${tm.sig}` }
              } else if (isFieldOp(op)) {
                const tf = dex.fields[idx]
                const s = Math.max(apiDb.lookupTypeSince(tf.cls), apiDb.lookupFieldSince(tf.cls, tf.name))
                if (s > reqApi) { reqApi = s; reason = `field ${tf.cls}->${tf.name}` }
              }
            }
          }
          if (reqApi > minSdk) {
            outlineMethodApi.set(`${m.cls}->${m.sig}`, { api: reqApi, reason })
          }
        }
        continue
      }

      if (!isAppClass(orig, cdef.clsDesc, appPackagePrefix)) continue
      let req = 1
      let why = ''
      if (cdef.superDesc) {
        const s = apiDb.lookupTypeSince(cdef.superDesc)
        if (s > req) { req = s; why = `extends ${cdef.superDesc}` }
      }
      for (const iface of cdef.interfaces) {
        const s = apiDb.lookupTypeSince(iface)
        if (s > req) { req = s; why = `implements ${iface}` }
      }
      for (const fdef of [...cdef.staticFields, ...cdef.instanceFields]) {
        const s = apiDb.lookupTypeSince(fdef.field.type)
        if (s > req) { req = s; why = `field ${fdef.field.name}:${fdef.field.type}` }
      }
      for (const mdef of [...cdef.directMethods, ...cdef.virtualMethods]) {
        const m = mdef.method
        const rs = apiDb.lookupTypeSince(m.proto.ret)
        if (rs > req) { req = rs; why = `ret ${m.name}:${m.proto.ret}` }
        for (const p of m.proto.params) {
          const ps = apiDb.lookupTypeSince(p)
          if (ps > req) { req = ps; why = `param ${m.name}:${p}` }
        }
      }
      if (req > minSdk) {
        appClassStructApi.set(cdef.clsDesc, { api: req, why, orig })
      }
    }
  }

  // Pass 2: Collect all app methods, direct high-API ops inside each method, and raw cross-references
  // so isolated @RequiresApi helpers (whose annotations were stripped by R8) can be verified via
  // inter-procedural caller reachability instead of trusting annotations or causing false positives.
  const appMethodRecords = new Map() // methodKey ("Lcls;->sig") -> record
  const appClassRefs = new Map() // targetClsDesc -> Array<{ callerKey, pc }>
  const appMethodCallers = new Map() // targetMethodKey -> Array<{ callerKey, pc }>
  const appClassSet = new Set()

  for (const { dex } of parsedDexes) {
    for (const cdef of dex.classDefs) {
      const orig = obfToOrigClass.get(cdef.clsDesc) || descriptorToDot(cdef.clsDesc)
      if (!isAppClass(orig, cdef.clsDesc, appPackagePrefix)) continue
      if (orig.includes('ExternalSyntheticApiModelOutline')) continue
      appClassSet.add(cdef.clsDesc)
    }
  }

  let methodsScanned = 0
  let methodsWithHighApi = 0

  for (const { dexName, dex } of parsedDexes) {
    const typeReqApi = dex.types.map(t => Math.max(apiDb.lookupTypeSince(t), appClassStructApi.get(t)?.api || 1))
    const fieldReqApi = dex.fields.map(f => Math.max(apiDb.lookupTypeSince(f.cls), apiDb.lookupFieldSince(f.cls, f.name)))
    const methodReqApi = dex.methods.map(m => {
      const o = outlineMethodApi.get(`${m.cls}->${m.sig}`)
      if (o) return o.api
      return Math.max(
        apiDb.lookupTypeSince(m.cls),
        appClassStructApi.get(m.cls)?.api || 1,
        apiDb.lookupMethodSince(m.cls, m.sig),
        apiDb.lookupTypeSince(m.proto.ret),
        ...m.proto.params.map(p => apiDb.lookupTypeSince(p)),
      )
    })

    for (const cdef of dex.classDefs) {
      const origCls = obfToOrigClass.get(cdef.clsDesc) || descriptorToDot(cdef.clsDesc)
      if (!isAppClass(origCls, cdef.clsDesc, appPackagePrefix)) continue
      if (origCls.includes('ExternalSyntheticApiModelOutline')) continue

      for (const mdef of [...cdef.directMethods, ...cdef.virtualMethods]) {
        if (mdef.codeOff === 0) continue
        methodsScanned++
        const m = mdef.method
        const methodKey = `${cdef.clsDesc}->${m.sig}`
        const highInsns = []
        let readsSdkInt = false

        // Fast zero-allocation instruction scan; only decode full CFG lazily when needed!
        const { buf } = dex
        const insnsSize = buf.readUInt32LE(mdef.codeOff + 12)
        const st = mdef.codeOff + 16
        let u = 0
        while (u < insnsSize) {
          const bo = st + u * 2
          const u0 = buf.readUInt16LE(bo)
          const op = u0 & 0xff
          const len = getDalvikInsnLen(buf, bo, u0)
          if (len >= 2) {
            const idx = buf.readUInt16LE(bo + 2)
            if (isTypeRefOp(op)) {
              const t = dex.types[idx]
              if (appClassSet.has(t) && t !== cdef.clsDesc) {
                if (!appClassRefs.has(t)) appClassRefs.set(t, [])
                appClassRefs.get(t).push({ callerKey: methodKey, pc: u })
              }
              const req = typeReqApi[idx]
              if (req > minSdk) {
                const appInfo = appClassStructApi.get(t)
                highInsns.push({
                  pc: u,
                  req,
                  op,
                  targetCls: t,
                  desc: appInfo ? `op_0x${op.toString(16)} ${appInfo.orig} [${appInfo.why}]` : `op_0x${op.toString(16)} ${t}`,
                })
              }
            } else if (isInvokeOp(op)) {
              const tm = dex.methods[idx]
              if (appClassSet.has(tm.cls)) {
                // A legacy wrapper can call an API-specific method in its own class.
                // Only cross-class calls introduce a new class reference.
                const targetMKey = `${tm.cls}->${tm.sig}`
                if (targetMKey !== methodKey) {
                  if (!appMethodCallers.has(targetMKey)) appMethodCallers.set(targetMKey, [])
                  appMethodCallers.get(targetMKey).push({ callerKey: methodKey, pc: u })
                }
                if (tm.cls !== cdef.clsDesc) {
                  if (!appClassRefs.has(tm.cls)) appClassRefs.set(tm.cls, [])
                  appClassRefs.get(tm.cls).push({ callerKey: methodKey, pc: u })
                }
              }
              const req = methodReqApi[idx]
              if (req > minSdk) {
                const o = outlineMethodApi.get(`${tm.cls}->${tm.sig}`)
                const appInfo = appClassStructApi.get(tm.cls)
                highInsns.push({
                  pc: u,
                  req,
                  op,
                  targetCls: tm.cls,
                  desc: o
                    ? `outline ${tm.cls}->${tm.name} (${o.reason})`
                    : `call ${appInfo ? appInfo.orig : tm.cls}->${tm.sig}`,
                })
              }
            } else if (isFieldOp(op)) {
              const tf = dex.fields[idx]
              if (op === 0x60 && tf.cls === 'Landroid/os/Build$VERSION;' && tf.name === 'SDK_INT') {
                readsSdkInt = true
              }
              if (appClassSet.has(tf.cls) && tf.cls !== cdef.clsDesc) {
                if (!appClassRefs.has(tf.cls)) appClassRefs.set(tf.cls, [])
                appClassRefs.get(tf.cls).push({ callerKey: methodKey, pc: u })
              }
              const req = fieldReqApi[idx]
              if (req > minSdk) {
                highInsns.push({
                  pc: u,
                  req,
                  op,
                  targetCls: tf.cls,
                  desc: `field ${tf.cls}->${tf.name}`,
                })
              }
            }
          }
          u += len
        }

        if (highInsns.length > 0) methodsWithHighApi++
        appMethodRecords.set(methodKey, {
          dexName,
          dex,
          clsDesc: cdef.clsDesc,
          origCls,
          method: m,
          isDirect: mdef.isDirect,
          readsSdkInt,
          codeOff: mdef.codeOff,
          decoded: null,
          highInsns,
          reachCache: new Map(),
        })
      }
    }
  }

  function getReachableAtApi(rec, simApi) {
    if (!rec.reachCache.has(simApi)) {
      if (!rec.decoded) rec.decoded = decodeCodeItem(rec.dex, rec.codeOff)
      rec.reachCache.set(simApi, analyzeReachabilityAtApi(rec.dex, rec.decoded, simApi, sdkExtMethods))
    }
    return rec.reachCache.get(simApi)
  }

  // Memoized inter-procedural isolation check: returns true iff EVERY external call/reference site
  // to an isolated helper class/method is provably unreachable below reqApi (or itself isolated).
  const isolationCache = new Map()
  function isStrictlyIsolatedForApi(clsDesc, methodKey, isDirect, reqApi, visiting = new Set()) {
    const cacheKey = `${clsDesc}|${methodKey}|${reqApi}`
    if (isolationCache.has(cacheKey)) return isolationCache.get(cacheKey)
    if (visiting.has(cacheKey)) return true // cycle strictly inside isolated helper cluster
    if (visiting.size > 8) return false
    visiting.add(cacheKey)

    const structInfo = appClassStructApi.get(clsDesc)
    const directCallers = appMethodCallers.get(methodKey) || []
    const clsRefs = appClassRefs.get(clsDesc) || []
    const refsToCheck = (structInfo || !isDirect || directCallers.length === 0) ? clsRefs : directCallers

    if (refsToCheck.length === 0) {
      visiting.delete(cacheKey)
      isolationCache.set(cacheKey, false)
      return false
    }

    // Group refs by callerKey so each caller is checked at most once per reqApi
    const pcsByCaller = new Map()
    for (const { callerKey, pc } of refsToCheck) {
      if (!pcsByCaller.has(callerKey)) pcsByCaller.set(callerKey, [])
      pcsByCaller.get(callerKey).push(pc)
    }

    let result = true
    for (const [callerKey, pcs] of pcsByCaller) {
      const callerRec = appMethodRecords.get(callerKey)
      if (!callerRec) { result = false; break }
      let reachableBelow = true
      if (callerRec.readsSdkInt) {
        reachableBelow = false
        for (let simApi = minSdk; simApi < reqApi; simApi++) {
          const reachable = getReachableAtApi(callerRec, simApi)
          if (pcs.some(pc => reachable.has(pc))) {
            reachableBelow = true
            break
          }
        }
      }
      if (reachableBelow) {
        if (!isStrictlyIsolatedForApi(callerRec.clsDesc, callerKey, callerRec.isDirect, reqApi, visiting)) {
          result = false
          break
        }
      }
    }
    visiting.delete(cacheKey)
    if (visiting.size === 0 || !result) {
      isolationCache.set(cacheKey, result)
    }
    return result
  }

  // Pass 3: Check reachability for simApi in [minSdk .. compileSdk - 1]
  const dedup = new Map()
  for (const [methodKey, rec] of appMethodRecords) {
    if (rec.highInsns.length === 0) continue

    for (let simApi = minSdk; simApi < compileSdk; simApi++) {
      const reachable = getReachableAtApi(rec, simApi)
      for (const h of rec.highInsns) {
        if (h.req <= simApi || !reachable.has(h.pc)) continue

        // Skip self-references inside an isolated @RequiresApi class/helper if ALL external refs are guarded
        if (isStrictlyIsolatedForApi(rec.clsDesc, methodKey, rec.isDirect, h.req)) continue

        const key = `${rec.origCls}.${rec.method.name}|${h.pc}|${h.desc}|${h.req}`
        if (!dedup.has(key)) {
          dedup.set(key, {
            layer: 'dex',
            rule: 'dex-reachable-high-api',
            dexName: rec.dexName,
            className: rec.origCls,
            methodName: rec.method.name,
            pc: h.pc,
            requiredApi: h.req,
            detail: h.desc,
            failingApis: [],
          })
        }
        dedup.get(key).failingApis.push(simApi)
      }
    }
  }

  const violations = [...dedup.values()].map(v => {
    const first = v.failingApis[0]
    const last = v.failingApis[v.failingApis.length - 1]
    const range = first === last ? `${first}` : `${first}..${last}`
    return {
      ...v,
      message: `[APIs ${range}] ${v.className}.${v.methodName} @pc=${v.pc} reaches ${v.detail} (requires API ${v.requiredApi})`,
    }
  })

  return {
    dexCount: parsedDexes.length,
    methodsScanned,
    methodsWithHighApi,
    violations,
  }
}

export function verifyApkCompatibility({
  apkPath,
  mappingPath = null,
  apiVersionsPath = null,
  requireApiVersions = false,
  minSdk = 26,
  compileSdk = 35,
  appPackagePrefix = 'com.hacrubin.hacbox',
}) {
  const resolvedApiXml = findApiVersionsXml(apiVersionsPath, compileSdk)
  if (requireApiVersions && !resolvedApiXml) {
    throw new Error('Android SDK api-versions.xml is required (--require-api-versions) but was not found via --api-versions or ANDROID_HOME.')
  }
  const apiDb = resolvedApiXml
    ? parseApiVersionsXml(readFileSync(resolvedApiXml, 'utf8'))
    : createBuiltinApiDb()
  if (mappingPath && !existsSync(mappingPath)) {
    throw new Error(`R8 mapping.txt not found at: ${mappingPath}`)
  }
  const mapping = mappingPath
    ? parseMappingTxt(readFileSync(mappingPath, 'utf8'))
    : { obfToOrigClass: new Map() }

  const rawBuf = readFileSync(apkPath)
  const dexEntries = apkPath.endsWith('.dex')
    ? new Map([['classes.dex', rawBuf]])
    : readDexEntriesFromApk(rawBuf)

  const result = verifyApkBuffers(dexEntries, {
    minSdk,
    compileSdk,
    appPackagePrefix,
    apiDb,
    obfToOrigClass: mapping.obfToOrigClass,
  })
  return {
    ...result,
    apkPath,
    mappingUsed: Boolean(mappingPath),
    apiVersionsUsed: resolvedApiXml || 'builtin-fallback',
  }
}

function parseCliArgs(argv) {
  const args = {
    source: false,
    srcDir: null,
    apkPath: null,
    mappingPath: null,
    apiVersionsPath: null,
    requireApiVersions: false,
    minSdk: null,
    compileSdk: null,
    appPackagePrefix: 'com.hacrubin.hacbox',
    repoRoot: process.cwd(),
  }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--source') args.source = true
    else if (a === '--src-dir') args.srcDir = argv[++i]
    else if (a === '--apk') args.apkPath = argv[++i]
    else if (a === '--mapping') args.mappingPath = argv[++i]
    else if (a === '--api-versions') args.apiVersionsPath = argv[++i]
    else if (a === '--require-api-versions') args.requireApiVersions = true
    else if (a === '--min-sdk') args.minSdk = Number(argv[++i])
    else if (a === '--compile-sdk') args.compileSdk = Number(argv[++i])
    else if (a === '--package') args.appPackagePrefix = argv[++i]
    else if (a === '--repo-root') args.repoRoot = resolve(argv[++i])
    else throw new Error(`Unknown argument: ${a}`)
  }
  if (!args.source && !args.apkPath) args.source = true
  return args
}

function main() {
  const args = parseCliArgs(process.argv.slice(2))
  const gradlePath = join(args.repoRoot, 'app', 'build.gradle.kts')
  const gradleText = existsSync(gradlePath) ? readFileSync(gradlePath, 'utf8') : ''
  const minSdk = args.minSdk ?? readMinSdkFromGradle(gradleText)
  const compileSdk = args.compileSdk ?? readCompileSdkFromGradle(gradleText)

  const resolvedApiXml = findApiVersionsXml(args.apiVersionsPath, compileSdk)
  if (args.requireApiVersions && !resolvedApiXml) {
    throw new Error('Android SDK api-versions.xml is required (--require-api-versions) but was not found via --api-versions or ANDROID_HOME.')
  }
  const apiDb = resolvedApiXml
    ? parseApiVersionsXml(readFileSync(resolvedApiXml, 'utf8'))
    : createBuiltinApiDb()

  const allViolations = []

  if (args.source) {
    const srcDir = args.srcDir
      ? resolve(args.repoRoot, args.srcDir)
      : join(args.repoRoot, 'app', 'src', 'main', 'java', 'com', 'hacrubin', 'hacbox')
    const srcRes = verifySourceDirectory(srcDir, { minSdk, apiDb, repoRoot: args.repoRoot })
    console.log(
      `[android-api-compat][source] minSdk=${minSdk} apiDb=${resolvedApiXml ? 'sdk-api-versions.xml' : 'builtin'} ` +
      `files=${srcRes.filesChecked} violations=${srcRes.violations.length}`,
    )
    allViolations.push(...srcRes.violations)
  }

  if (args.apkPath) {
    const apkPath = resolve(args.repoRoot, args.apkPath)
    const mappingPath = args.mappingPath ? resolve(args.repoRoot, args.mappingPath) : null
    if (!existsSync(apkPath) || !statSync(apkPath).isFile()) {
      throw new Error(`APK/DEX file not found: ${apkPath}`)
    }
    if (!resolvedApiXml) {
      console.warn('[android-api-compat][dex] WARNING: Android SDK api-versions.xml not found; using built-in high-API class subset.')
    }
    const dexRes = verifyApkCompatibility({
      apkPath,
      mappingPath,
      apiVersionsPath: resolvedApiXml,
      requireApiVersions: args.requireApiVersions,
      minSdk,
      compileSdk,
      appPackagePrefix: args.appPackagePrefix,
    })
    console.log(
      `[android-api-compat][dex] minSdk=${minSdk} compileSdk=${compileSdk} dexFiles=${dexRes.dexCount} ` +
      `methodsScanned=${dexRes.methodsScanned} highApiMethods=${dexRes.methodsWithHighApi} ` +
      `mapping=${dexRes.mappingUsed} violations=${dexRes.violations.length}`,
    )
    allViolations.push(...dexRes.violations)
  }

  if (allViolations.length > 0) {
    console.error(`\n[android-api-compat] FAILED with ${allViolations.length} low-API compatibility violation(s):`)
    for (const v of allViolations) {
      if (v.layer === 'source') {
        console.error(`  - [${v.rule}] ${v.file}:${v.line}: ${v.message}`)
      } else {
        console.error(`  - [${v.rule}] ${v.message}`)
      }
    }
    process.exit(1)
  }

  console.log('[android-api-compat] PASS: zero low-API compatibility violations detected.')
}

const isMain = process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url))
if (isMain) {
  try {
    main()
  } catch (err) {
    console.error(`[android-api-compat] ERROR: ${err.message}`)
    process.exit(1)
  }
}
