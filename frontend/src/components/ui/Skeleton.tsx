import { cn } from "../../lib/utils"

/** 占位条 */
export function Skeleton({ className }: { className?: string }) {
  return <div className={cn("h-3.5 rounded-md bg-slate-100 animate-pulse", className)} />
}

/** 表格加载骨架：rows 行 × cols 列 */
export function TableSkeleton({ rows = 6, cols = 6 }: { rows?: number; cols?: number }) {
  return (
    <div className="py-1" aria-busy="true" aria-label="加载中">
      {Array.from({ length: rows }, (_, r) => (
        <div
          key={r}
          className="flex gap-2 items-center py-3 px-2 border-b border-slate-50 last:border-0"
        >
          {Array.from({ length: cols }, (_, c) => (
            <Skeleton
              key={c}
              className={cn("flex-1", c === 0 && "max-w-[180px]", (r + c) % 3 === 0 && "opacity-60")}
            />
          ))}
        </div>
      ))}
    </div>
  )
}
