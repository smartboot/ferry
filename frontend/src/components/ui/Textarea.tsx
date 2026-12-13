import * as React from "react"
import { cn } from "../../lib/utils"

const Textarea = React.forwardRef<
  HTMLTextAreaElement,
  React.ComponentProps<"textarea"> & { label?: string; error?: string; hint?: string }
>(({ className, label, error, hint, rows = 3, ...props }, ref) => {
  return (
    <div className="w-full">
      {label && (
        <label className="block text-body font-medium text-slate-700 mb-1.5">{label}</label>
      )}
      <textarea
        rows={rows}
        className={cn(
          "flex w-full rounded-lg border border-[#E8EDF5] bg-white px-3 py-2 text-body shadow-sm transition-colors placeholder:text-slate-400 focus:outline-none focus:ring-2 focus:ring-[#4F46E5]/20 focus:border-[#4F46E5] disabled:cursor-not-allowed disabled:opacity-50",
          error && "border-red-400 focus:border-red-500 focus:ring-red-100",
          className
        )}
        ref={ref}
        {...props}
      />
      {error && <p className="text-caption text-red-600 mt-0.5">{error}</p>}
      {hint && !error && <p className="text-caption text-slate-400 mt-0.5">{hint}</p>}
    </div>
  )
})
Textarea.displayName = "Textarea"

export { Textarea }
