import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import {
  createBuiltinApiDb,
  parseApiVersionsXml,
  parseMappingTxt,
  readCompileSdkFromGradle,
  readMinSdkFromGradle,
  verifyApkBuffers,
  verifyApkCompatibility,
  verifySourceDirectory,
  verifySourceText,
} from './verify_android_api_compat.mjs'

const repoRoot = fileURLToPath(new URL('..', import.meta.url))

// ============================================================================
// Minimal spec-compliant DEX 035 builder for deterministic unit tests
// ============================================================================

function encodeUleb128(value) {
  const bytes = []
  let v = value >>> 0
  do {
    let b = v & 0x7f
    v >>>= 7
    if (v !== 0) b |= 0x80
    bytes.push(b)
  } while (v !== 0)
  return bytes
}

function align4(chunks) {
  const len = chunks.reduce((s, c) => s + c.length, 0)
  const pad = (4 - (len % 4)) % 4
  if (pad > 0) chunks.push(Buffer.alloc(pad))
  return len + pad
}

/**
 * Builds a minimal valid DEX 035 binary buffer for Layer B bytecode tests.
 * Spec: { classes: [{ desc, superDesc?, fields?: [{ name, type, isStatic? }], methods?: [{ name, params, ret, isDirect?, insns: Uint16Array | number[] }] }] }
 */
