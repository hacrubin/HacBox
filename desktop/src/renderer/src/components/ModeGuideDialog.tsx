import React from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacIcon, type HacGlyph } from '@/prism/HacIcon'
import { PrismDialog, PrismPillButton, TinyTagPill } from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'

interface GuideModeItem {
  glyph: HacGlyph
  title: string
  badge: string
  badgeColor?: string
  summary: string
  detail: string
}

interface GuideCopy {
  modes: GuideModeItem[]
  comboLabel: string
  comboBody: string
  tipLabel: string
  tipBody: string
}

function getGuideCopy(lang: string, isWindows: boolean): GuideCopy {
  const isEn = lang === 'EN' || (lang === 'SYSTEM' && typeof navigator !== 'undefined' && !navigator.language.toLowerCase().startsWith('zh'))
  const isTw =
    lang === 'ZH_TW' ||
    (lang === 'SYSTEM' &&
      typeof navigator !== 'undefined' &&
      (navigator.language.toLowerCase().startsWith('zh-tw') || navigator.language.toLowerCase().startsWith('zh-hk')))

  if (isEn) {
    const modes: GuideModeItem[] = [
      {
        glyph: 'LocalProxy',
        title: 'System Proxy',
        badge: 'Browsers & Apps',
        badgeColor: 'var(--hb-primary)',
        summary: 'Routes Chrome, Edge, and proxy-aware desktop apps through the local HTTP/SOCKS5 port.',
        detail: 'Zero driver overhead. Best kept on for daily browsing.'
      },
      ...(isWindows
        ? [
            {
              glyph: 'Apps' as HacGlyph,
              title: 'App Bridge',
              badge: 'Recommended Pair',
              badgeColor: 'var(--hb-green)',
              summary: 'Transparently captures only the apps you check (Antigravity, Git, CLI tools, games) without creating a virtual NIC.',
              detail: 'Works alongside System Proxy. Supports 1-click CLI config sync for Git, npm, pip, and Cargo/Go.'
            }
          ]
        : []),
      {
        glyph: 'Bolt',
        title: 'TUN Mode',
        badge: 'Full-Device NIC',
        summary: 'Creates a virtual network interface to capture all system traffic, including hidden child processes and UDP.',
        detail: isWindows
          ? 'Mutually exclusive with App Bridge. Configure Bypass / Proxy-Only lists independently in TUN Per-App.'
          : 'Configure Bypass / Proxy-Only rules independently in TUN Per-App.'
      }
    ]
    return {
      modes,
      comboLabel: 'Recommended Setup',
      comboBody: isWindows
        ? 'Each mode works independently (System Proxy is not required by the others). For daily use, keep System Proxy + App Bridge together; switch to TUN Mode alone when you need whole-machine capture or UDP games.'
        : 'System Proxy and TUN Mode work independently. Keep System Proxy on for browsers, or switch to TUN Mode when non-proxy-aware terminals or IDEs need routing.',
      tipLabel: 'Quick Discovery',
      tipBody: 'If an app fails to route, open Tools → Connections to inspect its active process and click "+ Add to Bridge / TUN".'
    }
  }

  if (isTw) {
    const modes: GuideModeItem[] = [
      {
        glyph: 'LocalProxy',
        title: '系統代理',
        badge: '瀏覽器與常規軟體',
        badgeColor: 'var(--hb-primary)',
        summary: '設定系統 HTTP / SOCKS5 代理連接埠，瀏覽器及支援系統代理的桌面軟體會自動套用。',
        detail: '無需驅動、零額外開銷，建議日常常駐開啟。'
      },
      ...(isWindows
        ? [
            {
              glyph: 'Apps' as HacGlyph,
              title: '透明代理',
              badge: 'Windows 推薦搭配',
              badgeColor: 'var(--hb-green)',
              summary: '針對不走系統代理的軟體（如 Antigravity、Git、終端 CLI、遊戲客戶端）按處理程序精準接管並嗅探網域。',
              detail: '不建立虛擬網卡，可與「系統代理」同時開啟；支援一鍵「同步設定」寫入本地工具。'
            }
          ]
        : []),
      {
        glyph: 'Bolt',
        title: 'TUN 模式',
        badge: '全機虛擬網卡',
        summary: '建立虛擬網卡接管整機流量（含未知子處理程序與 UDP），適合需要全局兜底的場景。',
        detail: isWindows
          ? '與「透明代理」互斥；可在「TUN 分應用」中單獨設定略過或僅代理名單。'
          : '可在「TUN 分應用」中單獨設定略過或僅代理名單。'
      }
    ]
    return {
      modes,
      comboLabel: '日常推薦組合',
      comboBody: isWindows
        ? '三個開關可獨立啟用（系統代理並非透明代理或 TUN 的前提）。日常推薦「系統代理 + 透明代理」同開；若需整機接管或 UDP 遊戲，可單開「TUN 模式」。'
        : '系統代理與 TUN 模式可獨立啟用。日常開啟「系統代理」，需接管終端或 IDE 時可單開「TUN 模式」。',
      tipLabel: '排障小技巧',
      tipBody: '若某軟體仍走不通，前往「工具 → 活躍連線」檢視實際連網的處理程序，點擊「+ 加入透明代理 / TUN 分應用」即可一鍵收錄。'
    }
  }

  const modes: GuideModeItem[] = [
    {
      glyph: 'LocalProxy',
      title: '系统代理',
      badge: '浏览器与常规软件',
      badgeColor: 'var(--hb-primary)',
      summary: '设置系统 HTTP / SOCKS5 代理端口，Chrome、Edge 及支持系统代理的常规桌面软件会自动生效。',
      detail: '无需驱动、零额外开销，适合日常常驻开启。'
    },
    ...(isWindows
      ? [
          {
            glyph: 'Apps' as HacGlyph,
            title: '透明代理',
            badge: 'Windows 推荐搭配',
            badgeColor: 'var(--hb-green)',
            summary: '针对不服从系统代理的程序（如 Antigravity、Git、终端 CLI、游戏客户端），按进程精准接管并自动嗅探域名。',
            detail: '不创建虚拟网卡，可与「系统代理」同时开启；支持一键「同步配置」写入 Git / npm / pip 等本地工具。'
          }
        ]
      : []),
    {
      glyph: 'Bolt',
      title: 'TUN 模式',
      badge: '全机虚拟网卡',
      summary: '创建虚拟网卡接管整机流量（含隐藏子进程与 UDP），适合需要全机兜底或外服游戏的场景。',
      detail: isWindows
        ? '与「透明代理」互斥；可在「TUN 分应用」单独设置绕过或仅代理白名单。'
        : '可在「TUN 分应用」单独设置绕过或仅代理白名单。'
    }
  ]
  return {
    modes,
    comboLabel: '日常推荐组合',
    comboBody: isWindows
      ? '三个开关互相独立（系统代理并非另外两种的前提）。日常推荐「系统代理 + 透明代理」同开；若需整机兜底或 UDP 游戏，直接单开「TUN 模式」即可。'
      : '系统代理与 TUN 模式互相独立。日常开启「系统代理」，需要接管终端或底层不走代理的程序时可单开「TUN 模式」。',
    tipLabel: '排障小技巧',
    tipBody: '若某软件走不通，去「工具 → 活跃连接」找到实际连网进程，点击「+ 加入透明代理 / 加入 TUN 分应用」即可一键收录。'
  }
}

