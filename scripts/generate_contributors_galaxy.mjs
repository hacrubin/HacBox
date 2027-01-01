#!/usr/bin/env node
// Generates seamless, individually clickable circular constellation star-node SVGs in
// docs/contributors/ from .all-contributorsrc and updates README.md and README.en.md.
import { mkdirSync, readdirSync, readFileSync, unlinkSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const repoRoot = resolve(fileURLToPath(new URL('..', import.meta.url)))
const rcPath = join(repoRoot, '.all-contributorsrc')
const outDir = join(repoRoot, 'docs', 'contributors')
const readmeZhPath = join(repoRoot, 'README.md')
const readmeEnPath = join(repoRoot, 'README.en.md')

const TILE_W = 94
const TILE_H = 120

// Jewel-toned celestial palettes visible on both GitHub Light (#ffffff) and Dark (#0d1117)
const PALETTES = [
  { c1: '#38BDF8', c2: '#2563EB', glow: '#3B82F6', spark: '#2563EB', sparkDark: '#93C5FD', neb: '#3B82F6', line: '#3B82F6' }, // Sapphire
  { c1: '#818CF8', c2: '#4F46E5', glow: '#6366F1', spark: '#4F46E5', sparkDark: '#C7D2FE', neb: '#6366F1', line: '#6366F1' }, // Indigo
  { c1: '#06B6D4', c2: '#0284C7', glow: '#0EA5E9', spark: '#0284C7', sparkDark: '#7DD3FC', neb: '#0EA5E9', line: '#0EA5E9' }, // Cyan
  { c1: '#A855F7', c2: '#6366F1', glow: '#8B5CF6', spark: '#7C3AED', sparkDark: '#DDD6FE', neb: '#8B5CF6', line: '#8B5CF6' }, // Violet
  { c1: '#3B82F6', c2: '#0D9488', glow: '#0EA5E9', spark: '#0D9488', sparkDark: '#5EEAD4', neb: '#14B8A6', line: '#38BDF8' }, // Aurora
]

const CONTRIB_LABELS_ZH = {
  code: '代码贡献',
  doc: '文档改进',
  bug: '问题反馈',
  ideas: '功能建议',
  design: '界面设计',
  translation: '翻译',
}

const CONTRIB_LABELS_EN = {
  code: 'Code',
  doc: 'Docs',
  bug: 'Bug Reports',
  ideas: 'Ideas',
  design: 'Design',
  translation: 'Translation',
}

function escapeXml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function hashSeed(str) {
  let h = 2166136261 >>> 0
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i)
    h = Math.imul(h, 16777619) >>> 0
  }
  return h
}

function seededRand(seed) {
  let s = seed >>> 0
  return () => {
    s = (Math.imul(1664525, s) + 1013904223) >>> 0
    return s / 0x100000000
  }
}

// Partition N contributors into an organic galactic spindle (wider luminous core in the middle).
function buildGalaxyRows(items) {
  const n = items.length
  if (n <= 8) return [items]
  if (n <= 15) {
    const top = Math.ceil(n / 2)
    return [items.slice(0, top), items.slice(top)]
  }
  const rowCount = Math.ceil(n / 7.5)
  if (rowCount === 3) {
    const mid = Math.min(8, Math.ceil(n / 3) + 1)
    const rem = n - mid
    const top = Math.ceil(rem / 2)
    return [items.slice(0, top), items.slice(top, top + mid), items.slice(top + mid)]
  }
  const rows = []
  const perRow = Math.ceil(n / rowCount)
  for (let i = 0; i < n; i += perRow) rows.push(items.slice(i, i + perRow))
  return rows
}

function truncateLabel(name) {
  let units = 0
  let out = ''
  for (const ch of name) {
    const w = ch.charCodeAt(0) > 0x2e7f ? 1.85 : 1.0
    if (units + w > 11.5) return `${out.trimEnd()}…`
    out += ch
    units += w
  }
  return out
}

function fourPointStarPath(x, y, outerR, innerR) {
  const pts = []
  for (let i = 0; i < 8; i++) {
    const ang = (i * Math.PI) / 4
    const rad = i % 2 === 0 ? outerR : innerR
    const px = (x + Math.cos(ang) * rad).toFixed(1)
    const py = (y + Math.sin(ang) * rad).toFixed(1)
    pts.push(`${i === 0 ? 'M' : 'L'}${px},${py}`)
  }
  return `${pts.join('')}Z`
}

