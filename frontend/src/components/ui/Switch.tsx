import * as React from "react"
import { cn } from "../../lib/utils"

interface SwitchProps {
  checked: boolean
  onCheckedChange: (checked: boolean) => void
  disabled?: boolean
  className?: string
  id?: string
}

/**
 * 开关（Switch）：
 * 适合开启/关闭语义的二选一，比下拉更直观。
 *
 * 视觉风格：
 * - 未选中：浅灰轨道 + 白色拇指（左对齐）
 * - 选中：蓝色轨道 + 白色拇指（右对齐）
 * - 拇指带阴影，轨道带细边框，对比度清晰
 * - transition 平滑滑动
 */
const Switch = React.forwardRef<HTMLButtonElement, SwitchProps>(
  ({ checked, onCheckedChange, disabled, className, id }, ref) => {
    return (
      <button
        type="button"
        role="switch"
        aria-checked={checked}
        id={id}
        ref={ref}
        disabled={disabled}
        onClick={() => onCheckedChange(!checked)}
        className={cn(
          "relative inline-flex h-[26px] w-[46px] shrink-0 cursor-pointer items-center rounded-full border transition-colors duration-200",
          "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#4F46E5]/30 focus-visible:ring-offset-1",
          "disabled:cursor-not-allowed disabled:opacity-50",
          // 轨道背景色
          checked
            ? "border-[#4F46E5] bg-[#4F46E5]"
            : "border-[#CBD5E1] bg-[#F1F5F9] hover:bg-[#E2E8F0]",
          className
        )}
      >
        <span
          className={cn(
            "block rounded-full bg-white shadow transition-transform duration-200",
            "h-[20px] w-[20px]",
            checked ? "translate-x-[22px]" : "translate-x-[2px]"
          )}
        />
      </button>
    )
  }
)
Switch.displayName = "Switch"

export { Switch }