function buildSyntheticDex({ classes, extraTypes = [], extraFields = [], extraMethods = [] }) {
  const stringSet = new Set()
  const typeSet = new Set(['Ljava/lang/Object;', 'V'])
  const protoKeySet = new Map() // "(params)ret" -> { params, ret, shorty }
  const fieldKeySet = new Map() // "cls|name|type" -> { cls, name, type }
  const methodKeySet = new Map() // "cls|name|protoKey" -> { cls, name, protoKey }

  const addType = t => { typeSet.add(t); stringSet.add(t) }
  const shortyChar = t => (t.startsWith('L') || t.startsWith('[')) ? 'L' : t
  const addProto = (params, ret) => {
    addType(ret)
    for (const p of params) addType(p)
    const key = `(${params.join('')})${ret}`
    if (!protoKeySet.has(key)) {
      const shorty = shortyChar(ret) + params.map(shortyChar).join('')
      stringSet.add(shorty)
      protoKeySet.set(key, { params, ret, shorty })
    }
    return key
  }
  const addField = (cls, name, type) => {
    addType(cls); addType(type); stringSet.add(name)
    const key = `${cls}|${name}|${type}`
    if (!fieldKeySet.has(key)) fieldKeySet.set(key, { cls, name, type })
    return key
  }
  const addMethod = (cls, name, params, ret) => {
    addType(cls); stringSet.add(name)
    const protoKey = addProto(params, ret)
    const key = `${cls}|${name}|${protoKey}`
    if (!methodKeySet.has(key)) methodKeySet.set(key, { cls, name, protoKey })
    return key
  }

  for (const t of extraTypes) addType(t)
  for (const f of extraFields) addField(f.cls, f.name, f.type)
  for (const m of extraMethods) addMethod(m.cls, m.name, m.params, m.ret)

  for (const c of classes) {
    addType(c.desc)
    addType(c.superDesc || 'Ljava/lang/Object;')
    for (const f of c.fields || []) addField(c.desc, f.name, f.type)
    for (const m of c.methods || []) addMethod(c.desc, m.name, m.params, m.ret)
  }

  const strings = [...stringSet].sort()
  const stringIdx = new Map(strings.map((s, i) => [s, i]))
  const types = [...typeSet].sort((a, b) => stringIdx.get(a) - stringIdx.get(b))
  const typeIdx = new Map(types.map((t, i) => [t, i]))
  const protos = [...protoKeySet.entries()].map(([k, v]) => ({ key: k, ...v }))
  const protoIdx = new Map(protos.map((p, i) => [p.key, i]))
  const fields = [...fieldKeySet.entries()].map(([k, v]) => ({ key: k, ...v }))
  const fieldIdx = new Map(fields.map((f, i) => [f.key, i]))
  const methods = [...methodKeySet.entries()].map(([k, v]) => ({ key: k, ...v }))
  const methodIdx = new Map(methods.map((m, i) => [m.key, i]))

  const helpers = {
    typeIdx: t => {
      assert.ok(typeIdx.has(t), `Unknown type ${t}`)
      return typeIdx.get(t)
    },
    fieldIdx: (cls, name, type) => {
      const k = `${cls}|${name}|${type}`
      assert.ok(fieldIdx.has(k), `Unknown field ${k}`)
      return fieldIdx.get(k)
    },
    methodIdx: (cls, name, params, ret) => {
      const k = `${cls}|${name}|(${params.join('')})${ret}`
      assert.ok(methodIdx.has(k), `Unknown method ${k}`)
      return methodIdx.get(k)
    },
  }

  // Layout tables after 112-byte header
  const headerSize = 112
  const stringIdsOff = headerSize
  const typeIdsOff = stringIdsOff + strings.length * 4
  const protoIdsOff = typeIdsOff + types.length * 4
  const fieldIdsOff = protoIdsOff + protos.length * 12
  const methodIdsOff = fieldIdsOff + fields.length * 8
  const classDefsOff = methodIdsOff + methods.length * 8
  const dataStart = classDefsOff + classes.length * 32

  const dataChunks = []
  let curOff = dataStart
  const append = buf => {
    const off = curOff
    dataChunks.push(buf)
    curOff += buf.length
    return off
  }
  const appendAligned4 = buf => {
    const pad = (4 - (curOff % 4)) % 4
    if (pad > 0) { dataChunks.push(Buffer.alloc(pad)); curOff += pad }
    return append(buf)
  }

  // 1. string_data_item entries
  const stringDataOffs = strings.map(s => {
    const utf8 = Buffer.from(s, 'utf8')
    const uleb = Buffer.from(encodeUleb128(s.length))
    return append(Buffer.concat([uleb, utf8, Buffer.from([0])]))
  })

  // 2. type_list entries for protos with parameters
  const protoParamOffs = protos.map(p => {
    if (p.params.length === 0) return 0
    const b = Buffer.alloc(4 + p.params.length * 2)
    b.writeUInt32LE(p.params.length, 0)
    p.params.forEach((pt, idx) => b.writeUInt16LE(typeIdx.get(pt), 4 + idx * 2))
    return appendAligned4(b)
  })

  // 3. code_item & class_data_item for each class
  const classDataOffs = classes.map(c => {
    const staticFields = (c.fields || []).filter(f => f.isStatic)
    const instFields = (c.fields || []).filter(f => !f.isStatic)
    const directMethods = (c.methods || []).filter(m => m.isDirect !== false)
    const virtualMethods = (c.methods || []).filter(m => m.isDirect === false)

    const encodeCode = m => {
      if (!m.insns) return 0
      const units = typeof m.insns === 'function' ? m.insns(helpers) : m.insns
      const b = Buffer.alloc(16 + units.length * 2)
      b.writeUInt16LE(8, 0) // registers_size
      b.writeUInt16LE(m.params.length + (m.isDirect === false ? 1 : 0), 2) // ins_size
      b.writeUInt16LE(4, 4) // outs_size
      b.writeUInt16LE(0, 6) // tries_size
      b.writeUInt32LE(0, 8) // debug_info_off
      b.writeUInt32LE(units.length, 12) // insns_size
      for (let i = 0; i < units.length; i++) b.writeUInt16LE(units[i] & 0xffff, 16 + i * 2)
      return appendAligned4(b)
    }

    const dmEntries = directMethods
      .map(m => ({ idx: methodIdx.get(`${c.desc}|${m.name}|(${m.params.join('')})${m.ret}`), codeOff: encodeCode(m) }))
      .sort((a, b) => a.idx - b.idx)
    const vmEntries = virtualMethods
      .map(m => ({ idx: methodIdx.get(`${c.desc}|${m.name}|(${m.params.join('')})${m.ret}`), codeOff: encodeCode(m) }))
      .sort((a, b) => a.idx - b.idx)
    const sfEntries = staticFields
      .map(f => ({ idx: fieldIdx.get(`${c.desc}|${f.name}|${f.type}`) }))
      .sort((a, b) => a.idx - b.idx)
    const ifEntries = instFields
      .map(f => ({ idx: fieldIdx.get(`${c.desc}|${f.name}|${f.type}`) }))
      .sort((a, b) => a.idx - b.idx)

    const bytes = [
      ...encodeUleb128(sfEntries.length),
      ...encodeUleb128(ifEntries.length),
      ...encodeUleb128(dmEntries.length),
      ...encodeUleb128(vmEntries.length),
    ]
    let prev = 0
    for (const f of sfEntries) { bytes.push(...encodeUleb128(f.idx - prev), ...encodeUleb128(0x0009)); prev = f.idx }
    prev = 0
    for (const f of ifEntries) { bytes.push(...encodeUleb128(f.idx - prev), ...encodeUleb128(0x0002)); prev = f.idx }
    prev = 0
    for (const m of dmEntries) { bytes.push(...encodeUleb128(m.idx - prev), ...encodeUleb128(0x0009), ...encodeUleb128(m.codeOff)); prev = m.idx }
    prev = 0
    for (const m of vmEntries) { bytes.push(...encodeUleb128(m.idx - prev), ...encodeUleb128(0x0001), ...encodeUleb128(m.codeOff)); prev = m.idx }

    return append(Buffer.from(bytes))
  })

  align4(dataChunks)
  const dataBuf = Buffer.concat(dataChunks)
  const totalSize = dataStart + dataBuf.length
  const out = Buffer.alloc(totalSize)

  // Header
  Buffer.from('dex\n035\0', 'ascii').copy(out, 0)
  out.writeUInt32LE(totalSize, 32)
  out.writeUInt32LE(headerSize, 36)
  out.writeUInt32LE(0x12345678, 40)
  out.writeUInt32LE(strings.length, 56); out.writeUInt32LE(stringIdsOff, 60)
  out.writeUInt32LE(types.length, 64); out.writeUInt32LE(typeIdsOff, 68)
  out.writeUInt32LE(protos.length, 72); out.writeUInt32LE(protoIdsOff, 76)
  out.writeUInt32LE(fields.length, 80); out.writeUInt32LE(fieldIdsOff, 84)
  out.writeUInt32LE(methods.length, 88); out.writeUInt32LE(methodIdsOff, 92)
  out.writeUInt32LE(classes.length, 96); out.writeUInt32LE(classDefsOff, 100)
  out.writeUInt32LE(dataBuf.length, 104); out.writeUInt32LE(dataStart, 108)

  stringDataOffs.forEach((off, i) => out.writeUInt32LE(off, stringIdsOff + i * 4))
  types.forEach((t, i) => out.writeUInt32LE(stringIdx.get(t), typeIdsOff + i * 4))
  protos.forEach((p, i) => {
    const off = protoIdsOff + i * 12
    out.writeUInt32LE(stringIdx.get(p.shorty), off)
    out.writeUInt32LE(typeIdx.get(p.ret), off + 4)
    out.writeUInt32LE(protoParamOffs[i], off + 8)
  })
  fields.forEach((f, i) => {
    const off = fieldIdsOff + i * 8
    out.writeUInt16LE(typeIdx.get(f.cls), off)
    out.writeUInt16LE(typeIdx.get(f.type), off + 2)
    out.writeUInt32LE(stringIdx.get(f.name), off + 4)
  })
  methods.forEach((m, i) => {
    const off = methodIdsOff + i * 8
    out.writeUInt16LE(typeIdx.get(m.cls), off)
    out.writeUInt16LE(protoIdx.get(m.protoKey), off + 2)
    out.writeUInt32LE(stringIdx.get(m.name), off + 4)
  })
  classes.forEach((c, i) => {
    const off = classDefsOff + i * 32
    out.writeUInt32LE(typeIdx.get(c.desc), off)
    out.writeUInt32LE(0x0001, off + 4)
    out.writeUInt32LE(typeIdx.get(c.superDesc || 'Ljava/lang/Object;'), off + 8)
    out.writeUInt32LE(0, off + 12)
    out.writeUInt32LE(0xffffffff, off + 16)
    out.writeUInt32LE(0, off + 20)
    out.writeUInt32LE(classDataOffs[i], off + 24)
    out.writeUInt32LE(0, off + 28)
  })
  dataBuf.copy(out, dataStart)
  return out
}

