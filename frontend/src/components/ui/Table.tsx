import * as React from "react"
import { cn } from "../../lib/utils"

/** 表格基元：统一定义原来三页各自复制的 table 样式 */
const Table = React.forwardRef<HTMLTableElement, React.HTMLAttributes<HTMLTableElement>>(
  ({ className, ...props }, ref) => (
    <div className="overflow-x-auto">
      <table ref={ref} className={cn("w-full text-[13px]", className)} {...props} />
    </div>
  )
)
Table.displayName = "Table"

const THead = React.forwardRef<HTMLTableSectionElement, React.HTMLAttributes<HTMLTableSectionElement>>(
  ({ className, ...props }, ref) => (
    <thead ref={ref} className={cn("", className)} {...props} />
  )
)
THead.displayName = "THead"

const TBody = React.forwardRef<HTMLTableSectionElement, React.HTMLAttributes<HTMLTableSectionElement>>(
  ({ className, ...props }, ref) => (
    <tbody ref={ref} className={cn("", className)} {...props} />
  )
)
TBody.displayName = "TBody"

const TR = React.forwardRef<HTMLTableRowElement, React.HTMLAttributes<HTMLTableRowElement>>(
  ({ className, ...props }, ref) => (
    <tr
      ref={ref}
      className={cn("border-b border-slate-50 last:border-0 hover:bg-slate-50/50 transition-colors", className)}
      {...props}
    />
  )
)
TR.displayName = "TR"

const TH = React.forwardRef<HTMLTableCellElement, React.ThHTMLAttributes<HTMLTableCellElement>>(
  ({ className, ...props }, ref) => (
    <th
      ref={ref}
      className={cn("text-left py-2.5 px-2 font-medium text-slate-400 whitespace-nowrap", className)}
      {...props}
    />
  )
)
TH.displayName = "TH"

const TD = React.forwardRef<HTMLTableCellElement, React.TdHTMLAttributes<HTMLTableCellElement>>(
  ({ className, ...props }, ref) => (
    <td ref={ref} className={cn("py-2.5 px-2 align-middle", className)} {...props} />
  )
)
TD.displayName = "TD"

export { Table, THead, TBody, TR, TH, TD }
