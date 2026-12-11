import { useState } from 'react'
import { Copy, Check } from 'lucide-react'
import { cn } from '../lib/utils'

/** 复制按钮：复制成功后短暂切换为对勾反馈 */
export function CopyButton({ text, title = '复制', className }: {
  text: string
  title?: string
  className?: string
}) {
  const [copied, setCopied] = useState(false)

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(text)
    } catch {
      // 剪贴板不可用（如非安全上下文）时静默失败
      return
    }
    setCopied(true)
    setTimeout(() => setCopied(false), 2000)
  }

  return (
    <button
      onClick={copy}
      title={copied ? '已复制' : title}
      className={cn(
        'inline-flex items-center justify-center w-6 h-6 rounded-md text-slate-300 hover:text-slate-500 hover:bg-slate-100 transition-colors shrink-0',
        copied && 'text-green-500 hover:text-green-500',
        className
      )}
    >
      {copied ? <Check className="w-3 h-3" /> : <Copy className="w-3 h-3" />}
    </button>
  )
}