// ============================================================================
// Layer A: Kotlin Source Static Tests
// ============================================================================

test('Layer A catches Issue #28 remember RuntimeShader and @RequiresApi(33) ColorOsCapsuleRimBrush leaks', () => {
  const buggyKt = `
package com.hacrubin.hacbox.ui.components
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class ColorOsCapsuleRimBrush(private val shader: RuntimeShader)

@Composable
fun FloatingGlassNavigationDock() {
    val agslRimShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader("half4 main(float2 p) { return half4(0); }") }.getOrNull()
        } else {
            null
        }
    }
    val agslRimBrush = remember(agslRimShader) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agslRimShader != null) {
            ColorOsCapsuleRimBrush(agslRimShader)
        } else {
            null
        }
    }
}
`
  const violations = verifySourceText('FloatingGlassDock.kt', buggyKt, { minSdk: 26 })
  assert.ok(violations.some(v => v.rule === 'compose-remember-high-api-leak' && v.message.includes('RuntimeShader')))
  assert.ok(violations.some(v => v.rule === 'compose-remember-high-api-leak' && v.message.includes('ColorOsCapsuleRimBrush')))
})

test('Layer A catches mutableStateOf<RenderEffect?>, unannotated signatures, properties, and insufficient SDK_INT guards', () => {
  const badKt = `
package com.hacrubin.hacbox.ui.components
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableStateOf

@RequiresApi(33)
private object Api33Helper {
    fun build(): String = "ok"
}

class BadHolder {
    private var effect: RenderEffect? = null

    fun createState() {
        val st = mutableStateOf<RuntimeShader?>(null)
    }

    fun badReturn(): RuntimeShader? = null

    fun wrongThreshold() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RuntimeShader("shader")
        }
    }

    fun missingGuardForHelper() {
        Api33Helper.build()
    }
}
`
  const violations = verifySourceText('BadHolder.kt', badKt, { minSdk: 26 })
  assert.ok(violations.some(v => v.rule === 'unguarded-property-high-api' && v.message.includes('RenderEffect')))
  assert.ok(violations.some(v => v.rule === 'compose-state-high-api-type' && v.message.includes('RuntimeShader')))
  assert.ok(violations.some(v => v.rule === 'unguarded-signature-high-api' && v.message.includes('badReturn')))
  assert.ok(violations.some(v => v.rule === 'missing-sdk-int-guard' && v.message.includes('wrongThreshold')))
  assert.ok(violations.some(v => v.rule === 'missing-sdk-int-guard' && v.message.includes('missingGuardForHelper')))
})

