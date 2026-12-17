import React, { useEffect, useRef, useState } from 'react'
import { ModeGuideDialog } from '@/components/ModeGuideDialog'
import { OnboardingDialog, ONBOARDING_STORAGE_KEY, TUN_PROMPT_STORAGE_KEY } from '@/components/OnboardingDialog'
import { Sidebar } from '@/components/Sidebar'
import { StartupUpdateDialog } from '@/components/StartupUpdateDialog'
import { resolveStrings } from '@/i18n/strings'
import { AppProxyPage } from '@/pages/AppProxyPage'
import { CloudSyncPage } from '@/pages/CloudSyncPage'
import { ConnectionsPage } from '@/pages/ConnectionsPage'
import { DashboardPage } from '@/pages/DashboardPage'
import { LogsPage } from '@/pages/LogsPage'
import { ProfilesPage } from '@/pages/ProfilesPage'
import { ProxiesPage } from '@/pages/ProxiesPage'
import { RoutingPage } from '@/pages/RoutingPage'
import { SettingsPage } from '@/pages/SettingsPage'
import { SingBoxDashboardPage } from '@/pages/SingBoxDashboardPage'
import { ToolsPage } from '@/pages/ToolsPage'
import { TrafficStatsPage } from '@/pages/TrafficStatsPage'
import { UpdatePage } from '@/pages/UpdatePage'
import { WinBridgePage } from '@/pages/WinBridgePage'
import { HacIcon } from '@/prism/HacIcon'
import { PrismViewportProvider } from '@/prism/PrismLayout'
import { PrismDialog, PrismPillButton, PrismToastHost } from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import { applyPrismTheme } from '@/theme/palettes'

