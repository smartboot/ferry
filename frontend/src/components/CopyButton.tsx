import { useState } from 'react'
import { Copy, Check } from 'lucide-react'
import { cn } from '../lib/utils'
import { copyText } from '../lib/clipboard'

/**
 * 复制按钮：复制成功后短暂切换为对勾反馈。
 * `label` 提供时渲染为带文字的醒目按钮（代码块顶部等场景），
 * 否则为紧凑的图标按钮（表格行内等场景）。
 */
export function CopyButton({ text, title = '复制', label, className, onDark }: {
  text: string
  title?: string
  label?: string
  className?: string
  /** 深色代码块上使用：浅色图标 + 半透明深色悬浮底 */
  onDark?: boolean
}) {
  const [copied, setCopied] = useState(false)
  const [failed, setFailed] = useState(false)

  const copy = async () => {
    const ok = await copyText(text)
    setCopied(ok)
    setFailed(!ok)
    setTimeout(() => { setCopied(false); setFailed(false) }, 2000)
  }

  if (label) {
    return (
      <button
        onClick={copy}
        title={copied ? '已复制' : failed ? '复制失败，请手动选择复制' : title}
        className={cn(
          'inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg text-[11px] font-medium border transition-colors shrink-0',
          onDark
            ? copied
              ? 'bg-emerald-500 text-white border-emerald-500'
              : 'bg-white text-slate-700 border-white hover:bg-slate-100'
            : copied
              ? 'bg-emerald-50 border-emerald-200 text-emerald-600'
              : 'bg-white border-slate-200 text-slate-500 hover:border-slate-300 hover:text-slate-700',
          failed && 'text-red-500',
          className
        )}
      >
        {copied ? <Check className="w-3 h-3" /> : <Copy className="w-3 h-3" />}
        {copied ? '已复制' : failed ? '复制失败' : label}
      </button>
    )
  }

  return (
    <button
      onClick={copy}
      title={copied ? '已复制' : failed ? '复制失败，请手动选择复制' : title}
      className={cn(
        'inline-flex items-center justify-center w-6 h-6 rounded-md transition-colors shrink-0',
        onDark
          ? 'bg-white/90 text-slate-600 hover:bg-white'
          : 'text-slate-300 hover:text-slate-500 hover:bg-slate-100',
        copied && (onDark ? 'text-emerald-400 hover:text-emerald-400' : 'text-green-500 hover:text-green-500'),
        failed && 'text-red-500',
        className
      )}
    >
      {copied ? <Check className="w-3 h-3" /> : <Copy className="w-3 h-3" />}
    </button>
  )
}