test('Layer A passes isolated @RequiresApi(33) factory + API-26-safe interface and ignores comments/strings', () => {
  const safeKt = `
package com.hacrubin.hacbox.ui.components
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

// Comments mentioning RuntimeShader or ColorOsCapsuleRimBrush must not trigger false positives.
private const val DOC = """RuntimeShader inside raw string literal"""

internal interface RimFactory {
    fun create(): Any?
}
internal object FallbackRimFactory : RimFactory {
    override fun create(): Any? = null
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class Api33RimFactory(private val shader: RuntimeShader) : RimFactory {
    override fun create(): Any = shader
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33Helper {
    fun create(): RimFactory = Api33RimFactory(RuntimeShader("src"))
}

internal fun createRimFactory(): RimFactory =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Api33Helper.create()
    else FallbackRimFactory

@Composable
fun SafeDock() {
    val factory: RimFactory = remember { createRimFactory() }
    val brush: Any? = remember(factory) { factory.create() }
}
`
  const violations = verifySourceText('SafeDock.kt', safeKt, { minSdk: 26 })
  assert.deepEqual(violations, [])
})

test('Layer A passes on the entire current HacBox Kotlin codebase', () => {
  const srcDir = join(repoRoot, 'app', 'src', 'main', 'java', 'com', 'hacrubin', 'hacbox')
  const res = verifySourceDirectory(srcDir, { minSdk: 26, repoRoot })
  assert.ok(res.filesChecked >= 50, `Expected >= 50 Kotlin files, got ${res.filesChecked}`)
  assert.deepEqual(res.violations, [])
})