export default function App(): React.ReactElement {
  const ready = useAppStore((s) => s.ready)
  const profiles = useAppStore((s) => s.profiles)
  const activeTab = useAppStore((s) => s.activeTab)
  const subPage = useAppStore((s) => s.subPage)
  const toolsDetail = useAppStore((s) => s.toolsDetail)
  const settings = useAppStore((s) => s.settings)
  const meta = useAppStore((s) => s.meta)
  const updateState = useAppStore((s) => s.updateState)
  const privilege = useAppStore((s) => s.privilege)
  const onboardingOpen = useAppStore((s) => s.onboardingOpen)
  const tunPromptOpen = useAppStore((s) => s.tunPromptOpen)
  const tunPromptTarget = useAppStore((s) => s.tunPromptTarget)
  const bootstrap = useAppStore((s) => s.bootstrap)
  const cycleSidebarMode = useAppStore((s) => s.cycleSidebarMode)
  const openOnboarding = useAppStore((s) => s.openOnboarding)
  const openTunPrompt = useAppStore((s) => s.openTunPrompt)
  const closeTunPrompt = useAppStore((s) => s.closeTunPrompt)
  const openSubPage = useAppStore((s) => s.openSubPage)
  const setUpdateTab = useAppStore((s) => s.setUpdateTab)
  const checkDesktopUpdateSilent = useAppStore((s) => s.checkDesktopUpdateSilent)
  const installPrivilege = useAppStore((s) => s.installPrivilege)
  const updateSettings = useAppStore((s) => s.updateSettings)
  const setAppForeground = useAppStore((s) => s.setAppForeground)
  const onHostNetworkChanged = useAppStore((s) => s.onHostNetworkChanged)

  const stageRef = useRef<HTMLElement>(null)
  const autoPromptCheckedRef = useRef(false)
  const startupUpdateCheckedRef = useRef(false)
  const [privBusy, setPrivBusy] = useState(false)
  const [sessionDismissedUpdateVersion, setSessionDismissedUpdateVersion] = useState('')
  const [systemDark, setSystemDark] = useState(
    () => window.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false
  )

  useEffect(() => {
    void bootstrap()
  }, [bootstrap])

  // Sync window foreground/visibility & host network changes with Android-aligned egress IP scheduler
  useEffect(() => {
    const onVis = () => setAppForeground(!document.hidden)
    const onFocus = () => setAppForeground(true)
    const onNet = () => onHostNetworkChanged()
    document.addEventListener('visibilitychange', onVis)
    window.addEventListener('focus', onFocus)
    window.addEventListener('online', onNet)
    const navConn = (navigator as Navigator & { connection?: EventTarget }).connection
    navConn?.addEventListener?.('change', onNet)
    return () => {
      document.removeEventListener('visibilitychange', onVis)
      window.removeEventListener('focus', onFocus)
      window.removeEventListener('online', onNet)
      navConn?.removeEventListener?.('change', onNet)
    }
  }, [setAppForeground, onHostNetworkChanged])

  // New users: launch 2-step 3-mode onboarding wizard; returning users: prompt only if service needs upgrade restart
  useEffect(() => {
    if (!ready || !privilege || autoPromptCheckedRef.current) return
    autoPromptCheckedRef.current = true
    const isReturningUser = profiles.length > 0 || privilege.serviceInstalled
    const onboardingDone = Boolean(localStorage.getItem(ONBOARDING_STORAGE_KEY)) || isReturningUser
    if (!onboardingDone) {
      openOnboarding()
      return
    }
    if (isReturningUser && !localStorage.getItem(ONBOARDING_STORAGE_KEY)) {
      localStorage.setItem(ONBOARDING_STORAGE_KEY, '1')
    }
    if (privilege.tunReady) return
    const alreadyPrompted = Boolean(localStorage.getItem(TUN_PROMPT_STORAGE_KEY)) || profiles.length > 0
    if (profiles.length > 0 && !localStorage.getItem(TUN_PROMPT_STORAGE_KEY)) {
      localStorage.setItem(TUN_PROMPT_STORAGE_KEY, '1')
    }
    if (!alreadyPrompted || privilege.serviceInstalled) {
      openTunPrompt(null)
    }
  }, [ready, privilege, profiles.length, openOnboarding, openTunPrompt])

  // Delayed, visibility-aware silent startup update check (at most once per renderer session; 6h cooldown in main).
  useEffect(() => {
    if (!ready || !settings || settings.autoCheckUpdate === false || startupUpdateCheckedRef.current) return
    let timer: ReturnType<typeof setTimeout> | null = null
    const schedule = () => {
      if (startupUpdateCheckedRef.current || document.hidden || timer !== null) return
      timer = setTimeout(() => {
        timer = null
        if (startupUpdateCheckedRef.current || document.hidden) return
        const latest = useAppStore.getState().settings
        if (latest?.autoCheckUpdate === false) return
        startupUpdateCheckedRef.current = true
        void checkDesktopUpdateSilent()
      }, 2500)
    }
    schedule()
    const onVis = () => {
      if (!document.hidden) schedule()
    }
    document.addEventListener('visibilitychange', onVis)
    return () => {
      document.removeEventListener('visibilitychange', onVis)
      if (timer !== null) clearTimeout(timer)
    }
  }, [ready, settings?.autoCheckUpdate, checkDesktopUpdateSilent])

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'b') {
        e.preventDefault()
        cycleSidebarMode(window.innerWidth < 780)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [cycleSidebarMode])

  useEffect(() => {
    const mq = window.matchMedia('(prefers-color-scheme: dark)')
    const listener = (e: MediaQueryListEvent) => setSystemDark(e.matches)
    mq.addEventListener('change', listener)
    return () => mq.removeEventListener('change', listener)
  }, [])

  useEffect(() => {
    const mode = settings?.themeMode || 'SYSTEM'
    const isDark = mode === 'DARK' || (mode === 'SYSTEM' && systemDark)
    const bg = applyPrismTheme(isDark, Boolean(settings?.pureBlackDark), settings?.seedColorIndex || 0)
    void window.hacbox.setThemeBackground(bg)
  }, [settings?.themeMode, settings?.pureBlackDark, settings?.seedColorIndex, systemDark])

  const strings = resolveStrings(settings?.language || 'ZH_CN')
  const isMac = privilege?.platform === 'darwin'
  const isUpgrade = Boolean(!isMac && privilege?.serviceInstalled && !privilege?.tunReady)

  const handleDismissTunPrompt = () => {
    localStorage.setItem(TUN_PROMPT_STORAGE_KEY, '1')
    closeTunPrompt()
  }

  const handleConfirmTunInstall = async () => {
    setPrivBusy(true)
    const ok = await installPrivilege()
    setPrivBusy(false)
    if (ok) {
      localStorage.setItem(TUN_PROMPT_STORAGE_KEY, '1')
      const target = tunPromptTarget
      closeTunPrompt()
      if (target === 'tun') {
        await updateSettings({ tunEnabled: true, winBridgeEnabled: false }, true)
      } else if (target === 'winbridge') {
        await updateSettings({ winBridgeEnabled: true, tunEnabled: false }, true)
      } else if (isUpgrade) {
        const st = useAppStore.getState()
        if (st.settings?.autoConnect && st.status?.state === 'STOPPED' && st.profiles.length > 0) {
          await st.toggleCore()
        }
      }
    }
  }

  const renderMainContent = () => {
    if (subPage === 'win_bridge') return <WinBridgePage />
    if (subPage === 'app_proxy') return <AppProxyPage />
    if (subPage === 'routing') return <RoutingPage />
    if (subPage === 'traffic_stats') return <TrafficStatsPage />
    if (subPage === 'connections') return <ConnectionsPage />
    if (subPage === 'logs') return <LogsPage />
    if (subPage === 'singbox_dashboard') return <SingBoxDashboardPage />
    if (subPage === 'cloud_sync') return <CloudSyncPage />
    if (subPage === 'updates') return <UpdatePage />
    if (subPage === 'settings') return <SettingsPage />

    if (activeTab === 'proxies') return <ProxiesPage />
    if (activeTab === 'profiles') return <ProfilesPage />
    if (activeTab === 'tools') return <ToolsPage />
    return <DashboardPage />
  }

  const pageKey = subPage ? `sub:${subPage}` : `tab:${activeTab}`
  const onUpdatesScreen = subPage === 'updates' || (activeTab === 'tools' && toolsDetail === 'updates')
  const latestUpdateVersion = updateState?.release?.latestVersion || ''
  const updateBusyPhase =
    updateState?.phase === 'DOWNLOADING' ||
    updateState?.phase === 'VERIFYING' ||
    updateState?.phase === 'INSTALLING'
  const showStartupUpdatePrompt = Boolean(
    ready &&
      settings &&
      settings.autoCheckUpdate !== false &&
      !onboardingOpen &&
      !tunPromptOpen &&
      !onUpdatesScreen &&
      !updateBusyPhase &&
      updateState?.hasUpdate &&
      latestUpdateVersion &&
      latestUpdateVersion !== (settings.dismissedUpdateVersion || '') &&
      latestUpdateVersion !== sessionDismissedUpdateVersion
  )

  return (
    <PrismViewportProvider stageRef={stageRef}>
      <div className="h-screen w-screen flex overflow-hidden" style={{ backgroundColor: 'var(--hb-page)' }}>
        <Sidebar />
        <main ref={stageRef} className="flex-1 min-w-0 h-full flex flex-col overflow-hidden">
          <div key={pageKey} data-page={subPage || activeTab} className="flex-1 min-h-0 flex flex-col hb-page-enter">
            {renderMainContent()}
          </div>
        </main>
        <PrismToastHost />
        <ModeGuideDialog />
        <OnboardingDialog />
        <StartupUpdateDialog
          open={showStartupUpdatePrompt}
          language={settings?.language || 'ZH_CN'}
          currentVersion={updateState?.currentVersion || meta?.appVersion || '0.2.8'}
          latestVersion={latestUpdateVersion}
          releaseNotes={updateState?.release?.releaseNotes || ''}
          isReadyToInstall={updateState?.phase === 'READY'}
          onUpdateNow={() => {
            setSessionDismissedUpdateVersion(latestUpdateVersion)
            setUpdateTab('app')
            openSubPage('updates')
          }}
          onLater={() => setSessionDismissedUpdateVersion(latestUpdateVersion)}
          onSkipVersion={() => {
            setSessionDismissedUpdateVersion(latestUpdateVersion)
            void updateSettings({ dismissedUpdateVersion: latestUpdateVersion }, false)
          }}
        />

        {/* First-launch / Service-upgrade TUN Authorization Prompt */}
        <PrismDialog
          open={tunPromptOpen}
          title={
            isMac
              ? strings.tunPromptTitleMac
              : isUpgrade
                ? strings.tunPromptUpdateTitleWin
                : strings.tunPromptTitleWin
          }
          onClose={handleDismissTunPrompt}
          widthClass="max-w-md"
        >
          <div className="space-y-5">
            <div className="flex items-start gap-3.5">
              <div
                className="h-11 w-11 rounded-[14px] flex items-center justify-center shrink-0"
                style={{ backgroundColor: 'rgba(var(--hb-primary-rgb), 0.13)', color: 'var(--hb-primary)' }}
              >
                <HacIcon glyph="Key" size={20} color="var(--hb-primary)" />
              </div>
              <p className="text-[13.5px] leading-relaxed pt-0.5" style={{ color: 'var(--hb-text-muted)' }}>
                {isMac
                  ? strings.tunPromptDescMac
                  : isUpgrade
                    ? strings.tunPromptUpdateDescWin
                    : strings.tunPromptDescWin}
              </p>
            </div>
            <div className="flex justify-end gap-2">
              <PrismPillButton variant="ghost" disabled={privBusy} onClick={handleDismissTunPrompt}>
                {strings.tunPromptLater}
              </PrismPillButton>
              <PrismPillButton
                variant="primary"
                glyph="Key"
                disabled={privBusy}
                onClick={() => void handleConfirmTunInstall()}
              >
                {privBusy
                  ? strings.authorizing
                  : isUpgrade
                    ? strings.privUpdateWin
                    : strings.tunPromptInstallNow}
              </PrismPillButton>
            </div>
          </div>
        </PrismDialog>
      </div>
    </PrismViewportProvider>
  )
}
