import * as React from "react"
import * as DialogPrimitive from "@radix-ui/react-dialog"
import { X } from "lucide-react"
import { cn } from "../../lib/utils"

/**
 * 右侧滑出抽屉（Drawer）：
 * 基于同一个 Radix Dialog 原语（嵌套 Dialog 天然支持），但定位为全高、右贴边、
 * 从右侧滑入。编辑大表单时保持列表上下文可见，比整页跳转轻。
 *
 * 动画用自定义 CSS keyframes（见 index.css drawer-in/drawer-out/overlay-in/overlay-out），
 * 项目未装 tailwindcss-animate，Radix 的 data-[state=open]:animate-in 类无效。
 */
const Drawer = DialogPrimitive.Root
const DrawerClose = DialogPrimitive.Close
const DrawerPortal = DialogPrimitive.Portal

const DrawerContent = React.forwardRef<
  React.ComponentRef<typeof DialogPrimitive.Content>,
  React.ComponentPropsWithoutRef<typeof DialogPrimitive.Content> & {
    /** 标题栏文案（含关闭按钮）；Dialog 要求必须提供 Title 供读屏器 */
    title?: React.ReactNode
    /** 宽度 class（默认约 640px），可按场景覆盖 */
    widthClassName?: string
  }
>(({ className, children, title, widthClassName = "w-[min(72vw,640px)]", ...props }, ref) => (
  <DrawerPortal>
    <DialogPrimitive.Overlay
      className="drawer-overlay fixed inset-0 z-50 bg-slate-900/30 backdrop-blur-[2px]"
    />
    <DialogPrimitive.Content
      ref={ref}
      className={cn(
        "drawer-panel fixed inset-y-0 right-0 z-50 flex flex-col bg-white shadow-2xl border-l border-[#E8EDF5] outline-none",
        widthClassName,
        className
      )}
      {...props}
    >
      {title != null && (
        <div className="flex items-start justify-between gap-4 px-6 py-4 border-b border-[#E8EDF5] shrink-0">
          <DialogPrimitive.Title className="text-title font-semibold text-slate-800">
            {title}
          </DialogPrimitive.Title>
          <DialogPrimitive.Close className="shrink-0 rounded-md p-1 text-slate-400 hover:text-slate-600 hover:bg-slate-100 focus:outline-none focus:ring-2 focus:ring-[#4F46E5]/40 transition-colors">
            <X className="h-4 w-4" />
          </DialogPrimitive.Close>
        </div>
      )}
      {children}
    </DialogPrimitive.Content>
  </DrawerPortal>
))
DrawerContent.displayName = "DrawerContent"

export { Drawer, DrawerClose, DrawerContent, DrawerPortal }
