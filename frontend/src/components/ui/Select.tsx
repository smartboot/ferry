import * as React from "react"
import { Check, ChevronDown } from "lucide-react"
import { cn } from "../../lib/utils"

export interface SelectOption {
  value: string
  label: string
}

interface SelectProps {
  options: SelectOption[]
  value?: string
  onChange?: (value: string) => void
  placeholder?: string
  className?: string
  label?: string
  error?: string
  disabled?: boolean
}

function Select({ options, value, onChange, placeholder = "请选择", className, label, error, disabled }: SelectProps) {
  return (
    <div className={cn("w-full", className)}>
      {label && <label className="block text-[12px] font-medium text-slate-700 mb-1.5">{label}</label>}
      <div className="relative">
        <select
          value={value ?? ""}
          onChange={(e) => onChange?.(e.target.value)}
          disabled={disabled}
          className={cn(
            "flex h-8 w-full appearance-none rounded-lg border border-[#E8EDF5] bg-white px-3 pr-8 py-1 text-[12px] shadow-sm transition-colors focus:outline-none focus:ring-2 focus:ring-[#3478F6]/20 focus:border-[#3478F6] disabled:cursor-not-allowed disabled:opacity-50",
            error && "border-red-400 focus:border-red-500"
          )}
        >
          <option value="">{placeholder}</option>
          {options.map((opt) => (
            <option key={opt.value} value={opt.value}>
              {opt.label}
            </option>
          ))}
        </select>
        <ChevronDown className="pointer-events-none absolute right-2.5 top-1/2 -translate-y-1/2 h-4 w-4 text-slate-400" />
      </div>
      {error && <p className="text-[10px] text-red-600 mt-0.5">{error}</p>}
    </div>
  )
}

export { Select }