async function fetchAvatarDataUri(contributor) {
  const base = contributor.avatar_url.split('?')[0]
  const url = `${base}?v=4&s=88`
  const res = await fetch(url, {
    headers: { 'User-Agent': 'HacBox-Contributors-Galaxy' },
  })
  if (!res.ok) throw new Error(`Failed to fetch avatar for ${contributor.login}: HTTP ${res.status}`)
  const contentType = (res.headers.get('content-type') || 'image/jpeg').split(';')[0].trim()
  const buf = Buffer.from(await res.arrayBuffer())
  return `data:${contentType};base64,${buf.toString('base64')}`
}

// Continuous Milky Way wave height across a row so adjacent tiles share exact edge Y & slope.
function galaxyRiverY(rowIdx, rowLen, xGlobal) {
  const totalW = rowLen * TILE_W
  const u = xGlobal / totalW // 0..1 across entire row
  const phases = [0.25, 2.55, 4.7]
  const phase = phases[rowIdx % phases.length]
  const baseY = rowIdx === 1 ? 47 : 49
  const amp = rowIdx === 1 ? 16.5 : 15.0
  const y = baseY + Math.sin(u * Math.PI * 2.15 + phase) * amp + Math.cos(u * Math.PI * 4.0 + phase) * 3.2
  return Math.max(29, Math.min(66, y))
}

function lerpRgb(cA, cB, t) {
  const clamp = Math.max(0, Math.min(1, t))
  const parse = hex => [
    parseInt(hex.slice(1, 3), 16),
    parseInt(hex.slice(3, 5), 16),
    parseInt(hex.slice(5, 7), 16),
  ]
  const [r1, g1, b1] = parse(cA)
  const [r2, g2, b2] = parse(cB)
  const toHex = v => Math.round(v).toString(16).padStart(2, '0')
  return `#${toHex(r1 + (r2 - r1) * clamp)}${toHex(g1 + (g2 - g1) * clamp)}${toHex(b1 + (b2 - b1) * clamp)}`
}

// Smooth continuous Milky Way color gradient across an entire row (0..1)
function galaxyRibbonColor(u, rowIdx) {
  const stops =
    rowIdx === 1
      ? ['#0EA5E9', '#3B82F6', '#6366F1', '#8B5CF6', '#38BDF8']
      : rowIdx === 0
        ? ['#38BDF8', '#3B82F6', '#6366F1', '#A855F7']
        : ['#6366F1', '#3B82F6', '#0EA5E9', '#14B8A6']
  const scaled = Math.max(0, Math.min(1, u)) * (stops.length - 1)
  const idx = Math.min(stops.length - 2, Math.floor(scaled))
  return lerpRgb(stops[idx], stops[idx + 1], scaled - idx)
}

function galaxyRiverSlope(rowIdx, rowLen, xGlobal) {
  const eps = 0.5
  return (galaxyRiverY(rowIdx, rowLen, xGlobal + eps) - galaxyRiverY(rowIdx, rowLen, xGlobal - eps)) / (2 * eps)
}

