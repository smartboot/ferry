import * as React from "react"
import { cn } from "../../lib/utils"

const Input = React.forwardRef<HTMLInputElement, React.ComponentProps<"input"> & { label?: string; error?: string; hint?: string }>(
  ({ className, type, label, error, hint, ...props }, ref) => {
    return (
      <div className="w-full">
        {label && (
          <label className="block text-[13px] font-medium text-slate-700 mb-1.5">{label}</label>
        )}
        <input
          type={type}
          className={cn(
            "flex h-8 w-full rounded-lg border border-[#E8EDF5] bg-white px-3 py-1 text-[13px] shadow-sm transition-colors placeholder:text-slate-400 focus:outline-none focus:ring-2 focus:ring-[#3478F6]/20 focus:border-[#3478F6] disabled:cursor-not-allowed disabled:opacity-50",
            error && "border-red-400 focus:border-red-500 focus:ring-red-100",
            className
          )}
          ref={ref}
          {...props}
        />
        {error && <p className="text-[11px] text-red-600 mt-0.5">{error}</p>}
        {hint && !error && <p className="text-[11px] text-slate-400 mt-0.5">{hint}</p>}
      </div>
    )
  }
)
Input.displayName = "Input"

export { Input }
