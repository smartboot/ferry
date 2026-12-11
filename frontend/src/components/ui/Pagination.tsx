import { ChevronLeft, ChevronRight } from 'lucide-react'
import { Button } from './Button'

interface PaginationProps {
  /** 1 起始；调用方需自行钳制（如删除后收缩） */
  page: number
  pageCount: number
  total: number
  onChange: (page: number) => void
}

/** 客户端分页（后端当前返回全量列表） */
export function Pagination({ page, pageCount, total, onChange }: PaginationProps) {
  if (total === 0) return null
  return (
    <div className="flex items-center justify-end gap-2 pt-4 mt-1 border-t border-slate-50 text-[11px] text-slate-400">
      <span>共 {total} 条</span>
      <Button
        size="icon"
        variant="ghost"
        disabled={page <= 1}
        onClick={() => onChange(page - 1)}
        title="上一页"
        className="h-7 w-7"
      >
        <ChevronLeft className="w-3.5 h-3.5" />
      </Button>
      <span className="text-slate-500 tabular-nums">
        {page} / {Math.max(pageCount, 1)}
      </span>
      <Button
        size="icon"
        variant="ghost"
        disabled={page >= pageCount}
        onClick={() => onChange(page + 1)}
        title="下一页"
        className="h-7 w-7"
      >
        <ChevronRight className="w-3.5 h-3.5" />
      </Button>
    </div>
  )
}
