import React, { useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacIcon, type HacGlyph } from '@/prism/HacIcon'
import { PrismDialog, PrismPillButton, TinyTagPill } from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'

export const ONBOARDING_STORAGE_KEY = 'hacbox:onboardingDone:v1'
export const TUN_PROMPT_STORAGE_KEY = 'hacbox:tunSetupPrompted:v1'

type StarterPreset = 'sys_bridge' | 'sys_only' | 'tun'

interface ModeCardCopy {
  glyph: HacGlyph
  title: string
  badge: string
  badgeColor?: string
  desc: string
}

interface PresetCardCopy {
  id: StarterPreset
  glyph: HacGlyph
  title: string
  badge?: string
  badgeColor?: string
  desc: string
  needsPrivilege: boolean
}

interface OnboardingCopy {
  step1Title: string
  step2Title: string
  stepIndicator: (step: number) => string
  independenceNote: string
  modes: ModeCardCopy[]
  presets: PresetCardCopy[]
  authHint: string
  skip: string
  back: string
  next: string
  finish: string
  finishAndAuth: string
}

function getOnboardingCopy(lang: string, isWindows: boolean): OnboardingCopy {
  const isEn =
    lang === 'EN' ||
    (lang === 'SYSTEM' && typeof navigator !== 'undefined' && !navigator.language.toLowerCase().startsWith('zh'))
  const isTw =
    lang === 'ZH_TW' ||
    (lang === 'SYSTEM' &&
      typeof navigator !== 'undefined' &&
      (navigator.language.toLowerCase().startsWith('zh-tw') || navigator.language.toLowerCase().startsWith('zh-hk')))

  if (isEn) {
    return {
      step1Title: 'Welcome to HacBox',
      step2Title: 'Choose Your Starting Setup',
      stepIndicator: (s) => `Step ${s} of 2`,
      independenceNote: isWindows
        ? 'System Proxy, App Bridge and TUN Mode work independently.'
        : 'System Proxy and TUN Mode can be used separately or together.',
      modes: [
        {
          glyph: 'LocalProxy',
          title: 'System Proxy',
          badge: 'Browsers & Apps',
          badgeColor: 'var(--hb-primary)',
          desc: 'Sets the OS HTTP/SOCKS5 proxy port. Zero driver overhead; Chrome, Edge, and proxy-aware apps route automatically.'
        },
        ...(isWindows
          ? [
              {
                glyph: 'Apps' as HacGlyph,
                title: 'App Bridge',
                badge: 'Windows Pick',
                badgeColor: 'var(--hb-green)',
                desc: 'Captures only checked non-proxy-aware apps (Antigravity, Git, CLI, games) without a virtual NIC. Can run alongside System Proxy.'
              }
            ]
          : []),
        {
          glyph: 'Bolt',
          title: 'TUN Mode',
          badge: 'Full-Device NIC',
          desc: isWindows
            ? 'Creates a virtual NIC to capture all traffic including hidden child processes and UDP. Mutually exclusive with App Bridge.'
            : 'Creates a virtual NIC to capture all traffic including terminals, IDEs, and UDP. Supports per-app bypass or allowlist.'
        }
      ],
      presets: isWindows
        ? [
            {
              id: 'sys_bridge',
              glyph: 'Apps',
              title: 'System Proxy + App Bridge',
              badge: 'Recommended',
              badgeColor: 'var(--hb-green)',
              desc: 'Browsers use System Proxy; check Antigravity, Git, or CLI tools in App Bridge as needed.',
              needsPrivilege: true
            },
            {
              id: 'sys_only',
              glyph: 'LocalProxy',
              title: 'System Proxy Only',
              badge: 'No UAC',
              desc: 'Lightweight start with zero drivers. Routes browsers and apps that obey Windows proxy settings.',
              needsPrivilege: false
            },
            {
              id: 'tun',
              glyph: 'Bolt',
              title: 'TUN Mode',
              badge: 'Whole Machine',
              desc: 'Captures every app and UDP game via virtual NIC; exclude apps anytime in TUN Per-App.',
              needsPrivilege: true
            }
          ]
        : [
            {
              id: 'sys_only',
              glyph: 'LocalProxy',
              title: 'System Proxy Only',
              badge: 'Recommended',
              badgeColor: 'var(--hb-green)',
              desc: 'Zero extra authorization. Works immediately for browsers and proxy-aware macOS apps.',
              needsPrivilege: false
            },
            {
              id: 'tun',
              glyph: 'Bolt',
              title: 'TUN Mode',
              badge: 'Whole Machine',
              desc: 'Captures terminals, IDEs, and non-proxy-aware tools via utun virtual interface.',
              needsPrivilege: true
            }
          ],
      authHint: isWindows
        ? 'Requires one-time UAC approval to install HacBoxCoreService.'
        : 'Requires one-time administrator password to grant TUN permission.',
      skip: 'Skip',
      back: 'Back',
      next: 'Next',
      finish: 'Get Started',
      finishAndAuth: 'Authorize & Start'
    }
  }

  if (isTw) {
    return {
      step1Title: '歡迎使用 HacBox',
      step2Title: '選擇初始代理方式',
      stepIndicator: (s) => `第 ${s} / 2 步`,
      independenceNote: isWindows
        ? '三個開關彼此獨立，系統代理不是透明代理或 TUN 模式的前提，隨時可在儀表板自由組合。'
        : '系統代理與 TUN 模式可以單獨使用，也可以同時開啟。',
      modes: [
        {
          glyph: 'LocalProxy',
          title: '系統代理',
          badge: '瀏覽器與常規軟體',
          badgeColor: 'var(--hb-primary)',
          desc: '設定系統 HTTP / SOCKS5 代理連接埠，無需驅動、零開銷，瀏覽器與常規桌面軟體會自動生效。'
        },
        ...(isWindows
          ? [
              {
                glyph: 'Apps' as HacGlyph,
                title: '透明代理',
                badge: 'Windows 推薦搭配',
                badgeColor: 'var(--hb-green)',
                desc: '按處理程序精準接管不走系統代理的軟體（Antigravity、Git、終端 CLI 等），不建虛擬網卡，可與系統代理同開。'
              }
            ]
          : []),
        {
          glyph: 'Bolt',
          title: 'TUN 模式',
          badge: '全機虛擬網卡',
          desc: isWindows
            ? '建立虛擬網卡接管整機流量（含未知子處理程序與 UDP），與透明代理互斥，支援 TUN 分應用。'
            : '建立虛擬網卡接管整機流量（含終端、IDE 與 UDP），支援在 TUN 分應用中設定略過或僅代理名單。'
        }
      ],
      presets: isWindows
        ? [
            {
              id: 'sys_bridge',
              glyph: 'Apps',
              title: '系統代理 + 透明代理',
              badge: '日常推薦',
              badgeColor: 'var(--hb-green)',
              desc: '網頁走系統代理，不服從系統代理的軟體在「透明代理」單獨勾選，穩定不搶網。',
              needsPrivilege: true
            },
            {
              id: 'sys_only',
              glyph: 'LocalProxy',
              title: '僅系統代理',
              badge: '免權限',
              desc: '無需安裝系統服務，立即代理瀏覽器及支援系統代理的常規應用。',
              needsPrivilege: false
            },
            {
              id: 'tun',
              glyph: 'Bolt',
              title: 'TUN 模式',
              badge: '全機接管',
              desc: '單開虛擬網卡兜底整機與 UDP 流量，可在「TUN 分應用」中按需略過指定軟體。',
              needsPrivilege: true
            }
          ]
        : [
            {
              id: 'sys_only',
              glyph: 'LocalProxy',
              title: '僅系統代理',
              badge: '快速上手',
              badgeColor: 'var(--hb-green)',
              desc: '免授權即可使用，瀏覽器與常規 macOS 應用自動走代理。',
              needsPrivilege: false
            },
            {
              id: 'tun',
              glyph: 'Bolt',
              title: 'TUN 模式',
              badge: '全機接管',
              desc: '接管終端、IDE 等不走系統代理的流量，支援 TUN 分應用。',
              needsPrivilege: true
            }
          ],
      authHint: isWindows
        ? '此方案需要一次 UAC 授權以安裝 HacBoxCoreService 系統服務。'
        : '此方案需要一次管理員授權以啟用 TUN 虛擬網卡。',
      skip: '略過',
      back: '上一步',
      next: '下一步',
      finish: '開始使用',
      finishAndAuth: '授權並開始'
    }
  }

  return {
    step1Title: '欢迎使用 HacBox',
    step2Title: '选择你的起步方式',
    stepIndicator: (s) => `第 ${s} / 2 步`,
    independenceNote: isWindows
      ? '三个开关彼此独立，「系统代理」不是透明代理或 TUN 模式的前提，之后随时可在仪表盘自由切换。'
      : '系统代理和 TUN 模式可以单独使用，也可以同时开启。',
    modes: [
      {
        glyph: 'LocalProxy',
        title: '系统代理',
        badge: '浏览器与常规软件',
        badgeColor: 'var(--hb-primary)',
        desc: '写入系统 HTTP / SOCKS5 代理端口，无需驱动、零额外开销，Chrome / Edge 等常规软件自动生效。'
      },
      ...(isWindows
        ? [
            {
              glyph: 'Apps' as HacGlyph,
              title: '透明代理',
              badge: 'Windows 推荐搭配',
              badgeColor: 'var(--hb-green)',
              desc: '按进程精准接管不服从系统代理的程序（如 Antigravity、Git、终端 CLI），不建虚拟网卡，可与系统代理同时开启。'
            }
          ]
        : []),
      {
        glyph: 'Bolt',
        title: 'TUN 模式',
        badge: '全机虚拟网卡',
        desc: isWindows
          ? '创建虚拟网卡接管整机流量（含隐藏子进程与 UDP），与透明代理互斥，可在 TUN 分应用中单独配置名单。'
          : '创建虚拟网卡接管整机流量（含终端、IDE 与 UDP），可在 TUN 分应用中单独设置绕过或仅代理名单。'
      }
    ],
    presets: isWindows
      ? [
          {
            id: 'sys_bridge',
            glyph: 'Apps',
            title: '系统代理 + 透明代理',
            badge: '日常推荐',
            badgeColor: 'var(--hb-green)',
            desc: '浏览器走系统代理，不服从系统代理的软件在「透明代理」按需勾选，稳定不抢网。',
            needsPrivilege: true
          },
          {
            id: 'sys_only',
            glyph: 'LocalProxy',
            title: '仅系统代理',
            badge: '免权限',
            desc: '无需安装系统服务与 UAC 授权，仅代理浏览器和支持系统代理的桌面软件。',
            needsPrivilege: false
          },
          {
            id: 'tun',
            glyph: 'Bolt',
            title: 'TUN 模式',
            badge: '全机兜底',
            desc: '关闭系统代理并由虚拟网卡接管整机与 UDP 流量，可在「TUN 分应用」排除指定软件。',
            needsPrivilege: true
          }
        ]
      : [
          {
            id: 'sys_only',
            glyph: 'LocalProxy',
            title: '仅系统代理',
            badge: '快速上手',
            badgeColor: 'var(--hb-green)',
            desc: '无需管理员授权，浏览器与支持系统代理的 macOS 应用立即可用。',
            needsPrivilege: false
          },
          {
            id: 'tun',
            glyph: 'Bolt',
            title: 'TUN 模式',
            badge: '全机接管',
            desc: '接管终端、IDE 等不走系统代理的程序流量，支持 TUN 分应用。',
            needsPrivilege: true
          }
        ],
    authHint: isWindows
      ? '选择此方案将弹出一次 UAC 授权以安装 HacBoxCoreService 后台服务。'
      : '选择此方案需要一次管理员授权以启用 TUN 虚拟网卡。',
    skip: '跳过',
    back: '上一步',
    next: '下一步',
    finish: '开始使用',
    finishAndAuth: '授权并开始'
  }
}

