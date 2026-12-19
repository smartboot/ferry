import { useEffect, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Pencil, PlayCircle, Trash2, BarChart3, Route, KeyRound, FlaskConical, FileText } from 'lucide-react'
import { adminApi, getManagedScope, modelApisApi } from '../../api'
import type { ModelApi, AdminRequestEntry } from '../../api'
import { Button } from '../../components/ui/Button'
import { CopyButton } from '../../components/CopyButton'
import { StatusBadge, ProtocolBadge } from '../../components/badges'
import { Table, THead, TBody, TR, TH, TD } from '../../components/ui/Table'
import { InfoNotice } from '../../components/list'
import { formatDateTime } from '../../lib/format'
import { cn } from '../../lib/utils'
import { ConsumersPanel } from './ConsumersPanel'
import { ExamplePanel } from './ExamplePanel'

type Tab = 'overview' | 'routes' | 'consumers' | 'debug' | 'logs'

const TABS: { id: Tab; label: string; icon: React.ComponentType<{ className?: string }> }[] = [
  { id: 'overview', label: '概览', icon: BarChart3 },
  { id: 'routes', label: '模型路由', icon: Route },
  { id: 'consumers', label: '消费者', icon: KeyRound },
  { id: 'debug', label: '调试测试', icon: FlaskConical },
  { id: 'logs', label: '日志', icon: FileText },
]

/**
 * 右侧详情工作区：API 头部行 + 5 Tab（概览 / 模型路由 / 消费者 / 调试测试 / 日志）。
 * 运行状态 & 日志 依赖 /admin/usage、/admin/logs —— 这两端点不在可转发白名单内，
 * 远程网关上下文下自动隐藏（信息不可信）。
 */
