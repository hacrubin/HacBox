import React, { useCallback, useEffect, useRef, useState } from 'react'
import jsQR from 'jsqr'
import { HacIcon } from '@/prism/HacIcon'
import { PrismDialog, PrismPillButton, PrismSegmentedControl } from '@/prism/PrismKit'

interface QrImportDialogProps {
  open: boolean
  isEnglish: boolean
  onClose: () => void
  onDecoded: (text: string) => Promise<void> | void
}

async function decodeImageSource(img: HTMLImageElement): Promise<string | null> {
  const natW = img.naturalWidth || img.width
  const natH = img.naturalHeight || img.height
  if (!natW || !natH) return null

  const runPass = (maxDim: number): string | null => {
    const scale = Math.min(1, maxDim / Math.max(natW, natH))
    const w = Math.max(1, Math.round(natW * scale))
    const h = Math.max(1, Math.round(natH * scale))
    const canvas = document.createElement('canvas')
    canvas.width = w
    canvas.height = h
    const ctx = canvas.getContext('2d', { willReadFrequently: true })
    if (!ctx) return null
    ctx.drawImage(img, 0, 0, w, h)
    const imageData = ctx.getImageData(0, 0, w, h)
    const hit = jsQR(imageData.data, w, h, { inversionAttempts: 'attemptBoth' })
    const text = hit?.data?.trim()
    return text || null
  }

  // Fast pass capped at 1600px, then high-res 2600px fallback for tall screenshots with small QR codes
  const first = runPass(1600)
  if (first) return first
  if (Math.max(natW, natH) > 1600) {
    const second = runPass(2600)
    if (second) return second
  }
  return null
}

function loadImageFromUrl(src: string): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const img = new Image()
    img.onload = () => resolve(img)
    img.onerror = () => reject(new Error('Failed to load image'))
    img.src = src
  })
}