function computeRowGeometry(row, rowIdx, startGlobalIdx) {
  const rowLen = row.length
  const totalW = rowLen * TILE_W
  const nodes = row.map((contributor, colIdx) => {
    const globalIdx = startGlobalIdx + colIdx
    const rand = seededRand(hashSeed(`${contributor.login}:${globalIdx}`))
    const cx = Math.round(TILE_W / 2 + (rand() - 0.5) * 8)
    const xGlobal = colIdx * TILE_W + cx
    const cy = Math.round(galaxyRiverY(rowIdx, rowLen, xGlobal) + (rand() - 0.5) * 4)

    // Galactic core stars (middle of row 1 or doc/code/multi-contrib) shine gently larger
    const types = contributor.contributions.map(c => (typeof c === 'string' ? c : c.type))
    const distFromCenter = Math.abs(colIdx - (rowLen - 1) / 2) / Math.max(1, (rowLen - 1) / 2)
    const isCore = rowIdx === 1 && distFromCenter < 0.55
    const isBright = types.includes('doc') || types.includes('code') || types.length >= 2
    const baseR = isCore ? 21.8 : isBright ? 21.2 : 18.8 + (1 - distFromCenter) * 2.0
    const r = Number(Math.max(18.5, Math.min(23.0, baseR + (rand() - 0.5) * 1.4)).toFixed(1))

    return { contributor, rowIdx, colIdx, rowLen, globalIdx, cx, cy, r, isBright: isCore || isBright }
  })

  // Compute exact shared boundary Y at every vertical tile seam so adjacent SVGs join seamlessly
  for (let i = 0; i < nodes.length; i++) {
    const cur = nodes[i]
    if (i > 0) {
      const prev = nodes[i - 1]
      const dxLeft = cur.cx + (TILE_W - prev.cx)
      cur.leftJoinY = Number((prev.cy + ((cur.cy - prev.cy) * (TILE_W - prev.cx)) / dxLeft).toFixed(1))
    } else {
      cur.leftJoinY = Number(galaxyRiverY(rowIdx, rowLen, 0).toFixed(1))
    }
    if (i < nodes.length - 1) {
      const next = nodes[i + 1]
      const dxRight = TILE_W - cur.cx + next.cx
      cur.rightJoinY = Number((cur.cy + ((next.cy - cur.cy) * (TILE_W - cur.cx)) / dxRight).toFixed(1))
    } else {
      cur.rightJoinY = Number(galaxyRiverY(rowIdx, rowLen, totalW).toFixed(1))
    }
    // Extend the thick Hermite ribbon by 24px past both vertical tile edges so SVG viewport
    // clipping creates an exact vertical join with zero diagonal stroke-linecap wedge slits!
    const pad = 24
    const x0 = i * TILE_W - pad
    const x1 = (i + 1) * TILE_W + pad
    const span = TILE_W + pad * 2
    const y0 = galaxyRiverY(rowIdx, rowLen, x0)
    const y1 = galaxyRiverY(rowIdx, rowLen, x1)
    const s0 = galaxyRiverSlope(rowIdx, rowLen, x0)
    const s1 = galaxyRiverSlope(rowIdx, rowLen, x1)
    cur.nebPath = `M${-pad},${y0.toFixed(1)} C${(-pad + span / 3).toFixed(1)},${(y0 + (s0 * span) / 3).toFixed(1)} ${(-pad + (2 * span) / 3).toFixed(1)},${(y1 - (s1 * span) / 3).toFixed(1)} ${TILE_W + pad},${y1.toFixed(1)}`
    cur.nebColorStart = galaxyRibbonColor((i * TILE_W) / totalW, rowIdx)
    cur.nebColorMid = galaxyRibbonColor(((i + 0.5) * TILE_W) / totalW, rowIdx)
    cur.nebColorEnd = galaxyRibbonColor(((i + 1) * TILE_W) / totalW, rowIdx)
  }
  return nodes
}