export const ModeGuideDialog: React.FC = () => {
  const open = useAppStore((s) => s.guideOpen)
  const closeGuide = useAppStore((s) => s.closeGuide)
  const openOnboarding = useAppStore((s) => s.openOnboarding)
  const settings = useAppStore((s) => s.settings)
  const privilege = useAppStore((s) => s.privilege)
  const meta = useAppStore((s) => s.meta)

  const lang = settings?.language || 'ZH_CN'
  const strings = resolveStrings(lang)
  const isWindows = (privilege?.platform || meta?.platform) !== 'darwin'
  const copy = getGuideCopy(lang, isWindows)
  const isEn =
    lang === 'EN' ||
    (lang === 'SYSTEM' && typeof navigator !== 'undefined' && !navigator.language.toLowerCase().startsWith('zh'))
  const isTw =
    lang === 'ZH_TW' ||
    (lang === 'SYSTEM' &&
      typeof navigator !== 'undefined' &&
      (navigator.language.toLowerCase().startsWith('zh-tw') || navigator.language.toLowerCase().startsWith('zh-hk')))
  const rerunLabel = isEn ? 'Setup Wizard' : isTw ? '重新引導' : '重新配置引导'

  return (
    <PrismDialog open={open} title={strings.usageGuideTitle} onClose={closeGuide} widthClass="max-w-xl">
      <div className="space-y-3.5">
        <div className="space-y-2.5">
          {copy.modes.map((m) => (
            <div
              key={m.title}
              className="rounded-[18px] p-3.5 flex items-start gap-3.5"
              style={{
                backgroundColor: 'var(--hb-block)',
                border: '1px solid var(--hb-card-border)'
              }}
            >
              <div
                className="h-9 w-9 rounded-[11px] flex items-center justify-center shrink-0 mt-0.5"
                style={{
                  backgroundColor: 'rgba(var(--hb-primary-rgb), 0.12)',
                  color: 'var(--hb-primary)'
                }}
              >
                <HacIcon glyph={m.glyph} size={18} />
              </div>
              <div className="min-w-0 flex-1 space-y-1">
                <div className="flex items-center gap-2 flex-wrap">
                  <span className="text-[14px] font-semibold">{m.title}</span>
                  <TinyTagPill text={m.badge} accentColor={m.badgeColor} />
                </div>
                <p className="text-[12.5px] leading-relaxed" style={{ color: 'var(--hb-text)' }}>
                  {m.summary}
                </p>
                <p className="text-[11.5px] leading-relaxed" style={{ color: 'var(--hb-text-muted)' }}>
                  {m.detail}
                </p>
              </div>
            </div>
          ))}
        </div>

        <div
          className="rounded-[16px] px-4 py-3 space-y-2 text-[12px] leading-relaxed"
          style={{
            backgroundColor: 'rgba(var(--hb-primary-rgb), 0.07)',
            border: '1px solid rgba(var(--hb-primary-rgb), 0.14)'
          }}
        >
          <div>
            <span className="font-semibold" style={{ color: 'var(--hb-primary)' }}>
              {copy.comboLabel}：
            </span>
            <span style={{ color: 'var(--hb-text)' }}>{copy.comboBody}</span>
          </div>
          <div>
            <span className="font-semibold" style={{ color: 'var(--hb-primary)' }}>
              {copy.tipLabel}：
            </span>
            <span style={{ color: 'var(--hb-text-muted)' }}>{copy.tipBody}</span>
          </div>
        </div>

        <div className="flex items-center justify-between pt-1">
          <PrismPillButton
            variant="ghost"
            size="sm"
            onClick={() => {
              closeGuide()
              openOnboarding()
            }}
          >
            {rerunLabel}
          </PrismPillButton>
          <PrismPillButton variant="primary" size="sm" onClick={closeGuide}>
            {strings.done}
          </PrismPillButton>
        </div>
      </div>
    </PrismDialog>
  )
}