// ============================================================================
// Layer B: Pure-JS DEX Bytecode CFG Reachability Tests
// ============================================================================

test('Layer B catches unguarded check-cast RuntimeShader after SDK_INT >= 33 branch merge (exact Issue #28 pattern)', () => {
  const dexBuf = buildSyntheticDex({
    extraTypes: ['Landroid/graphics/RuntimeShader;', 'Landroid/os/Build$VERSION;'],
    extraFields: [{ cls: 'Landroid/os/Build$VERSION;', name: 'SDK_INT', type: 'I' }],
    classes: [
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/FloatingGlassDockKt;',
        methods: [
          {
            name: 'FloatingGlassNavigationDock',
            params: ['Ljava/lang/Object;'],
            ret: 'V',
            isDirect: true,
            insns: h => [
              // pc=0: sget v0, Build$VERSION.SDK_INT
              0x0060, h.fieldIdx('Landroid/os/Build$VERSION;', 'SDK_INT', 'I'),
              // pc=2: const/16 v1, #33
              0x0113, 33,
              // pc=4: if-lt v0, v1, +3 (-> pc=7)
              0x1034, 3,
              // pc=6: const/4 v2, #0
              0x0212,
              // pc=7 (merged): check-cast v2, Landroid/graphics/RuntimeShader;
              0x021f, h.typeIdx('Landroid/graphics/RuntimeShader;'),
              // pc=9: return-void
              0x000e,
            ],
          },
        ],
      },
    ],
  })

  const res = verifyApkBuffers(new Map([['classes.dex', dexBuf]]), {
    minSdk: 26,
    compileSdk: 35,
    apiDb: createBuiltinApiDb(),
  })
  assert.equal(res.violations.length, 1)
  assert.deepEqual(res.violations[0].failingApis, [26, 27, 28, 29, 30, 31, 32])
  assert.match(res.violations[0].message, /FloatingGlassDockKt\.FloatingGlassNavigationDock.*RuntimeShader/)
})

test('Layer B catches R8 ExternalSyntheticApiModelOutline check-cast (P1.c.f) and twin ColorOsCapsuleRimBrush check-cast', () => {
  const dexBuf = buildSyntheticDex({
    extraTypes: ['Landroid/graphics/RuntimeShader;', 'Landroid/os/Build$VERSION;'],
    extraFields: [{ cls: 'Landroid/os/Build$VERSION;', name: 'SDK_INT', type: 'I' }],
    classes: [
      {
        desc: 'LP1/c;',
        methods: [
          {
            name: 'f',
            params: ['Ljava/lang/Object;'],
            ret: 'Landroid/graphics/RuntimeShader;',
            isDirect: true,
            insns: h => [
              0x001f, h.typeIdx('Landroid/graphics/RuntimeShader;'),
              0x0011, // return-object v0
            ],
          },
        ],
      },
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/ColorOsCapsuleRimBrush;',
        fields: [{ name: 'shader', type: 'Landroid/graphics/RuntimeShader;' }],
        methods: [
          {
            name: '<init>',
            params: ['Landroid/graphics/RuntimeShader;'],
            ret: 'V',
            isDirect: true,
            insns: () => [0x000e],
          },
        ],
      },
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/FloatingGlassDockKt;',
        methods: [
          {
            name: 'FloatingGlassNavigationDock',
            params: ['Ljava/lang/Object;'],
            ret: 'V',
            isDirect: true,
            insns: h => [
              // pc=0: invoke-static {v0}, LP1/c;->f(Object):RuntimeShader
              0x1071, h.methodIdx('LP1/c;', 'f', ['Ljava/lang/Object;'], 'Landroid/graphics/RuntimeShader;'), 0x0000,
              // pc=3: check-cast v0, ColorOsCapsuleRimBrush
              0x001f, h.typeIdx('Lcom/hacrubin/hacbox/ui/components/ColorOsCapsuleRimBrush;'),
              // pc=5: return-void
              0x000e,
            ],
          },
        ],
      },
    ],
  })

  const mapping = parseMappingTxt(
    'androidx.core.view.accessibility.AccessibilityNodeInfoCompat$AccessibilityActionCompat$$ExternalSyntheticApiModelOutline2 -> P1.c:\n',
  )
  const res = verifyApkBuffers(new Map([['classes.dex', dexBuf]]), {
    minSdk: 26,
    compileSdk: 35,
    apiDb: createBuiltinApiDb(),
    obfToOrigClass: mapping.obfToOrigClass,
  })
  assert.equal(res.violations.length, 2)
  assert.ok(res.violations.some(v => v.message.includes('LP1/c;->f') && v.message.includes('RuntimeShader')))
  assert.ok(res.violations.some(v => v.message.includes('ColorOsCapsuleRimBrush')))
})

