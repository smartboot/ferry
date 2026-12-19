import * as React from "react"
import { cva, type VariantProps } from "class-variance-authority"
import { cn } from "../../lib/utils"

const badgeVariants = cva(
  "inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-caption font-medium transition-colors focus:outline-none",
  {
    variants: {
      variant: {
        // 原型色值对齐（.b-green / .b-amber / .b-red / .b-blue / .b-purple）
        default: "border-[#E2E8F0] bg-[#F8FAFC] text-[#64748b]",
        success: "border-[#D1FAE5] bg-[#ECFDF5] text-[#047857]",
        warning: "border-[#FED7AA] bg-[#FFFBEB] text-[#b45309]",
        destructive: "border-[#FECACA] bg-[#FEF2F2] text-[#b91c1c]",
        info: "border-[#DBEAFE] bg-[#EFF6FF] text-[#1e40af]",
        secondary: "border-[#EDE9FE] bg-[#F5F3FF] text-[#7c3aed]",
      },
    },
    defaultVariants: {
      variant: "default",
    },
  }
)

export interface BadgeProps extends React.HTMLAttributes<HTMLDivElement>, VariantProps<typeof badgeVariants> {}

function Badge({ className, variant, ...props }: BadgeProps) {
  return <div className={cn(badgeVariants({ variant }), className)} {...props} />
}

export { Badge, badgeVariants }
