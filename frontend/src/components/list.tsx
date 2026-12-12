import type { ReactNode, ComponentType } from 'react'
import { Info, TriangleAlert } from 'lucide-react'
import { Button } from './ui/Button'

/** 页头：标题 + 描述 + 右侧操作 */
export function PageHeader({ title, desc, actions }: {
  title: ReactNode
  desc?: string
  actions?: ReactNode
}) {
  return (
    <div className="flex items-end justify-between gap-4">
      <div>
        <h1 className="text-[22px] font-bold text-slate-800 m-0">{title}</h1>
        {desc && <p className="text-[13px] text-slate-500 mt-0.5">{desc}</p>}
      </div>
      {actions && <div className="flex gap-2 shrink-0">{actions}</div>}
    </div>
  )
}

/** 列表卡片容器（白底 + 工具栏插槽） */
export function ListCard({ toolbar, children }: {
  toolbar?: ReactNode
  children: ReactNode
}) {
  return (
    <div className="bg-white rounded-xl border border-[#E8EDF5] shadow-sm p-5">
      {toolbar && <div className="mb-4 flex items-center gap-2.5 flex-wrap">{toolbar}</div>}
      {children}
    </div>
  )
}

/** 空态 */
export function EmptyState({ icon: Icon, title, hint, action }: {
  icon: ComponentType<{ className?: string }>
  title: ReactNode
  hint?: string
  action?: ReactNode
}) {
  return (
    <div className="text-center py-12">
      <Icon className="w-10 h-10 mx-auto text-slate-200 mb-3" />
      <div className="text-[13px] text-slate-400">{title}</div>
      {hint && <div className="text-[11px] text-slate-300 mt-1 mb-4">{hint}</div>}
      {action && <div className={hint ? '' : 'mt-4'}>{action}</div>}
    </div>
  )
}

/** 空态中的主按钮 */
export function EmptyAction({ icon: Icon, label, onClick }: {
  icon: ComponentType<{ className?: string }>
  label: string
  onClick: () => void
}) {
  return (
    <Button size="sm" onClick={onClick}>
      <Icon className="w-3 h-3" /> {label}
    </Button>
  )
}

/** 列表加载失败（非 YAML 降级） */
export function ErrorState({ message }: { message: string }) {
  return (
    <div className="text-center py-12 text-red-400 text-[12px]">{message}</div>
  )
}

/** YAML 零依赖模式下的只读降级提示 */
export function YamlNotice({ snapshot = false }: { snapshot?: boolean }) {
  return (
    <div className="flex items-start gap-2.5 rounded-xl border border-[#FED7AA] bg-[#FFF7ED] px-4 py-3 text-[12px] text-[#9a3412] leading-relaxed">
      <TriangleAlert className="w-4 h-4 shrink-0 mt-0.5 text-[#f59e0b]" />
      <div>
        当前为 <b>YAML 零依赖部署模式</b>，
        {snapshot
          ? '下方为配置文件快照，仅供只读查看；写操作不可用。'
          : '本页管理能力需要数据库模式。'}
        <span className="block mt-0.5 text-[11px] text-[#c2410c]/70">
          在 feat.yaml 配置 feat.mybatis 并重启后，即可在此管理资源。
        </span>
      </div>
    </div>
  )
}

/** 轻提示条（如"修改需重启生效"） */
export function InfoNotice({ children }: { children: ReactNode }) {
  return (
    <div className="flex items-start gap-2 rounded-lg border border-[#DBEAFE] bg-[#EFF6FF] px-3.5 py-2.5 text-[11px] text-[#1e40af] leading-relaxed">
      <Info className="w-3.5 h-3.5 shrink-0 mt-px" />
      <div>{children}</div>
    </div>
  )
}
