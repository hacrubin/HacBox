import React, { useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacIcon } from '@/prism/HacIcon'
import { PrismPageShell } from '@/prism/PrismLayout'
import {
  PrismCard,
  PrismDialog,
  PrismGroupedCard,
  PrismHairlineDivider,
  PrismPillButton,
  PrismSettingRow,
  PrismTextField,
  PrismTopIconButton
} from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import { formatRelativeDate } from '@/utils/format'
import type { CloudRemoteMeta, StateSnapshot } from '@shared/types'

const WEBDAV_PRESETS = [
  { id: 'jianguoyun', label: '坚果云', url: 'https://dav.jianguoyun.com/dav/HacBox/' },
  { id: 'nextcloud', label: 'Nextcloud', url: 'https://your-host/remote.php/dav/files/user/HacBox/' },
  { id: 'alist', label: 'Alist', url: 'https://your-host/dav/HacBox/' }
]

export const CloudSyncPage: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const settings = useAppStore((s) => s.settings)
  const updateSettings = useAppStore((s) => s.updateSettings)
  const applySnapshot = useAppStore((s) => s.applySnapshot)
  const goBack = useAppStore((s) => s.goBack)
  const toast = useAppStore((s) => s.toast)

  const [busy, setBusy] = useState<'push' | 'pull' | 'inspect' | null>(null)
  const [remoteMeta, setRemoteMeta] = useState<CloudRemoteMeta | null>(null)
  const [confirmPullOpen, setConfirmPullOpen] = useState(false)
  const [passDialogOpen, setPassDialogOpen] = useState(false)
  const [passDraft, setPassDraft] = useState('')
  const [fileDialogOpen, setFileDialogOpen] = useState(false)
  const [fileDraft, setFileDraft] = useState('')
  const [webdavDialogOpen, setWebdavDialogOpen] = useState(false)
  const [davUrlDraft, setDavUrlDraft] = useState('')
  const [davUserDraft, setDavUserDraft] = useState('')
  const [davPassDraft, setDavPassDraft] = useState('')

  if (!settings) return null

  const lang = settings.language || 'ZH_CN'
  const strings = resolveStrings(lang)
  const isEn = lang === 'EN'
  const webdavReady = Boolean(settings.webdavUrl?.trim())
  const canSync = webdavReady

  const ensureWebDavSaved = async () => {
    if (settings.syncProvider !== 'WEBDAV') {
      await updateSettings({ syncProvider: 'WEBDAV' }, false)
    }
  }

  const handleInspect = async () => {
    setBusy('inspect')
    try {
      await ensureWebDavSaved()
      const meta = await window.hacbox.rpc<CloudRemoteMeta>('sync/inspect')
      setRemoteMeta(meta)
      toast(
        meta.exists
          ? isEn
            ? `Snapshot ready · ${meta.profileCount} nodes`
            : `已读取云端快照 · ${meta.profileCount} 个节点`
          : isEn
            ? 'No cloud backup yet'
            : '云端暂无备份',
        'info'
      )
    } catch (err) {
      toast((err as Error).message, 'error')
    } finally {
      setBusy(null)
    }
  }

  const handlePush = async () => {
    setBusy('push')
    try {
      await ensureWebDavSaved()
      const res = await window.hacbox.rpc<{
        ok: boolean
        updatedAtMs: number
        groupCount: number
        profileCount: number
        ruleCount: number
        encrypted: boolean
        state: StateSnapshot
      }>('sync/push')
      if (res.state) applySnapshot(res.state)
      setRemoteMeta({
        exists: true,
        encrypted: res.encrypted,
        updatedAtMs: res.updatedAtMs,
        deviceName: res.state?.settings.syncLastDevice || '',
        platform: res.state?.privilege.platform || 'desktop',
        groupCount: res.groupCount,
        profileCount: res.profileCount,
        ruleCount: res.ruleCount,
        sizeBytes: 0
      })
      toast(isEn ? 'Synced to cloud' : '已上传到云端', 'success')
    } catch (err) {
      toast((err as Error).message, 'error')
    } finally {
      setBusy(null)
    }
  }

  const handleOpenPull = async () => {
    setBusy('inspect')
    try {
      await ensureWebDavSaved()
      const meta = await window.hacbox.rpc<CloudRemoteMeta>('sync/inspect')
      setRemoteMeta(meta)
      if (!meta.exists) {
        toast(isEn ? 'No cloud backup found' : '云端暂无备份', 'info')
        return
      }
      setConfirmPullOpen(true)
    } catch (err) {
      toast((err as Error).message, 'error')
    } finally {
      setBusy(null)
    }
  }

  const handleConfirmPull = async () => {
    setConfirmPullOpen(false)
    setBusy('pull')
    try {
      const res = await window.hacbox.rpc<{
        ok: boolean
        groupCount: number
        profileCount: number
        ruleCount: number
        state: StateSnapshot
      }>('sync/pull')
      if (res.state) applySnapshot(res.state)
      toast(isEn ? 'Restored from cloud' : '已从云端恢复', 'success')
    } catch (err) {
      toast((err as Error).message, 'error')
    } finally {
      setBusy(null)
    }
  }

  const openWebdavDialog = () => {
    setDavUrlDraft(settings.webdavUrl || '')
    setDavUserDraft(settings.webdavUsername || '')
    setDavPassDraft(settings.webdavPassword || '')
    setWebdavDialogOpen(true)
  }

  const remoteSummary = !remoteMeta
    ? null
    : !remoteMeta.exists
      ? isEn
        ? 'Empty'
        : '暂无备份'
      : `${remoteMeta.groupCount} ${isEn ? 'groups' : '分组'} · ${remoteMeta.profileCount} ${isEn ? 'nodes' : '节点'}${
          remoteMeta.encrypted ? ' · AES-256' : ''
        }`

  return (
    <PrismPageShell
      title={strings.navCloudSync}
      showBack={!embedded}
      onBack={goBack}
      embedded={embedded}
      actions={
        <PrismTopIconButton
          glyph="Sync"
          active={canSync}
          disabled={!canSync || busy !== null}
          spinning={busy === 'inspect'}
          title={isEn ? 'Check Cloud Snapshot' : '刷新云端快照'}
          onClick={() => void handleInspect()}
        />
      }
    >
      <div className="max-w-[560px] mx-auto w-full space-y-4">
        {/* Card 1: WebDAV Server + Primary Sync Actions */}
        <PrismCard padding="p-4" radius={24} className="space-y-4">
          <div className="flex items-center justify-between gap-3 px-1">
            <div className="flex items-center gap-3 min-w-0">
              <div
                className="h-10 w-10 rounded-[13px] flex items-center justify-center shrink-0"
                style={{ backgroundColor: 'rgba(var(--hb-primary-rgb), 0.11)' }}
              >
                <HacIcon glyph="Cloud" size={20} color="var(--hb-primary)" />
              </div>
              <div className="min-w-0">
                <div className="text-[14px] font-semibold truncate">
                  {webdavReady ? settings.webdavUsername || 'WebDAV' : 'WebDAV'}
                </div>
                <div className="text-[12px] truncate hb-mono" style={{ color: 'var(--hb-text-muted)' }}>
                  {webdavReady ? settings.webdavUrl : isEn ? 'Not configured' : '未配置服务器'}
                </div>
              </div>
            </div>
            <PrismPillButton size="sm" variant={webdavReady ? 'ghost' : 'primary'} onClick={openWebdavDialog}>
              {webdavReady ? (isEn ? 'Edit' : '配置') : isEn ? 'Set Up' : '配置'}
            </PrismPillButton>
          </div>

          {/* Clean 2-button primary sync bar */}
          <div className="grid grid-cols-2 gap-2.5 pt-1">
            <PrismPillButton
              size="md"
              variant="primary"
              glyph="Update"
              disabled={!canSync || busy !== null}
              onClick={() => void handlePush()}
            >
              {busy === 'push' ? (isEn ? 'Uploading…' : '上传中…') : isEn ? 'Push' : '上传到云端'}
            </PrismPillButton>
            <PrismPillButton
              size="md"
              variant="secondary"
              glyph="Download"
              disabled={!canSync || busy !== null}
              onClick={() => void handleOpenPull()}
            >
              {busy === 'pull' ? (isEn ? 'Restoring…' : '恢复中…') : isEn ? 'Restore' : '从云端恢复'}
            </PrismPillButton>
          </div>
        </PrismCard>

        {/* Card 2: Sync Details & Encryption */}
        <PrismGroupedCard>
          <PrismSettingRow
            glyph="Sync"
            title={isEn ? 'Last Sync' : '上次同步'}
            valueText={
              settings.syncLastAtMs > 0
                ? `${formatRelativeDate(settings.syncLastAtMs)}${settings.syncLastDevice ? ` · ${settings.syncLastDevice}` : ''}`
                : isEn
                  ? 'Never'
                  : '尚未同步'
            }
            showChevron={false}
          />
          {remoteSummary && (
            <>
              <PrismHairlineDivider startIndent={52} />
              <PrismSettingRow
                glyph="Cloud"
                title={isEn ? 'Cloud Snapshot' : '云端快照'}
                valueText={remoteSummary}
                showChevron={false}
              />
            </>
          )}
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Key"
            title={isEn ? 'Sync Encryption' : '同步加密'}
            valueText={
              settings.syncEncryptionPassword?.trim()
                ? 'AES-256'
                : isEn
                  ? 'Off'
                  : '未开启'
            }
            onClick={() => {
              setPassDraft(settings.syncEncryptionPassword || '')
              setPassDialogOpen(true)
            }}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Folder"
            title={isEn ? 'Backup File' : '云端文件名'}
            valueText={settings.syncFileName || 'hacbox-sync-v1.json'}
            onClick={() => {
              setFileDraft(settings.syncFileName || 'hacbox-sync-v1.json')
              setFileDialogOpen(true)
            }}
          />
        </PrismGroupedCard>
      </div>

      {/* Confirm Restore Dialog */}
      <PrismDialog
        open={confirmPullOpen}
        title={isEn ? 'Restore from Cloud?' : '从云端恢复配置？'}
        onClose={() => setConfirmPullOpen(false)}
        widthClass="max-w-sm"
      >
        <div className="space-y-4">
          <p className="text-[13px] leading-relaxed" style={{ color: 'var(--hb-text-muted)' }}>
            {isEn
              ? 'Local groups, nodes, and routing rules will be replaced by the cloud snapshot.'
              : '将使用云端快照替换本机订阅分组、节点与分流规则。'}
          </p>
          {remoteMeta?.exists && (
            <div className="text-[12px] hb-mono" style={{ color: 'var(--hb-text-muted)' }}>
              {remoteMeta.deviceName || remoteMeta.platform} · {remoteMeta.groupCount}{' '}
              {isEn ? 'groups' : '分组'} · {remoteMeta.profileCount} {isEn ? 'nodes' : '节点'}
            </div>
          )}
          <div className="flex justify-end gap-2">
            <PrismPillButton size="sm" variant="ghost" onClick={() => setConfirmPullOpen(false)}>
              {strings.cancel}
            </PrismPillButton>
            <PrismPillButton size="sm" variant="primary" onClick={() => void handleConfirmPull()}>
              {isEn ? 'Restore' : '确认恢复'}
            </PrismPillButton>
          </div>
        </div>
      </PrismDialog>

      {/* Encryption Passphrase Dialog */}
      <PrismDialog
        open={passDialogOpen}
        title={isEn ? 'Sync Encryption' : '同步加密口令'}
        onClose={() => setPassDialogOpen(false)}
        widthClass="max-w-sm"
      >
        <div className="space-y-4">
          <PrismTextField
            type="password"
            mono
            value={passDraft}
            placeholder={isEn ? 'Leave empty to disable encryption' : '留空关闭加密'}
            onChange={setPassDraft}
          />
          <div className="flex justify-end gap-2">
            <PrismPillButton size="sm" variant="ghost" onClick={() => setPassDialogOpen(false)}>
              {strings.cancel}
            </PrismPillButton>
            <PrismPillButton
              size="sm"
              variant="primary"
              onClick={async () => {
                await updateSettings({ syncEncryptionPassword: passDraft }, false)
                setPassDialogOpen(false)
              }}
            >
              {strings.save}
            </PrismPillButton>
          </div>
        </div>
      </PrismDialog>

      {/* Backup Filename Dialog */}
      <PrismDialog
        open={fileDialogOpen}
        title={isEn ? 'Backup File' : '云端文件名'}
        onClose={() => setFileDialogOpen(false)}
        widthClass="max-w-sm"
      >
        <div className="space-y-4">
          <PrismTextField
            mono
            value={fileDraft}
            placeholder="hacbox-sync-v1.json"
            onChange={setFileDraft}
          />
          <div className="flex justify-end gap-2">
            <PrismPillButton size="sm" variant="ghost" onClick={() => setFileDialogOpen(false)}>
              {strings.cancel}
            </PrismPillButton>
            <PrismPillButton
              size="sm"
              variant="primary"
              onClick={async () => {
                const cleaned = fileDraft.trim() || 'hacbox-sync-v1.json'
                await updateSettings({ syncFileName: cleaned }, false)
                setFileDialogOpen(false)
              }}
            >
              {strings.save}
            </PrismPillButton>
          </div>
        </div>
      </PrismDialog>

      {/* WebDAV Config Dialog */}
      <PrismDialog
        open={webdavDialogOpen}
        title="WebDAV"
        onClose={() => setWebdavDialogOpen(false)}
        widthClass="max-w-md"
      >
        <div className="space-y-3.5">
          <div className="flex items-center gap-1.5 flex-wrap">
            {WEBDAV_PRESETS.map((p) => (
              <button
                key={p.id}
                type="button"
                onClick={() => setDavUrlDraft(p.url)}
                className="px-2.5 py-1 rounded-full text-[11.5px] font-medium cursor-pointer hb-interactive"
                style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text)' }}
              >
                {p.label}
              </button>
            ))}
          </div>
          <PrismTextField
            label={isEn ? 'Server URL' : '目录地址'}
            mono
            value={davUrlDraft}
            placeholder="https://dav.jianguoyun.com/dav/HacBox/"
            onChange={setDavUrlDraft}
          />
          <PrismTextField
            label={isEn ? 'Username' : '账号'}
            value={davUserDraft}
            placeholder="user@example.com"
            onChange={setDavUserDraft}
          />
          <PrismTextField
            label={isEn ? 'Password' : '应用密码'}
            type="password"
            mono
            value={davPassDraft}
            placeholder="••••••••••••"
            onChange={setDavPassDraft}
          />
          <div className="flex justify-end gap-2 pt-1">
            <PrismPillButton size="sm" variant="ghost" onClick={() => setWebdavDialogOpen(false)}>
              {strings.cancel}
            </PrismPillButton>
            <PrismPillButton
              size="sm"
              variant="primary"
              onClick={async () => {
                const cleanUrl = davUrlDraft.trim()
                await updateSettings(
                  {
                    syncProvider: cleanUrl ? 'WEBDAV' : 'NONE',
                    webdavUrl: cleanUrl,
                    webdavUsername: davUserDraft.trim(),
                    webdavPassword: davPassDraft
                  },
                  false
                )
                setRemoteMeta(null)
                setWebdavDialogOpen(false)
              }}
            >
              {strings.save}
            </PrismPillButton>
          </div>
        </div>
      </PrismDialog>
    </PrismPageShell>
  )
}
