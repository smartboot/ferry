import { ChevronLeft, ChevronRight } from 'lucide-react'

interface PaginationProps {
  /** 1 起始；调用方需自行钳制（如删除后收缩） */
  page: number
  pageCount: number
  total: number
  onChange: (page: number) => void
}

/** 客户端分页（后端当前返回全量列表）。
 *  通栏底条 + 左计数 + 右侧 ‹ 页码 › 按钮组（参考原型 .pager）。
 *  页码窗口：始终显示当前页，多页时带前后页与省略号。 */
export function Pagination({ page, pageCount, total, onChange }: PaginationProps) {
  if (total === 0) return null
  const pages = Math.max(pageCount, 1)

  // 页码窗口（最多 5 个数字按钮，超出折叠为 …）
  const window: (number | '…')[] = []
  if (pages <= 7) {
    for (let i = 1; i <= pages; i++) window.push(i)
  } else {
    window.push(1)
    if (page > 3) window.push('…')
    for (let i = Math.max(2, page - 1); i <= Math.min(pages - 1, page + 1); i++) window.push(i)
    if (page < pages - 2) window.push('…')
    window.push(pages)
  }

  return (
    <div className="flex items-center justify-between px-4 py-3 border-t border-slate-50 text-body text-slate-500">
      <span>共 {total} 条记录 · 第 {page} / {pages} 页</span>
      <div className="flex gap-1">
        <button
          onClick={() => onChange(page - 1)}
          disabled={page <= 1}
          title="上一页"
          className="min-w-[28px] h-7 px-2 rounded-[7px] border border-slate-200 bg-white text-caption text-slate-500 hover:bg-slate-50 hover:text-slate-700 disabled:opacity-50 disabled:cursor-not-allowed disabled:hover:bg-white transition-colors"
        >
          <ChevronLeft className="w-3.5 h-3.5" />
        </button>
        {window.map((p, i) =>
          p === '…' ? (
            <span key={`e${i}`} className="min-w-[28px] h-7 flex items-center justify-center text-caption text-slate-300">…</span>
          ) : (
            <button
              key={p}
              onClick={() => onChange(p)}
              className={`min-w-[28px] h-7 px-2 rounded-[7px] border text-caption tabular-nums transition-colors ${
                p === page
                  ? 'bg-[#4F46E5] text-white border-[#4F46E5] font-medium'
                  : 'border-slate-200 bg-white text-slate-500 hover:bg-slate-50 hover:text-slate-700'
              }`}
            >
              {p}
            </button>
          )
        )}
        <button
          onClick={() => onChange(page + 1)}
          disabled={page >= pages}
          title="下一页"
          className="min-w-[28px] h-7 px-2 rounded-[7px] border border-slate-200 bg-white text-caption text-slate-500 hover:bg-slate-50 hover:text-slate-700 disabled:opacity-50 disabled:cursor-not-allowed disabled:hover:bg-white transition-colors"
        >
          <ChevronRight className="w-3.5 h-3.5" />
        </button>
      </div>
    </div>
  )
}