test('Layer B passes when @RequiresApi(33) helper object & brush class are strictly isolated behind SDK_INT >= 33', () => {
  const dexBuf = buildSyntheticDex({
    extraTypes: ['Landroid/graphics/RuntimeShader;', 'Landroid/os/Build$VERSION;'],
    extraFields: [{ cls: 'Landroid/os/Build$VERSION;', name: 'SDK_INT', type: 'I' }],
    extraMethods: [{ cls: 'Landroid/graphics/RuntimeShader;', name: '<init>', params: [], ret: 'V' }],
    classes: [
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/ColorOsCapsuleRimBrush;',
        fields: [{ name: 'shader', type: 'Landroid/graphics/RuntimeShader;' }],
        methods: [
          {
            name: '<init>',
            params: ['Landroid/graphics/RuntimeShader;'],
            ret: 'V',
            isDirect: true,
            insns: () => [0x000e],
          },
        ],
      },
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/Api33CapsuleRimFactory;',
        methods: [
          {
            name: 'create',
            params: [],
            ret: 'Ljava/lang/Object;',
            isDirect: true,
            insns: h => [
              0x0022, h.typeIdx('Landroid/graphics/RuntimeShader;'),
              0x1070, h.methodIdx('Landroid/graphics/RuntimeShader;', '<init>', [], 'V'), 0x0000,
              0x0122, h.typeIdx('Lcom/hacrubin/hacbox/ui/components/ColorOsCapsuleRimBrush;'),
              0x2070, h.methodIdx('Lcom/hacrubin/hacbox/ui/components/ColorOsCapsuleRimBrush;', '<init>', ['Landroid/graphics/RuntimeShader;'], 'V'), 0x0001,
              0x0111, // return-object v1
            ],
          },
        ],
      },
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/FloatingGlassDockKt;',
        methods: [
          {
            name: 'createCapsuleRimBrushFactory',
            params: [],
            ret: 'Ljava/lang/Object;',
            isDirect: true,
            insns: h => [
              // pc=0: sget v0, SDK_INT
              0x0060, h.fieldIdx('Landroid/os/Build$VERSION;', 'SDK_INT', 'I'),
              // pc=2: const/16 v1, #33
              0x0113, 33,
              // pc=4: if-lt v0, v1, +6 (-> pc=10)
              0x1034, 6,
              // pc=6: invoke-static Api33CapsuleRimFactory.create()
              0x0071, h.methodIdx('Lcom/hacrubin/hacbox/ui/components/Api33CapsuleRimFactory;', 'create', [], 'Ljava/lang/Object;'), 0x0000,
              // pc=9: move-result-object v2
              0x020c,
              // pc=10: return-object v2
              0x0211,
            ],
          },
        ],
      },
    ],
  })

  const res = verifyApkBuffers(new Map([['classes.dex', dexBuf]]), {
    minSdk: 26,
    compileSdk: 35,
    apiDb: createBuiltinApiDb(),
  })
  assert.deepEqual(res.violations, [])
})