function buildStarSvg(node, dataUri) {
  const {
    contributor,
    rowIdx,
    colIdx,
    rowLen,
    globalIdx,
    cx,
    cy,
    r,
    isBright,
    leftJoinY,
    rightJoinY,
    nebPath,
    nebColorStart,
    nebColorMid,
    nebColorEnd,
  } = node
  const rand = seededRand(hashSeed(`decor:${contributor.login}:${globalIdx}`))
  const pal = PALETTES[(colIdx + rowIdx * 2) % PALETTES.length]

  const isFirst = colIdx === 0
  const isLast = colIdx === rowLen - 1
  const labelY = Math.min(TILE_H - 7, Math.round(cy + r + 15))
  const displayName = truncateLabel(contributor.name || contributor.login)

  // Keep glow radius strictly inside tile bounds so halo NEVER clips against rectangular SVG edges
  const maxGlowR = Math.min(cx - 2, TILE_W - cx - 2, cy - 2, TILE_H - cy - 2, r + 12)
  const glowR = Number(Math.max(r + 4, maxGlowR).toFixed(1))

  // Place sparkles and stardust across the entire tile, strictly avoiding avatar circle and text zone
  const sparkles = []
  const dust = []
  const isClear = (x, y, pad) => {
    if (x < 4 || x > TILE_W - 4 || y < 4 || y > TILE_H - 4) return false
    if (Math.hypot(x - cx, y - cy) < r + pad) return false
    if (Math.abs(x - cx) < 39 && y > cy + r + 1 && y < labelY + 7) return false
    return true
  }

  for (let attempt = 0; attempt < 60 && sparkles.length < 3; attempt++) {
    const sx = Number((6 + rand() * (TILE_W - 12)).toFixed(1))
    const sy = Number((6 + rand() * (TILE_H - 12)).toFixed(1))
    if (isClear(sx, sy, 7) && sparkles.every(p => Math.hypot(p.x - sx, p.y - sy) > 20)) {
      const outer = Number((2.2 + rand() * 1.8).toFixed(1))
      const inner = Number((outer * 0.32).toFixed(1))
      const dur = Number((2.8 + rand() * 2.6).toFixed(2))
      const delay = Number((-rand() * 4.5).toFixed(2))
      sparkles.push({ x: sx, y: sy, outer, inner, dur, delay })
    }
  }

  for (let attempt = 0; attempt < 80 && dust.length < 6; attempt++) {
    const dx = Number((3 + rand() * (TILE_W - 6)).toFixed(1))
    const dy = Number((4 + rand() * (TILE_H - 8)).toFixed(1))
    if (
      isClear(dx, dy, 4.5) &&
      sparkles.every(p => Math.hypot(p.x - dx, p.y - dy) > 8) &&
      dust.every(p => Math.hypot(p.x - dx, p.y - dy) > 9)
    ) {
      const dr = Number((0.75 + rand() * 1.05).toFixed(2))
      const op = Number((0.32 + rand() * 0.48).toFixed(2))
      dust.push({ x: dx, y: dy, r: dr, op })
    }
  }

  // Continuous seamless Milky Way nebula ribbon + constellation star-to-star thread
  // Smoothly dissolves into transparent mist well before the outer ends of first/last tiles.
  const nebStops = isFirst
    ? `      <stop offset="0%" stop-color="${nebColorStart}" stop-opacity="0" />
      <stop offset="16%" stop-color="${nebColorStart}" stop-opacity="0" />
      <stop offset="56%" stop-color="${nebColorMid}" stop-opacity="0.11" />
      <stop offset="100%" stop-color="${nebColorEnd}" stop-opacity="0.13" />`
    : isLast
      ? `      <stop offset="0%" stop-color="${nebColorStart}" stop-opacity="0.13" />
      <stop offset="44%" stop-color="${nebColorMid}" stop-opacity="0.11" />
      <stop offset="84%" stop-color="${nebColorEnd}" stop-opacity="0" />
      <stop offset="100%" stop-color="${nebColorEnd}" stop-opacity="0" />`
      : `      <stop offset="0%" stop-color="${nebColorStart}" stop-opacity="0.13" />
      <stop offset="50%" stop-color="${nebColorMid}" stop-opacity="0.13" />
      <stop offset="100%" stop-color="${nebColorEnd}" stop-opacity="0.13" />`

  const lineStops = isFirst
    ? `      <stop offset="0%" stop-color="${nebColorStart}" stop-opacity="0" />
      <stop offset="45%" stop-color="${nebColorMid}" stop-opacity="0.28" />
      <stop offset="100%" stop-color="${nebColorEnd}" stop-opacity="0.34" />`
    : isLast
      ? `      <stop offset="0%" stop-color="${nebColorStart}" stop-opacity="0.34" />
      <stop offset="55%" stop-color="${nebColorMid}" stop-opacity="0.28" />
      <stop offset="100%" stop-color="${nebColorEnd}" stop-opacity="0" />`
      : `      <stop offset="0%" stop-color="${nebColorStart}" stop-opacity="0.34" />
      <stop offset="50%" stop-color="${nebColorMid}" stop-opacity="0.34" />
      <stop offset="100%" stop-color="${nebColorEnd}" stop-opacity="0.34" />`

  // Collinear constellation line from star center to exact seam midpoints
  const constPath = isFirst
    ? `M${cx},${cy} L${TILE_W},${rightJoinY}`
    : isLast
      ? `M0,${leftJoinY} L${cx},${cy}`
      : `M0,${leftJoinY} L${cx},${cy} L${TILE_W},${rightJoinY}`

  const orbitR = Number((r + 4.2).toFixed(1))
  const showOrbit = isBright && orbitR + 2 < Math.min(cx, TILE_W - cx, cy, TILE_H - cy)
  const floatDur = Number((5.2 + rand() * 2.4).toFixed(2))
  const floatDelay = Number((-rand() * 6.0).toFixed(2))
  const uid = `g${globalIdx}`

  const sparkleMarkup = sparkles
    .map(
      s =>
        `  <path class="sp" d="${fourPointStarPath(s.x, s.y, s.outer, s.inner)}" style="animation-duration:${s.dur}s;animation-delay:${s.delay}s" />`,
    )
    .join('\n')

  const dustMarkup = dust
    .map(d => `  <circle class="dt" cx="${d.x}" cy="${d.y}" r="${d.r}" opacity="${d.op}" />`)
    .join('\n')

  const orbitMarkup = showOrbit
    ? `    <circle cx="${cx}" cy="${cy}" r="${orbitR}" fill="none" stroke="${pal.line}" stroke-width="0.9" stroke-opacity="0.34" stroke-dasharray="12 7 3 9" transform="rotate(${Math.round(rand() * 180)} ${cx} ${cy})" />`
    : ''

  return `<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="${TILE_W}" height="${TILE_H}" viewBox="0 0 ${TILE_W} ${TILE_H}" role="img" aria-label="${escapeXml(displayName)}">
  <defs>
    <radialGradient id="${uid}g" cx="50%" cy="50%" r="50%">
      <stop offset="0%" stop-color="${pal.glow}" stop-opacity="0.34" />
      <stop offset="52%" stop-color="${pal.glow}" stop-opacity="0.14" />
      <stop offset="92%" stop-color="${pal.glow}" stop-opacity="0" />
      <stop offset="100%" stop-color="${pal.glow}" stop-opacity="0" />
    </radialGradient>
    <linearGradient id="${uid}r" x1="0%" y1="0%" x2="100%" y2="100%">
      <stop offset="0%" stop-color="${pal.c1}" stop-opacity="0.92" />
      <stop offset="100%" stop-color="${pal.c2}" stop-opacity="0.82" />
    </linearGradient>
    <linearGradient id="${uid}n" x1="0" y1="0" x2="${TILE_W}" y2="0" gradientUnits="userSpaceOnUse">
${nebStops}
    </linearGradient>
    <linearGradient id="${uid}l" x1="0" y1="0" x2="${TILE_W}" y2="0" gradientUnits="userSpaceOnUse">
${lineStops}
    </linearGradient>
    <clipPath id="${uid}c">
      <circle cx="${cx}" cy="${cy}" r="${r}" />
    </clipPath>
  </defs>
  <style>
    .fl { animation: fl ${floatDur}s ease-in-out ${floatDelay}s infinite; }
    .sp { fill: ${pal.spark}; animation: tw 3.8s ease-in-out infinite; }
    .dt { fill: ${pal.spark}; }
    .lbl { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif; font-size: 11px; font-weight: 500; fill: #7486A6; letter-spacing: 0.1px; }
    @media (prefers-color-scheme: dark) {
      .sp, .dt { fill: ${pal.sparkDark}; }
      .lbl { fill: #D8E4F8; }
    }
    @keyframes fl { 0%, 100% { transform: translateY(0px); } 50% { transform: translateY(-1.5px); } }
    @keyframes tw { 0%, 100% { opacity: 0.32; } 50% { opacity: 0.95; } }
    @media (prefers-reduced-motion: reduce) { .fl, .sp { animation: none; } }
  </style>
  <path d="${nebPath}" fill="none" stroke="url(#${uid}n)" stroke-width="34" stroke-linecap="butt" />
  <path d="${nebPath}" fill="none" stroke="url(#${uid}n)" stroke-width="18" stroke-linecap="butt" />
  <path d="${constPath}" fill="none" stroke="url(#${uid}l)" stroke-width="1.15" stroke-dasharray="2.5 3.5" />
${dustMarkup}
${sparkleMarkup}
  <g class="fl">
    <circle cx="${cx}" cy="${cy}" r="${glowR}" fill="url(#${uid}g)" />
${orbitMarkup}
    <image href="${dataUri}" xlink:href="${dataUri}" x="${(cx - r).toFixed(1)}" y="${(cy - r).toFixed(1)}" width="${(r * 2).toFixed(1)}" height="${(r * 2).toFixed(1)}" preserveAspectRatio="xMidYMid slice" clip-path="url(#${uid}c)" />
    <circle cx="${cx}" cy="${cy}" r="${(r - 0.7).toFixed(1)}" fill="none" stroke="${pal.c2}" stroke-opacity="0.22" stroke-width="1.2" />
    <circle cx="${cx}" cy="${cy}" r="${r}" fill="none" stroke="url(#${uid}r)" stroke-width="1.5" />
  </g>
  <text class="lbl" x="${cx}" y="${labelY}" text-anchor="middle">${escapeXml(displayName)}</text>
</svg>
`
}