export const OnboardingDialog: React.FC = () => {
  const open = useAppStore((s) => s.onboardingOpen)
  const closeOnboarding = useAppStore((s) => s.closeOnboarding)
  const settings = useAppStore((s) => s.settings)
  const privilege = useAppStore((s) => s.privilege)
  const meta = useAppStore((s) => s.meta)
  const installPrivilege = useAppStore((s) => s.installPrivilege)
  const updateSettings = useAppStore((s) => s.updateSettings)

  const isWindows = (privilege?.platform || meta?.platform) !== 'darwin'
  const lang = settings?.language || 'ZH_CN'
  const strings = resolveStrings(lang)
  const copy = getOnboardingCopy(lang, isWindows)

  const [step, setStep] = useState<1 | 2>(1)
  const [preset, setPreset] = useState<StarterPreset>(() => (isWindows ? 'sys_bridge' : 'sys_only'))
  const [busy, setBusy] = useState(false)

  const activePreset = copy.presets.find((p) => p.id === preset) || copy.presets[0]
  const requiresAuthNow = Boolean(activePreset.needsPrivilege && privilege && !privilege.tunReady)

  const markDoneAndClose = () => {
    localStorage.setItem(ONBOARDING_STORAGE_KEY, '1')
    localStorage.setItem(TUN_PROMPT_STORAGE_KEY, '1')
    setStep(1)
    closeOnboarding()
  }

  const handleFinish = async () => {
    setBusy(true)
    try {
      if (requiresAuthNow) {
        const ok = await installPrivilege()
        if (!ok) {
          setBusy(false)
          return
        }
      }
      const nextPatch =
        activePreset.id === 'sys_bridge'
          ? { systemProxyEnabled: true, winBridgeEnabled: true, tunEnabled: false }
          : activePreset.id === 'sys_only'
            ? { systemProxyEnabled: true, winBridgeEnabled: false, tunEnabled: false }
            : { systemProxyEnabled: false, winBridgeEnabled: false, tunEnabled: true }
      const changed =
        settings?.systemProxyEnabled !== nextPatch.systemProxyEnabled ||
        settings?.winBridgeEnabled !== nextPatch.winBridgeEnabled ||
        settings?.tunEnabled !== nextPatch.tunEnabled
      if (changed) {
        const needsReload =
          settings?.winBridgeEnabled !== nextPatch.winBridgeEnabled ||
          settings?.tunEnabled !== nextPatch.tunEnabled
        await updateSettings(nextPatch, needsReload)
      }
      markDoneAndClose()
    } finally {
      setBusy(false)
    }
  }

  return (
    <PrismDialog
      open={open}
      title={step === 1 ? copy.step1Title : copy.step2Title}
      onClose={busy ? () => undefined : markDoneAndClose}
      widthClass="max-w-xl"
    >
      <div className="space-y-4">
        {/* Step Progress Bar */}
        <div className="flex items-center justify-between gap-3">
          <span className="text-[12px] font-medium" style={{ color: 'var(--hb-text-muted)' }}>
            {copy.stepIndicator(step)}
          </span>
          <div className="flex items-center gap-1.5">
            {[1, 2].map((n) => (
              <span
                key={n}
                className="h-1.5 rounded-full hb-interactive"
                style={{
                  width: step === n ? 24 : 8,
                  backgroundColor: step === n ? 'var(--hb-primary)' : 'var(--hb-inset)'
                }}
              />
            ))}
          </div>
        </div>

        {step === 1 ? (
          <div key="step-1" className="space-y-3 hb-page-enter">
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
                    <p className="text-[12.5px] leading-relaxed" style={{ color: 'var(--hb-text-muted)' }}>
                      {m.desc}
                    </p>
                  </div>
                </div>
              ))}
            </div>

            <div
              className="rounded-[14px] px-3.5 py-2.5 text-[12px] leading-relaxed flex items-start gap-2"
              style={{
                backgroundColor: 'rgba(var(--hb-primary-rgb), 0.07)',
                border: '1px solid rgba(var(--hb-primary-rgb), 0.14)',
                color: 'var(--hb-text)'
              }}
            >
              <HacIcon glyph="Info" size={15} color="var(--hb-primary)" className="mt-0.5 shrink-0" />
              <span>{copy.independenceNote}</span>
            </div>
          </div>
        ) : (
          <div key="step-2" className="space-y-3 hb-page-enter">
            <div className="space-y-2.5">
              {copy.presets.map((item) => {
                const selected = item.id === activePreset.id
                return (
                  <button
                    key={item.id}
                    type="button"
                    disabled={busy}
                    onClick={() => setPreset(item.id)}
                    className="w-full text-left rounded-[18px] p-3.5 flex items-start gap-3.5 hb-interactive cursor-pointer active:scale-[0.992]"
                    style={{
                      backgroundColor: selected ? 'rgba(var(--hb-primary-rgb), 0.09)' : 'var(--hb-block)',
                      border: selected
                        ? '1.5px solid var(--hb-primary)'
                        : '1.5px solid var(--hb-card-border)'
                    }}
                  >
                    <div
                      className="h-9 w-9 rounded-[11px] flex items-center justify-center shrink-0 mt-0.5"
                      style={{
                        backgroundColor: selected ? 'var(--hb-primary)' : 'var(--hb-card)',
                        color: selected ? 'var(--hb-on-primary)' : 'var(--hb-text-muted)'
                      }}
                    >
                      <HacIcon glyph={item.glyph} size={18} />
                    </div>
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span
                          className="text-[14px] font-semibold"
                          style={{ color: selected ? 'var(--hb-primary)' : 'var(--hb-text)' }}
                        >
                          {item.title}
                        </span>
                        {item.badge && <TinyTagPill text={item.badge} accentColor={item.badgeColor} />}
                      </div>
                      <p className="text-[12.5px] leading-relaxed" style={{ color: 'var(--hb-text-muted)' }}>
                        {item.desc}
                      </p>
                    </div>
                    <div
                      className="h-5 w-5 rounded-full flex items-center justify-center shrink-0 mt-1"
                      style={{
                        backgroundColor: selected ? 'var(--hb-primary)' : 'transparent',
                        border: selected ? '1.8px solid var(--hb-primary)' : '1.8px solid var(--hb-text-faint)'
                      }}
                    >
                      {selected && <HacIcon glyph="Check" size={11} color="var(--hb-on-primary)" />}
                    </div>
                  </button>
                )
              })}
            </div>

            {requiresAuthNow && (
              <div
                className="rounded-[14px] px-3.5 py-2.5 text-[12px] leading-relaxed flex items-start gap-2"
                style={{
                  backgroundColor: 'rgba(235, 124, 22, 0.10)',
                  border: '1px solid rgba(235, 124, 22, 0.18)',
                  color: 'var(--hb-text)'
                }}
              >
                <HacIcon glyph="Key" size={15} color="var(--hb-amber)" className="mt-0.5 shrink-0" />
                <span>{copy.authHint}</span>
              </div>
            )}
          </div>
        )}

        {/* Footer Actions */}
        <div className="flex items-center justify-between pt-1">
          <PrismPillButton variant="ghost" size="sm" disabled={busy} onClick={markDoneAndClose}>
            {copy.skip}
          </PrismPillButton>

          <div className="flex items-center gap-2">
            {step === 2 && (
              <PrismPillButton variant="secondary" size="sm" disabled={busy} onClick={() => setStep(1)}>
                {copy.back}
              </PrismPillButton>
            )}
            {step === 1 ? (
              <PrismPillButton variant="primary" size="sm" onClick={() => setStep(2)}>
                {copy.next}
              </PrismPillButton>
            ) : (
              <PrismPillButton
                variant="primary"
                size="sm"
                glyph={requiresAuthNow ? 'Key' : 'Check'}
                disabled={busy}
                onClick={() => void handleFinish()}
              >
                {busy
                  ? strings.authorizing
                  : requiresAuthNow
                    ? copy.finishAndAuth
                    : copy.finish}
              </PrismPillButton>
            )}
          </div>
        </div>
      </div>
    </PrismDialog>
  )
}