export const QrImportDialog: React.FC<QrImportDialogProps> = ({ open, isEnglish, onClose, onDecoded }) => {
  const [mode, setMode] = useState<'image' | 'camera'>('image')
  const [dragOver, setDragOver] = useState(false)
  const [busy, setBusy] = useState(false)
  const [errorMsg, setErrorMsg] = useState<string | null>(null)
  const [cameraReady, setCameraReady] = useState(false)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const videoRef = useRef<HTMLVideoElement>(null)
  const canvasRef = useRef<HTMLCanvasElement | null>(null)
  const handledRef = useRef(false)

  const handlePayload = useCallback(
    async (text: string) => {
      if (handledRef.current) return
      handledRef.current = true
      setBusy(true)
      try {
        await onDecoded(text)
        onClose()
      } catch (err) {
        handledRef.current = false
        setErrorMsg((err as Error).message || (isEnglish ? 'Import failed' : '导入失败'))
      } finally {
        setBusy(false)
      }
    },
    [onDecoded, onClose, isEnglish]
  )

  const decodeDataUrl = useCallback(
    async (dataUrl: string) => {
      setBusy(true)
      setErrorMsg(null)
      try {
        const img = await loadImageFromUrl(dataUrl)
        const text = await decodeImageSource(img)
        if (!text) {
          setErrorMsg(isEnglish ? 'No QR code found in the image' : '未在图片中识别到二维码')
          return
        }
        await handlePayload(text)
      } catch {
        setErrorMsg(isEnglish ? 'Failed to read selected image' : '无法读取所选图片')
      } finally {
        setBusy(false)
      }
    },
    [handlePayload, isEnglish]
  )

  const decodeFile = useCallback(
    async (file: File) => {
      const objUrl = URL.createObjectURL(file)
      try {
        await decodeDataUrl(objUrl)
      } finally {
        URL.revokeObjectURL(objUrl)
      }
    },
    [decodeDataUrl]
  )

  const handlePasteClipboardImage = useCallback(async () => {
    setErrorMsg(null)
    try {
      const dataUrl = await window.hacbox.readClipboardImage()
      if (!dataUrl) {
        setErrorMsg(
          isEnglish
            ? 'No image in clipboard — take a screenshot or copy a QR image first'
            : '剪贴板中没有图片，请先截图或复制二维码图片'
        )
        return
      }
      await decodeDataUrl(dataUrl)
    } catch {
      setErrorMsg(isEnglish ? 'Failed to read clipboard image' : '读取剪贴板图片失败')
    }
  }, [decodeDataUrl, isEnglish])

  // Reset state whenever dialog opens
  useEffect(() => {
    if (open) {
      handledRef.current = false
      setErrorMsg(null)
      setBusy(false)
      setDragOver(false)
      setMode('image')
      setCameraReady(false)
    }
  }, [open])

  // Support Ctrl+V pasting a QR screenshot directly while the dialog is open
  useEffect(() => {
    if (!open || mode !== 'image') return
    const onPaste = (e: ClipboardEvent) => {
      const items = e.clipboardData?.items
      if (items) {
        for (const item of Array.from(items)) {
          if (item.type.startsWith('image/')) {
            const file = item.getAsFile()
            if (file) {
              e.preventDefault()
              void decodeFile(file)
              return
            }
          }
        }
      }
      void handlePasteClipboardImage()
    }
    window.addEventListener('paste', onPaste)
    return () => window.removeEventListener('paste', onPaste)
  }, [open, mode, decodeFile, handlePasteClipboardImage])

  // Optional webcam live QR scan mode (auto-cleans tracks on close or mode change)
  useEffect(() => {
    if (!open || mode !== 'camera') {
      setCameraReady(false)
      return
    }
    let cancelled = false
    let stream: MediaStream | null = null
    let timerId: number | null = null

    const startCamera = async () => {
      setErrorMsg(null)
      setCameraReady(false)
      if (!navigator.mediaDevices?.getUserMedia) {
        setErrorMsg(isEnglish ? 'Camera is not available on this device' : '当前设备不支持摄像头访问')
        return
      }
      try {
        stream = await navigator.mediaDevices.getUserMedia({
          video: { facingMode: 'environment', width: { ideal: 1280 }, height: { ideal: 720 } },
          audio: false
        })
        if (cancelled) {
          stream.getTracks().forEach((t) => t.stop())
          return
        }
        const video = videoRef.current
        if (!video) return
        video.srcObject = stream
        await video.play()
        if (cancelled) return
        setCameraReady(true)

        const scanFrame = () => {
          if (cancelled || handledRef.current) return
          const v = videoRef.current
          if (v && v.readyState >= 2 && v.videoWidth > 0 && v.videoHeight > 0) {
            if (!canvasRef.current) canvasRef.current = document.createElement('canvas')
            const c = canvasRef.current
            const scale = Math.min(1, 960 / Math.max(v.videoWidth, v.videoHeight))
            const w = Math.max(1, Math.round(v.videoWidth * scale))
            const h = Math.max(1, Math.round(v.videoHeight * scale))
            if (c.width !== w || c.height !== h) {
              c.width = w
              c.height = h
            }
            const ctx = c.getContext('2d', { willReadFrequently: true })
            if (ctx) {
              ctx.drawImage(v, 0, 0, w, h)
              const imgData = ctx.getImageData(0, 0, w, h)
              const hit = jsQR(imgData.data, w, h, { inversionAttempts: 'attemptBoth' })
              const text = hit?.data?.trim()
              if (text) {
                void handlePayload(text)
                return
              }
            }
          }
          timerId = window.setTimeout(scanFrame, 180)
        }
        timerId = window.setTimeout(scanFrame, 220)
      } catch {
        if (!cancelled) {
          setErrorMsg(
            isEnglish
              ? 'Unable to access camera. You can still pick an image or paste a screenshot.'
              : '无法打开摄像头（无设备或未授权），可切换到本机图片或剪贴板截图识别。'
          )
        }
      }
    }

    void startCamera()
    return () => {
      cancelled = true
      if (timerId !== null) window.clearTimeout(timerId)
      if (stream) stream.getTracks().forEach((t) => t.stop())
    }
  }, [open, mode, handlePayload, isEnglish])

  return (
    <PrismDialog
      open={open}
      title={isEnglish ? 'Scan / Import QR Code' : '二维码导入'}
      onClose={onClose}
      widthClass="max-w-[460px]"
    >
      <div className="space-y-4">
        <PrismSegmentedControl
          value={mode}
          options={[
            { value: 'image', label: isEnglish ? 'Image / Clipboard' : '本机图片 / 剪贴板' },
            { value: 'camera', label: isEnglish ? 'Camera Scan' : '摄像头扫码' }
          ]}
          onChange={(v) => {
            setErrorMsg(null)
            setMode(v as 'image' | 'camera')
          }}
        />

        {mode === 'image' ? (
          <div className="space-y-3">
            <input
              ref={fileInputRef}
              type="file"
              accept="image/*"
              className="hidden"
              onChange={(e) => {
                const file = e.target.files?.[0]
                e.target.value = ''
                if (file) void decodeFile(file)
              }}
            />
            <div
              onDragOver={(e) => {
                e.preventDefault()
                setDragOver(true)
              }}
              onDragLeave={() => setDragOver(false)}
              onDrop={(e) => {
                e.preventDefault()
                setDragOver(false)
                const file = e.dataTransfer.files?.[0]
                if (file) void decodeFile(file)
              }}
              onClick={() => !busy && fileInputRef.current?.click()}
              className="rounded-[20px] px-5 py-9 text-center cursor-pointer transition-all duration-150"
              style={{
                backgroundColor: dragOver ? 'rgba(var(--hb-primary-rgb), 0.10)' : 'var(--hb-block)',
                border: dragOver
                  ? '1.5px dashed var(--hb-primary)'
                  : '1.5px dashed var(--hb-card-border)'
              }}
            >
              <div
                className="h-12 w-12 rounded-[15px] mx-auto mb-3 flex items-center justify-center"
                style={{
                  backgroundColor: 'rgba(var(--hb-primary-rgb), 0.13)',
                  color: 'var(--hb-primary)'
                }}
              >
                <HacIcon glyph="QrCode" size={23} color="var(--hb-primary)" />
              </div>
              <div className="text-[14px] font-semibold">
                {busy
                  ? isEnglish
                    ? 'Decoding QR code…'
                    : '正在识别二维码…'
                  : isEnglish
                    ? 'Click or drop a QR code image here'
                    : '点击选择图片，或直接拖拽二维码图片到此处'}
              </div>
              <div className="text-[12px] mt-1.5" style={{ color: 'var(--hb-text-muted)' }}>
                {isEnglish
                  ? 'Supports subscriptions, clash:// / sing-box:// links, share links, and Ctrl+V screenshots'
                  : '支持订阅链接、节点分享链接、clash:// 与 sing-box:// 深链，支持 Ctrl+V 直接粘贴截图'}
              </div>
            </div>

            <div className="flex items-center justify-between gap-2.5">
              <PrismPillButton
                className="flex-1"
                glyph="Gallery"
                disabled={busy}
                onClick={() => fileInputRef.current?.click()}
              >
                {isEnglish ? 'Choose Image' : '选择本机图片'}
              </PrismPillButton>
              <PrismPillButton
                className="flex-1"
                variant="primary"
                glyph="Clipboard"
                disabled={busy}
                onClick={() => void handlePasteClipboardImage()}
              >
                {isEnglish ? 'Paste Screenshot' : '识别剪贴板图片'}
              </PrismPillButton>
            </div>
          </div>
        ) : (
          <div className="space-y-3">
            <div className="relative rounded-[20px] overflow-hidden bg-[#0a0d14] aspect-[4/3] flex items-center justify-center">
              <video
                ref={videoRef}
                muted
                playsInline
                className="w-full h-full object-cover transition-opacity duration-200"
                style={{ opacity: cameraReady ? 1 : 0 }}
              />
              {/* Continuous rounded-rect luminous Prism viewfinder frame */}
              <div className="pointer-events-none absolute inset-0 flex items-center justify-center">
                <div
                  className="w-[186px] h-[186px] rounded-[22px]"
                  style={{
                    border: '2px solid rgba(var(--hb-primary-rgb), 0.92)',
                    boxShadow:
                      '0 0 0 9999px rgba(0, 0, 0, 0.48), 0 0 18px rgba(var(--hb-primary-rgb), 0.35)'
                  }}
                />
              </div>
              {!cameraReady && !errorMsg && (
                <div className="absolute text-[12.5px] text-white/75">
                  {isEnglish ? 'Opening camera…' : '正在打开摄像头…'}
                </div>
              )}
            </div>
            <div className="text-center text-[12px]" style={{ color: 'var(--hb-text-muted)' }}>
              {isEnglish
                ? 'Hold a QR code inside the rounded frame to import automatically'
                : '将二维码对准圆角蓝框即可自动识别导入'}
            </div>
          </div>
        )}

        {errorMsg && (
          <div
            className="rounded-[14px] px-3.5 py-2.5 text-[12.5px] font-medium"
            style={{
              backgroundColor: 'rgba(239, 68, 68, 0.12)',
              color: 'var(--hb-red)'
            }}
          >
            {errorMsg}
          </div>
        )}
      </div>
    </PrismDialog>
  )
}