test('Layer B catches insufficient SDK_INT threshold (e.g. >= 29 guarding API 33) and unguarded helper calls', () => {
  const dexBuf = buildSyntheticDex({
    extraTypes: ['Landroid/graphics/RuntimeShader;', 'Landroid/os/Build$VERSION;'],
    extraFields: [{ cls: 'Landroid/os/Build$VERSION;', name: 'SDK_INT', type: 'I' }],
    classes: [
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/Api33Helper;',
        methods: [
          {
            name: 'make',
            params: [],
            ret: 'V',
            isDirect: true,
            insns: h => [
              0x0022, h.typeIdx('Landroid/graphics/RuntimeShader;'),
              0x000e,
            ],
          },
        ],
      },
      {
        desc: 'Lcom/hacrubin/hacbox/ui/components/BadCaller;',
        methods: [
          {
            name: 'wrongThreshold',
            params: [],
            ret: 'V',
            isDirect: true,
            insns: h => [
              0x0060, h.fieldIdx('Landroid/os/Build$VERSION;', 'SDK_INT', 'I'),
              0x0113, 29,
              0x1034, 4, // if-lt v0, 29 -> pc=8
              0x0071, h.methodIdx('Lcom/hacrubin/hacbox/ui/components/Api33Helper;', 'make', [], 'V'), 0x0000,
              0x000e,
            ],
          },
        ],
      },
    ],
  })

  const res = verifyApkBuffers(new Map([['classes.dex', dexBuf]]), {
    minSdk: 26,
    compileSdk: 35,
    apiDb: createBuiltinApiDb(),
  })
  assert.ok(res.violations.length >= 1)
  assert.ok(res.violations.some(v => v.className.includes('Api33Helper') && v.requiredApi === 33))
})

test('Layer B checks same-class calls from legacy paths as well as guarded external calls', () => {
  const bridge = 'Lcom/hacrubin/hacbox/Bridge;'
  const version = 'Landroid/os/Build$VERSION;'
  const shader = 'Landroid/graphics/RuntimeShader;'
  const invoke = (h, name) => [0x0071, h.methodIdx(bridge, name, [], 'V'), 0x0000]
  const method = (name, insns) => ({ name, params: [], ret: 'V', isDirect: true, insns })

  for (const legacyCallsCast of [false, true]) {
    const dex = buildSyntheticDex({
      extraTypes: [shader],
      extraFields: [{ cls: version, name: 'SDK_INT', type: 'I' }],
      classes: [
        {
          desc: bridge,
          methods: [
            method('cast', h => [0x0012, 0x001f, h.typeIdx(shader), 0x000e]),
            method('legacy', h => legacyCallsCast ? [...invoke(h, 'cast'), 0x000e] : [0x000e]),
          ],
        },
        {
          desc: 'Lcom/hacrubin/hacbox/Entry;',
          methods: [method('entry', h => [
            0x0060, h.fieldIdx(version, 'SDK_INT', 'I'),
            0x0113, 33,
            0x1034, 6, // if-lt v0, v1 -> legacy branch at pc 10
            ...invoke(h, 'cast'), 0x000e,
            ...invoke(h, 'legacy'), 0x000e,
          ])],
        },
      ],
    })
    const result = verifyApkBuffers(new Map([['classes.dex', dex]]))
    assert.equal(result.violations.length, legacyCallsCast ? 1 : 0)
    if (legacyCallsCast) assert.equal(result.violations[0].methodName, 'cast')
  }
})