export function ApiDetail({ api, onEdit, onToggleStatus, onDelete, debugTargetId, onDebugConsumed }: {
  api: ModelApi
  onEdit: () => void
  onToggleStatus?: () => void
  onDelete?: () => void
  /** 外部请求切换到调试 tab（由左侧列表「测试」操作触发） */
  debugTargetId?: number | null
  onDebugConsumed?: () => void
}) {
  const [tab, setTab] = useState<Tab>('overview')
  // 切 API 时重置到概览
  useEffect(() => setTab('overview'), [api.id])
  // 外部请求切到调试 tab
  useEffect(() => {
    if (debugTargetId === api.id) {
      setTab('debug')
      onDebugConsumed?.()
    }
  }, [debugTargetId, api.id, onDebugConsumed])

  const remoteGw = getManagedScope() != null
  // usage / logs 仅本网关可用（端点不在可转发白名单）
  const { data: usageData } = useQuery({
    queryKey: ['usage'],
    queryFn: () => adminApi.usage(),
    enabled: !remoteGw,
    refetchInterval: 15000,
  })
  const { data: logsData } = useQuery({
    queryKey: ['model-api-logs'],
    queryFn: () => adminApi.logs(200),
    enabled: !remoteGw && tab === 'logs',
    refetchInterval: 15000,
  })

  // 概览 tab 所需的运行统计（按 api.name 过滤）
  const apiRoutes = (usageData?.routes ?? []).filter(r => r.api === api.name)
  const totalReq = apiRoutes.reduce((s, r) => s + r.requests, 0)
  const totalOk = apiRoutes.reduce((s, r) => s + r.success, 0)
  const totalFail = apiRoutes.reduce((s, r) => s + r.failed, 0)
  const avgDuration = totalReq > 0
    ? apiRoutes.reduce((s, r) => s + (r.avgDurationMs ?? 0) * r.requests, 0) / totalReq
    : null

  // 日志 tab：按 api.name 过滤
  const apiLogs = (logsData?.items ?? []).filter(e => e.api === api.name)

  return (
    <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm flex flex-col min-h-0">
      {/* ---- 头部行 ---- */}
      <div className="px-5 py-4 flex items-start justify-between gap-3">
        <div className="min-w-0">
          <div className="flex items-center gap-2 mb-1">
            <span className="text-heading font-bold text-slate-800">{api.name}</span>
            <StatusBadge status={api.status} />
          </div>
          <div className="flex items-center gap-2 text-body text-slate-500">
            <ProtocolBadge protocol={api.protocol} />
            <span className="font-mono text-caption">{api.basePath || '/'}</span>
            {api.authEnabled && <span className="text-caption text-slate-400">· 需 API Key</span>}
          </div>
          {api.description && <p className="text-body text-slate-400 mt-1 leading-relaxed line-clamp-2">{api.description}</p>}
        </div>
        <div className="flex gap-1.5 shrink-0">
          <Button size="sm" variant="outline" onClick={onEdit}>
            <Pencil className="w-3.5 h-3.5" /> 编辑
          </Button>
          <Button size="sm" onClick={() => setTab('debug')}>
            <PlayCircle className="w-3.5 h-3.5" /> 测试
          </Button>
          {onToggleStatus && (
            <Button size="sm" variant="ghost" onClick={onToggleStatus}>
              {api.status === 'active' ? '停用' : '启用'}
            </Button>
          )}
          {onDelete && (
            <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50" onClick={onDelete}>
              <Trash2 className="w-3.5 h-3.5" />
            </Button>
          )}
        </div>
      </div>

      {/* ---- Tab 栏 ---- */}
      <div className="border-t border-[#E8EDF5] px-5 flex items-center gap-1">
        {TABS.filter(t => !(t.id === 'logs' && remoteGw)).map(t => {
          const Icon = t.icon
          const active = tab === t.id
          return (
            <button
              key={t.id}
              onClick={() => setTab(t.id)}
              className={cn(
                "flex items-center gap-1.5 px-3 py-2.5 text-body transition-colors border-b-2 -mb-px",
                active
                  ? "text-[#4F46E5] border-[#4F46E5] font-medium"
                  : "text-slate-500 border-transparent hover:text-slate-700"
              )}
            >
              <Icon className="w-3.5 h-3.5" /> {t.label}
            </button>
          )
        })}
      </div>

      {/* ---- Tab 内容 ---- */}
      <div className="flex-1 overflow-y-auto px-5 py-4">
        {tab === 'overview' && (
          <OverviewTab
            api={api}
            totalReq={totalReq}
            totalOk={totalOk}
            totalFail={totalFail}
            avgDuration={avgDuration}
            apiLogs={apiLogs}
            remoteGw={remoteGw}
          />
        )}
        {tab === 'routes' && <RoutesTab api={api} onEdit={onEdit} />}
        {tab === 'consumers' && <ConsumersTab api={api} />}
        {tab === 'debug' && <DebugTab api={api} />}
        {tab === 'logs' && !remoteGw && <LogsTab logs={apiLogs} />}
      </div>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 概览 Tab：基本信息 / 公开模型摘要 / 运行状态
// ---------------------------------------------------------------------------

function OverviewTab({ api, totalReq, totalOk, totalFail, avgDuration, apiLogs, remoteGw }: {
  api: ModelApi
  totalReq: number
  totalOk: number
  totalFail: number
  avgDuration: number | null
  apiLogs: AdminRequestEntry[]
  remoteGw: boolean
}) {
  const lastFailed = apiLogs.find(e => e.status >= 400 || e.status === 0)

  return (
    <div className="grid grid-cols-[1fr_1fr] gap-5">
      {/* 基本信息 */}
      <section>
        <h3 className="text-title font-semibold text-slate-700 mb-3">基本信息</h3>
        <div className="rounded-lg border border-[#E8EDF5] overflow-hidden">
          <dl className="divide-y divide-slate-50">
            <KV k="协议" v={<ProtocolBadge protocol={api.protocol} />} />
            <KV k="Base Path" v={<><span className="font-mono">{api.basePath || '/'}</span><CopyButton text={api.basePath || ''} className="ml-1" /></>} />
            <KV k="鉴权" v={api.authEnabled ? '需 API Key' : '免鉴权'} />
            <KV k="公开模型" v={`${api.models.length} 个`} />
            <KV k="兜底链" v={`${api.fallbacks.length} 条`} />
            <KV k="状态" v={<StatusBadge status={api.status} />} />
            {api.createdAt && <KV k="创建时间" v={formatDateTime(api.createdAt)} />}
            {api.updatedAt && <KV k="更新时间" v={formatDateTime(api.updatedAt)} />}
            {api.description && <KV k="描述" v={api.description} />}
          </dl>
        </div>
      </section>

      {/* 运行状态 */}
      <section>
        <h3 className="text-title font-semibold text-slate-700 mb-3">运行状态</h3>
        {remoteGw ? (
          <InfoNotice>该统计仅本网关上下文可用，远程网关下不可见。</InfoNotice>
        ) : totalReq === 0 ? (
          <div className="rounded-lg border border-dashed border-[#E8EDF5] px-4 py-6 text-center text-body text-slate-400">
            该入口尚无请求记录
          </div>
        ) : (
          <div className="rounded-lg border border-[#E8EDF5] overflow-hidden">
            <dl className="divide-y divide-slate-50">
              <KV k="总请求" v={<span className="tabular-nums font-semibold text-slate-700">{totalReq}</span>} />
              <KV k="成功" v={<span className="tabular-nums text-[#16A36A]">{totalOk}</span>} />
              <KV k="失败" v={<span className="tabular-nums text-[#E05252]">{totalFail}</span>} />
              <KV k="平均耗时" v={avgDuration != null ? `${Math.round(avgDuration)} ms` : '—'} />
              <KV k="最近错误" v={
                lastFailed
                  ? <span className="text-red-500">{lastFailed.model} · {lastFailed.status || '网络'} · {lastFailed.durationMs} ms</span>
                  : <span className="text-slate-400">无</span>
              } />
            </dl>
            <div className="bg-slate-50 px-3 py-1.5 text-caption text-slate-400">
              进程内统计 · 重启清零
            </div>
          </div>
        )}
      </section>

      {/* 公开模型摘要表（跨两列） */}
      <section className="col-span-2">
        <h3 className="text-title font-semibold text-slate-700 mb-3">公开模型</h3>
        {api.models.length === 0 ? (
          <div className="rounded-lg border border-dashed border-[#E8EDF5] px-4 py-6 text-center text-body text-slate-400">
            该入口没有公开模型
          </div>
        ) : (
          <Table>
            <THead>
              <TR className="hover:bg-transparent">
                <TH>公开模型</TH>
                <TH>路由策略</TH>
                <TH>供应商数</TH>
                <TH>路由数</TH>
              </TR>
            </THead>
            <TBody>
              {api.models.map(m => {
                const strategy = m.routes.length === 1 ? '单供应商' : '负载均衡'
                const providerCount = new Set(m.routes.map(r => r.providerId)).size
                return (
                  <TR key={m.id}>
                    <TD><span className="font-mono text-body font-semibold text-slate-700 bg-slate-100 border border-slate-200 rounded px-1.5 py-0.5">{m.publicName}</span></TD>
                    <TD><span className={cn("text-caption px-2 py-0.5 rounded-full font-medium", strategy === '负载均衡' ? "bg-[#F0EEFF] text-[#4F46E5]" : "bg-slate-100 text-slate-600")}>{strategy}</span></TD>
                    <TD className="tabular-nums text-slate-600">{providerCount}</TD>
                    <TD className="tabular-nums text-slate-600">{m.routes.length}</TD>
                  </TR>
                )
              })}
            </TBody>
          </Table>
        )}
      </section>
    </div>
  )
}

function KV({ k, v }: { k: string; v: React.ReactNode }) {
  return (
    <div className="flex items-center gap-3 px-3.5 py-2 text-body">
      <span className="text-slate-400 w-[80px] shrink-0">{k}</span>
      <span className="text-slate-700">{v}</span>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 模型路由 Tab：只读详情 + 编辑入口。编辑走整体提交的编辑器（右侧工作区原地编辑）。
// ---------------------------------------------------------------------------

function RoutesTab({ api, onEdit }: { api: ModelApi; onEdit: () => void }) {
  const [expandedId, setExpandedId] = useState<number | null>(null)

  return (
    <div className="space-y-5">
      {/* 头部 */}
      <div className="flex items-center justify-between">
        <h3 className="text-title font-semibold text-slate-700">模型路由配置</h3>
        <Button size="sm" variant="outline" onClick={onEdit}>
          <Pencil className="w-3.5 h-3.5" /> 编辑路由配置
        </Button>
      </div>

      {/* 公开模型 → 路由 折叠卡片 */}
      {api.models.length === 0 ? (
        <div className="rounded-lg border border-dashed border-[#E8EDF5] px-4 py-6 text-center text-body text-slate-400">
          该入口没有公开模型
        </div>
      ) : (
        <div className="space-y-2">
          {api.models.map(m => {
            const isExpanded = expandedId === m.id
            const totalWeight = m.routes.reduce((s, r) => s + (r.weight || 0), 0)
            const strategy = m.routes.length === 1 ? '单供应商' : '负载均衡'
            const providerCount = new Set(m.routes.map(r => r.providerId)).size
            return (
              <div key={m.id} className="rounded-lg border border-[#E8EDF5] bg-white overflow-hidden">
                {/* 卡片头：可点击展开 */}
                <button
                  className="w-full px-4 py-3 flex items-center gap-3 hover:bg-slate-50 transition-colors text-left"
                  onClick={() => setExpandedId(isExpanded ? null : m.id)}
                >
                  <span className="text-caption text-slate-400">{isExpanded ? '▾' : '▸'}</span>
                  <span className="font-mono text-body font-semibold text-slate-700 bg-slate-100 border border-slate-200 rounded px-1.5 py-0.5">{m.publicName}</span>
                  <span className={cn("text-caption px-2 py-0.5 rounded-full font-medium", strategy === '负载均衡' ? "bg-[#F0EEFF] text-[#4F46E5]" : "bg-slate-100 text-slate-600")}>{strategy}</span>
                  <span className="text-caption text-slate-400">{providerCount} 个供应商 · {m.routes.length} 条路由</span>
                </button>
                {/* 展开：路由子表 */}
                {isExpanded && (
                  <div className="border-t border-slate-50">
                    <table className="w-full text-caption">
                      <thead>
                        <tr className="bg-slate-50">
                          <th className="text-left py-2 px-4 font-medium text-slate-400">供应商</th>
                          <th className="text-left py-2 px-4 font-medium text-slate-400">上游模型</th>
                          <th className="text-left py-2 px-4 font-medium text-slate-400 w-[200px]">权重</th>
                        </tr>
                      </thead>
                      <tbody className="divide-y divide-slate-50">
                        {m.routes.map(r => {
                          const pct = totalWeight > 0 && r.weight > 0 ? Math.round((r.weight / totalWeight) * 100) : 0
                          return (
                            <tr key={r.id}>
                              <td className="py-2.5 px-4 text-slate-600">{r.providerName ?? '?'}</td>
                              <td className="py-2.5 px-4 font-mono text-slate-700">{r.modelName ?? <span className="italic text-slate-400">透传</span>}</td>
                              <td className="py-2.5 px-4">
                                <div className="flex items-center gap-2">
                                  <div className="flex-1 h-1.5 rounded-full bg-[#EEF2FF] overflow-hidden">
                                    <div className="h-full rounded-full bg-[#4F46E5]/70" style={{ width: `${pct}%` }} />
                                  </div>
                                  <span className="w-10 text-right tabular-nums text-slate-600">{pct}%</span>
                                </div>
                              </td>
                            </tr>
                          )
                        })}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            )
          })}
        </div>
      )}

      {/* Fallback 兜底链 */}
      {api.fallbacks.length > 0 && (
        <div>
          <h3 className="text-title font-semibold text-slate-700 mb-3">Fallback 兜底链</h3>
          <div className="rounded-lg border border-[#E8EDF5] bg-white px-4 py-3 flex flex-wrap items-center gap-3">
            {api.fallbacks.map((f, fi) => (
              <span key={f.id} className="inline-flex items-center gap-1.5 text-body">
                <span className="font-semibold text-slate-400 bg-slate-100 rounded-full w-5 h-5 inline-flex items-center justify-center text-caption">{fi + 1}</span>
                <span className="text-slate-600">{f.providerName ?? '?'}</span>
                <span className="text-slate-300">/</span>
                {f.modelName
                  ? <span className="font-mono text-slate-700">{f.modelName}</span>
                  : <span className="italic text-slate-400">透传</span>}
                {fi < api.fallbacks.length - 1 && <span className="text-slate-300 ml-1">→</span>}
              </span>
            ))}
          </div>
        </div>
      )}

      <div className="text-caption text-slate-400 text-center pt-2">
        权重与顺序调整请在编辑器中整体提交
      </div>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 消费者 / 调试测试 Tab：直接内嵌面板
// ---------------------------------------------------------------------------

function ConsumersTab({ api }: { api: ModelApi }) {
  // ConsumersPanel 的 replaceGrants 需要「全部入口列表」做 grantedApis 名称→id 映射，
  // 只传当前 api 会导致其他授权在整体替换时丢失。复用 ['model-apis'] 缓存。
  const { data: apisData } = useQuery({
    queryKey: ['model-apis'],
    queryFn: () => modelApisApi.list(),
  })
  return <ConsumersPanel modelApi={api} modelApis={apisData?.items ?? [api]} />
}

function DebugTab({ api }: { api: ModelApi }) {
  return <ExamplePanel modelApi={api} />
}

// ---------------------------------------------------------------------------
// 日志 Tab：进程内最近 200 条按 api.name 过滤
// ---------------------------------------------------------------------------

function LogsTab({ logs }: { logs: AdminRequestEntry[] }) {
  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between">
        <h3 className="text-title font-semibold text-slate-700">请求日志</h3>
        <span className="text-caption text-slate-400">进程内最近 200 条 · 重启清零</span>
      </div>
      {logs.length === 0 ? (
        <div className="rounded-lg border border-dashed border-[#E8EDF5] px-4 py-6 text-center text-body text-slate-400">
          该入口尚无请求记录
        </div>
      ) : (
        <Table>
          <THead>
            <TR className="hover:bg-transparent">
              <TH>时间</TH>
              <TH>模型</TH>
              <TH>消费者</TH>
              <TH>上游</TH>
              <TH className="text-right">状态</TH>
              <TH className="text-right">耗时</TH>
              <TH className="text-right">Tokens</TH>
            </TR>
          </THead>
          <TBody>
            {logs.map((e, i) => (
              <TR key={`${e.timestamp}-${i}`}>
                <TD className="font-mono text-caption text-slate-500">{new Date(e.timestamp).toLocaleString()}</TD>
                <TD className="text-slate-700">{e.model}</TD>
                <TD className="font-mono text-caption text-slate-500">{e.keyHash.slice(0, 12)}…</TD>
                <TD className="text-slate-600">{e.service}{e.upstreamModel ? <><span className="text-slate-300 mx-1">→</span><span className="font-mono text-slate-700">{e.upstreamModel}</span></> : null}</TD>
                <TD className="text-right">
                  <span className={cn(
                    "font-semibold text-caption px-1.5 py-0.5 rounded",
                    e.status === 200 ? "text-emerald-700 bg-emerald-50"
                    : e.status === 0 ? "text-slate-600 bg-slate-100"
                    : e.status < 500 ? "text-amber-700 bg-amber-50"
                    : "text-red-700 bg-red-50"
                  )}>{e.status === 0 ? '网络' : e.status}</span>
                </TD>
                <TD className="text-right text-slate-500 tabular-nums">{e.durationMs} ms</TD>
                <TD className="text-right text-slate-500 tabular-nums">
                  {e.promptTokens != null ? `${e.promptTokens}/${e.completionTokens}` : '—'}
                </TD>
              </TR>
            ))}
          </TBody>
        </Table>
      )}
    </div>
  )
}