function formatTooltip(contributor, lang) {
  const labels = lang === 'zh' ? CONTRIB_LABELS_ZH : CONTRIB_LABELS_EN
  const sep = lang === 'zh' ? '、' : ', '
  const types = [...new Set(contributor.contributions.map(c => (typeof c === 'string' ? c : c.type)))]
    .map(t => labels[t] || t)
    .join(sep)
  const display = contributor.name || contributor.login
  const handle = display === contributor.login ? display : `${display} (@${contributor.login})`
  return `${handle} - ${types}`
}

// Concatenate links with ZERO inter-tag whitespace so adjacent constellation tiles fuse seamlessly!
function buildGalaxyHtml(rows, lang) {
  const rowBlocks = rows.map(row =>
    '  ' +
    row
      .map(c => {
        const title = escapeXml(formatTooltip(c, lang))
        const alt = escapeXml(c.name || c.login)
        const file = `docs/contributors/${encodeURIComponent(c.login)}.svg`
        return `<a href="https://github.com/${encodeURIComponent(c.login)}" title="${title}"><img src="${file}" width="${TILE_W}" height="${TILE_H}" alt="${alt}" /></a>`
      })
      .join(''),
  )
  return `<p align="center">\n${rowBlocks.join('\n  <br />\n')}\n</p>`
}

