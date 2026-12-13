import * as React from "react"
import { cn } from "../../lib/utils"

export interface ToggleGroupOption {
  value: string
  label: string
  icon?: React.ReactNode
}

interface ToggleGroupProps {
  options: ToggleGroupOption[]
  value: string
  onChange: (value: string) => void
  className?: string
  label?: string
  hint?: string
}

/**
 * 分段控制器（Segmented Control）：
 * 适合 2-4 个互斥选项，比下拉更直观，点击即切换。
 *
 * 视觉风格：
 * - 容器：白底 + 细边框（干净、克制）
 * - 选中项：蓝色底 + 白字 + 微阴影（高对比度，一眼可辨）
 * - 未选中项：透明 + 灰色文字，hover 浅灰
 * - 相邻项之间用细竖线分隔
 */
function ToggleGroup({ options, value, onChange, className, label, hint }: ToggleGroupProps) {
  return (
    <div className={cn("w-full", className)}>
      {label && <label className="block text-body font-medium text-slate-700 mb-1.5">{label}</label>}
      <div className="inline-flex rounded-lg border border-[#E2E8F0] bg-white shadow-sm overflow-hidden">
        {options.map((opt, idx) => {
          const isSelected = value === opt.value
          return (
            <button
              key={opt.value}
              type="button"
              onClick={() => onChange(opt.value)}
              className={cn(
                "inline-flex items-center justify-center gap-1.5 px-4 py-[7px] text-body font-semibold transition-all whitespace-nowrap",
                // 分隔线：中间项左右都有，边缘项只有一侧
                idx > 0 && "border-l border-[#E2E8F0]",
                isSelected
                  ? "bg-[#4F46E5] text-white shadow-sm"
                  : "bg-white text-slate-500 hover:bg-slate-50 hover:text-slate-700"
              )}
            >
              {opt.icon}
              {opt.label}
            </button>
          )
        })}
      </div>
      {hint && <p className="text-caption text-slate-400 mt-1.5">{hint}</p>}
    </div>
  )
}

export { ToggleGroup }
