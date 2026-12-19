import { createContext, useCallback, useContext, useMemo, useRef, useState, type ReactNode } from 'react'
import { CheckCircle2, AlertCircle, X } from 'lucide-react'

type ToastKind = 'success' | 'error'

interface ToastItem {
  id: number
  kind: ToastKind
  message: string
}

export interface ToastApi {
  success: (message: string) => void
  error: (message: string) => void
}

const ToastContext = createContext<ToastApi | null>(null)

export function useToast(): ToastApi {
  const ctx = useContext(ToastContext)
  if (!ctx) throw new Error('useToast 必须在 ToastProvider 内使用')
  return ctx
}

const KIND_ICON_COLOR: Record<ToastKind, string> = {
  // 白底卡仅图标着色（参考原型 .toast.ok/.err），文字统一 ink 色
  success: 'text-[#24B47E]',
  error: 'text-[#EF4444]',
}

const KIND_ICON: Record<ToastKind, ReactNode> = {
  success: <CheckCircle2 className="w-[17px] h-[17px] shrink-0" />,
  error: <AlertCircle className="w-[17px] h-[17px] shrink-0" />,
}

/** 轻量全局通知（成功 / 失败反馈），零第三方依赖 */
export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<ToastItem[]>([])
  const seq = useRef(0)

  const dismiss = useCallback((id: number) => {
    setToasts(list => list.filter(t => t.id !== id))
  }, [])

  const push = useCallback((kind: ToastKind, message: string) => {
    const id = ++seq.current
    setToasts(list => [...list, { id, kind, message }])
    setTimeout(() => dismiss(id), kind === 'error' ? 6000 : 2600)
  }, [dismiss])

  const api = useMemo<ToastApi>(() => ({
    success: (message: string) => push('success', message),
    error: (message: string) => push('error', message),
  }), [push])

  return (
    <ToastContext.Provider value={api}>
      {children}
      <div className="fixed top-[18px] right-[18px] z-[100] flex flex-col gap-2 min-w-[240px]">
        {toasts.map(t => (
          <div
            key={t.id}
            className={`toast-in flex items-center gap-2.5 rounded-[10px] border border-[#E8EDF5] bg-white px-3.5 py-2.5 shadow-[0_8px_24px_rgba(0,0,0,0.1)] text-body text-[#18243B] leading-relaxed`}
            role="status"
          >
            <span className={KIND_ICON_COLOR[t.kind]}>{KIND_ICON[t.kind]}</span>
            <span className="flex-1 break-all">{t.message}</span>
            <button
              onClick={() => dismiss(t.id)}
              className="shrink-0 opacity-50 hover:opacity-100 transition-opacity"
              title="关闭"
            >
              <X className="w-3.5 h-3.5" />
            </button>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  )
}