function replaceBlock(content, startMarker, endMarker, replacement) {
  const startIdx = content.indexOf(startMarker)
  const endIdx = content.indexOf(endMarker)
  if (startIdx === -1 || endIdx === -1 || endIdx < startIdx) {
    throw new Error(`Missing markers ${startMarker} .. ${endMarker}`)
  }
  const before = content.slice(0, startIdx + startMarker.length)
  const after = content.slice(endIdx)
  const eol = content.includes('\r\n') ? '\r\n' : '\n'
  const normalized = replacement.replace(/\r?\n/g, eol)
  return `${before}${eol}${normalized}${eol}${after}`
}

function stripDetailsSection(content) {
  return content.replace(/\r?\n\r?\n<details>[\s\S]*?<\/details>/g, '')
}

async function main() {
  const rc = JSON.parse(readFileSync(rcPath, 'utf8'))
  const contributors = rc.contributors || []
  mkdirSync(outDir, { recursive: true })

  const dataUris = await Promise.all(contributors.map(fetchAvatarDataUri))
  const rows = buildGalaxyRows(contributors)

  const expectedFiles = new Set()
  let startIdx = 0
  let totalBytes = 0
  for (let rowIdx = 0; rowIdx < rows.length; rowIdx++) {
    const row = rows[rowIdx]
    const geom = computeRowGeometry(row, rowIdx, startIdx)
    for (let colIdx = 0; colIdx < geom.length; colIdx++) {
      const node = geom[colIdx]
      const svg = buildStarSvg(node, dataUris[node.globalIdx])
      const fileName = `${node.contributor.login}.svg`
      expectedFiles.add(fileName)
      writeFileSync(join(outDir, fileName), svg, 'utf8')
      totalBytes += Buffer.byteLength(svg, 'utf8')
    }
    startIdx += row.length
  }

  for (const f of readdirSync(outDir)) {
    if (f.endsWith('.svg') && !expectedFiles.has(f)) {
      unlinkSync(join(outDir, f))
    }
  }

  const badgeHtml = `    <a href="#contributors"><img alt="Contributors" src="https://img.shields.io/badge/Contributors-${contributors.length}-007AFF?style=flat-square" /></a>`

  for (const [filePath, lang] of [
    [readmeZhPath, 'zh'],
    [readmeEnPath, 'en'],
  ]) {
    let text = readFileSync(filePath, 'utf8')
    text = replaceBlock(
      text,
      '<!-- ALL-CONTRIBUTORS-BADGE:START - Do not remove or modify this section -->',
      '    <!-- ALL-CONTRIBUTORS-BADGE:END -->',
      badgeHtml,
    )
    const galaxyBlock = [
      '<!-- prettier-ignore-start -->',
      '<!-- markdownlint-disable -->',
      buildGalaxyHtml(rows, lang),
      '<!-- markdownlint-restore -->',
      '<!-- prettier-ignore-end -->',
    ].join('\n')
    text = replaceBlock(
      text,
      '<!-- ALL-CONTRIBUTORS-LIST:START - Do not remove or modify this section -->',
      '<!-- ALL-CONTRIBUTORS-LIST:END -->',
      galaxyBlock,
    )
    text = stripDetailsSection(text)
    writeFileSync(filePath, text, 'utf8')
  }

  console.log(
    `Generated ${contributors.length} seamless star-river SVGs in docs/contributors/ (${(totalBytes / 1024).toFixed(1)} KB total, rows=${rows.map(r => r.length).join('+')})`,
  )
}

main().catch(err => {
  console.error(err)
  process.exit(1)
})
