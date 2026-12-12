import * as React from "react"
import { cva, type VariantProps } from "class-variance-authority"
import { cn } from "../../lib/utils"

const badgeVariants = cva(
  "inline-flex items-center rounded-full border px-2 py-0.5 text-caption font-medium transition-colors focus:outline-none",
  {
    variants: {
      variant: {
        default: "border-[#E8EDF5] bg-slate-50 text-slate-600",
        success: "border-[#D1FAE5] bg-[#ECFDF5] text-[#10b981]",
        warning: "border-[#FED7AA] bg-[#FFF7ED] text-[#f59e0b]",
        destructive: "border-red-100 bg-red-50 text-red-600",
        info: "border-[#DBEAFE] bg-[#EFF6FF] text-[#3b82f6]",
        secondary: "border-[#EDE9FE] bg-[#F5F3FF] text-[#a78bfa]",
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