test('Layer B respects SdkExtensions.getExtensionVersion guard without false positives on API 30..32', () => {
  const apiDb = parseApiVersionsXml(`
    <api version="3">
      <class name="android/provider/MediaStore" since="1">
        <method name="getPickImagesMaxLimit()I" since="33" sdks="30:2,0:33"/>
      </class>
      <class name="android/os/ext/SdkExtensions" since="30">
        <method name="getExtensionVersion(I)I" since="30"/>
      </class>
    </api>
  `)

  const dexFixed = buildSyntheticDex({
    extraTypes: ['Landroid/os/Build$VERSION;', 'Landroid/os/ext/SdkExtensions;', 'Landroid/provider/MediaStore;'],
    extraFields: [{ cls: 'Landroid/os/Build$VERSION;', name: 'SDK_INT', type: 'I' }],
    extraMethods: [
      { cls: 'Landroid/os/ext/SdkExtensions;', name: 'getExtensionVersion', params: ['I'], ret: 'I' },
      { cls: 'Landroid/provider/MediaStore;', name: 'getPickImagesMaxLimit', params: [], ret: 'I' },
    ],
    classes: [
      {
        desc: 'Lcom/hacrubin/hacbox/ui/screens/PickerCompat;',
        methods: [
          {
            name: 'pickMax',
            params: [],
            ret: 'V',
            isDirect: true,
            insns: h => [
              0x0060, h.fieldIdx('Landroid/os/Build$VERSION;', 'SDK_INT', 'I'), // pc=0 (len 2)
              0x0113, 33, // pc=2 (len 2)
              0x1035, 13, // pc=4 (len 2): if-ge v0, 33 -> pc=17
              0x0213, 30, // pc=6 (len 2)
              0x2034, 12, // pc=8 (len 2): if-lt v0, 30 -> pc=20
              0x1071, h.methodIdx('Landroid/os/ext/SdkExtensions;', 'getExtensionVersion', ['I'], 'I'), 0x0002, // pc=10 (len 3)
              0x030a, // pc=13 (len 1)
              0x2412, // pc=14 (len 1): const/4 v4, #2
              0x4334, 5, // pc=15 (len 2): if-lt v3, v4 -> pc=20
              0x0071, h.methodIdx('Landroid/provider/MediaStore;', 'getPickImagesMaxLimit', [], 'I'), 0x0000, // pc=17 (len 3)
              0x000e, // pc=20 (len 1): return-void
            ],
          },
        ],
      },
    ],
  })
  const res = verifyApkBuffers(new Map([['classes.dex', dexFixed]]), {
    minSdk: 26,
    compileSdk: 35,
    apiDb,
  })
  assert.deepEqual(res.violations, [])
})

// ============================================================================
// Gradle / Config / Error-handling & CI/Release Workflow Wiring Tests
// ============================================================================

test('reads minSdk and compileSdk from app/build.gradle.kts and rejects missing mapping/api-versions', () => {
  const gradleText = readFileSync(join(repoRoot, 'app', 'build.gradle.kts'), 'utf8')
  assert.equal(readMinSdkFromGradle(gradleText), 26)
  assert.ok(readCompileSdkFromGradle(gradleText) >= 35)

  assert.throws(
    () => verifyApkCompatibility({ apkPath: join(repoRoot, 'nonexistent.apk'), mappingPath: join(repoRoot, 'missing-mapping.txt') }),
    /mapping\.txt not found/,
  )
})

test('ci.yml and release.yml wire automated low-API compat checks without masking exit codes', () => {
  const readWorkflow = name => readFileSync(join(repoRoot, '.github', 'workflows', `${name}.yml`), 'utf8')
  const ci = readWorkflow('ci')
  const release = readWorkflow('release')

  const ciSourceLine = ci.split('\n').find(l => l.includes('verify_android_api_compat.mjs') && l.includes('--source'))
  const ciApkLine = ci.split('\n').find(l => l.includes('verify_android_api_compat.mjs') && l.includes('--apk'))
  assert.ok(ciSourceLine, 'ci.yml must run verify_android_api_compat.mjs --source')
  assert.match(ciSourceLine, /--require-api-versions/)
  assert.doesNotMatch(ciSourceLine, /[|;&]/)
  assert.ok(ciApkLine, 'ci.yml must run verify_android_api_compat.mjs --apk on app-debug.apk')
  assert.match(ciApkLine, /app-debug\.apk/)
  assert.match(ciApkLine, /--require-api-versions/)
  assert.doesNotMatch(ciApkLine, /[|;&]/)
  assert.match(ci, /node --test scripts\/test_android_api_compat\.mjs/)

  const relLine = release.split('\n').find(l => l.includes('verify_android_api_compat.mjs'))
  assert.ok(relLine, 'release.yml must run verify_android_api_compat.mjs')
  assert.match(relLine, /--source/)
  assert.match(relLine, /--apk app\/build\/outputs\/apk\/release\/app-release\.apk/)
  assert.match(relLine, /--mapping app\/build\/outputs\/mapping\/release\/mapping\.txt/)
  assert.match(relLine, /--require-api-versions/)
  assert.doesNotMatch(relLine, /[|;&]/)
  assert.match(release, /node --test scripts\/test_android_api_compat\.mjs/)

  // Ensure compat gate runs BEFORE Publish GitHub Release
  assert.ok(
    release.indexOf('verify_android_api_compat.mjs') < release.indexOf('Publish GitHub Release'),
    'release.yml must gate low-API compatibility before publishing the GitHub release',
  )
})
