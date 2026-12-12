import { useQuery } from '@tanstack/react-query'
import ReactECharts from 'echarts-for-react'
import {
  Zap, Boxes, KeyRound, Timer, Activity, LockOpen, Inbox, DollarSign,
} from 'lucide-react'
import {
  adminApi, isAuthError, errorMessage, hasAdminKey, type AdminStatus, type AdminUsage, type AdminConfigView, type AdminRequestLog,
} from '../api'
import { formatDateTime } from '../lib/format'
import { EmptyState } from '../components/list'

/** 5 槽类别色（固定顺序，不随数量循环）——浅底低饱和、足够区分 */
const SERIES = ['#3478F6', '#9875F5', '#35C9C1', '#F5A623', '#F472B6']
const STATUS_OK = '#24B47E'
const STATUS_FAIL = '#EF5350'

const C = {
  primary: '#3478F6', purple: '#9875F5', teal: '#35C9C1',
  success: '#24B47E', warning: '#F5A623', danger: '#EF5350',
  border: '#E8EDF5',
  ink: '#18243B', sub: '#71809A', muted: '#8B99AE',
}

export function DashboardRoute() {
  const s = useQuery({ queryKey: ['status'], queryFn: adminApi.status })
  const u = useQuery({ queryKey: ['usage'], queryFn: adminApi.usage })
  const c = useQuery({ queryKey: ['config'], queryFn: adminApi.config })
  const l = useQuery({ queryKey: ['request-log'], queryFn: () => adminApi.logs(20) })

  const loading = s.isLoading || u.isLoading || c.isLoading || l.isLoading
  const error = s.error ?? u.error ?? c.error ?? l.error

  // 鉴权问题（密钥未配置/错误——后端 fail-closed 404）：整页引导而非空白
  if (isAuthError(error)) return <AuthGate />
  if (error) {
    return (
      <div className="space-y-4">
        <PageHeader />
        <Card className="p-10">
          <EmptyState
            icon={Activity}
            title="管理面数据加载失败"
            hint={errorMessage(error)}
          />
        </Card>
      </div>
    )
  }

  return (
    <Dashboard
      status={s.data}
      usage={u.data}
      config={c.data}
      logs={l.data}
      loading={loading}
    />
  )
}

/** 未配置管理密钥 / 密钥无效的引导页 */
function AuthGate() {
  return (
    <div className="space-y-4">
      <PageHeader />
      <Card className="p-10">
        <EmptyState
          icon={LockOpen}
          title="管理面需要管理密钥"
          hint={
            hasAdminKey()
              ? '当前密钥无效（后端对未授权访问统一返回 404）。请在左侧栏底部重新设置密钥。'
              : '密钥来自 ferry.yaml 的 admin.api-keys。点击左侧栏底部「设置管理密钥」录入。'
          }
        />
      </Card>
    </div>
  )
}

function PageHeader() {
  return (
    <div>
      <h1 className="text-display font-bold m-0 tracking-tight" style={{ color: C.ink }}>概览</h1>
      <p className="text-title mt-1.5" style={{ color: C.sub }}>Ferry 网关运行状态、用量与最近请求（进程内存视角，重启归零）</p>
    </div>
  )
}

/** 多币种估算金额展示：单币种直接展示；多币种并列；空 = 未定价/无数据 */
function fmtCost(costs?: { currency: string; amount: number }[]): string {
  if (!costs?.length) return '—'
  const one = (c: { currency: string; amount: number }) =>
    `${c.currency} ${c.amount >= 1 ? c.amount.toFixed(2) : c.amount.toPrecision(3)}`
  return costs.length === 1 ? one(costs[0]) : costs.slice(0, 3).map(one).join(' · ')
}

function fmtNum(n?: number) {
  if (n == null) return '—'
  if (n >= 1e6) return (n / 1e6).toFixed(1) + 'M'
  if (n >= 1e3) return (n / 1e3).toFixed(1) + 'K'
  return String(n)
}

function Card({ children, className = '' }: { children: React.ReactNode; className?: string }) {
  return <div className={`bg-white rounded-[13px] border shadow-[0_1px_3px_rgba(0,0,0,0.03)] ${className}`} style={{ borderColor: C.border }}>{children}</div>
}

function KpiCard({ icon, bg, label, value, sub }: {
  icon: React.ReactNode; bg: string; label: string; value: string; sub?: string
}) {
  return (
    <Card className="p-[18px]">
      <div className="w-10 h-10 rounded-full flex items-center justify-center mb-3" style={{ background: bg }}>{icon}</div>
      <div className="text-title" style={{ color: C.sub }}>{label}</div>
      <div className="text-display font-semibold mt-1 tracking-tight tabular-nums" style={{ color: C.ink }}>{value}</div>
      {sub && <div className="mt-1.5 h-4 text-body" style={{ color: C.sub }}>{sub}</div>}
    </Card>
  )
}

function SectionHeader({ title, sub }: { title: string; sub?: string }) {
  return (
    <div className="mb-3">
      <h2 className="text-section font-semibold m-0" style={{ color: C.ink }}>{title}</h2>
      {sub && <p className="text-body mt-0.5" style={{ color: C.sub }}>{sub}</p>}
    </div>
  )
}

/** 近 5 分钟窗口条：分钟桶聚合的排障口径（不累计"自启动以来"），回答"最近几分钟怎么样" */
function RecentWindow({ usage }: { usage?: AdminUsage }) {
  const w = usage?.windows?.last5m
  const total = w?.requests ?? 0
  const failed = w?.failed ?? 0
  const rate = total > 0 ? (failed / total) * 100 : 0
  // 失败原因分类（状态码降序，最多展示 3 类，其余并入"其他"）
  const statusEntries = Object.entries(w?.failedByStatus ?? {})
  const shown = statusEntries.slice(0, 3)
  const rest = statusEntries.slice(3).reduce((s, [, n]) => s + n, 0)
  return (
    <Card className="px-5 py-3.5 flex items-center gap-6 flex-wrap">
      <div className="flex items-center gap-2.5 shrink-0">
        <Activity className="w-4 h-4" style={{ color: C.primary }} />
        <span className="text-body font-semibold" style={{ color: C.ink }}>最近 5 分钟</span>
      </div>
      <div className="flex items-center gap-6 flex-wrap text-body tabular-nums" style={{ color: C.sub }}>
        <span>调用 <b style={{ color: C.ink }}>{fmtNum(total)}</b></span>
        <span>失败 <b style={{ color: failed > 0 ? C.danger : C.ink }}>{fmtNum(failed)}</b></span>
        {total > 0 && <span>失败率 <b style={{ color: rate > 5 ? C.danger : C.ink }}>{rate.toFixed(1)}%</b></span>}
        {w?.avgDurationMs != null && <span>平均 <b style={{ color: C.ink }}>{fmtNum(w.avgDurationMs)} ms</b></span>}
        <span style={{ color: C.sub }}>约 {fmtNum(Math.round(total / 5))} 次/分</span>
        {shown.length > 0 && (
          <span className="flex items-center gap-2 flex-wrap">
            {shown.map(([code, n]) => (
              <span key={code} className="rounded px-1.5 py-0.5 text-caption tabular-nums"
                style={{ background: '#FDECEC', color: C.danger }}>{code}×{fmtNum(n)}</span>
            ))}
            {rest > 0 && (
              <span className="rounded px-1.5 py-0.5 text-caption tabular-nums"
                style={{ background: '#FDECEC', color: C.danger }}>其他×{fmtNum(rest)}</span>
            )}
          </span>
        )}
      </div>
    </Card>
  )
}

export function Dashboard({ status, usage, config, logs, loading }: {
  status?: AdminStatus
  usage?: AdminUsage
  config?: AdminConfigView
  logs?: AdminRequestLog
  loading: boolean
}) {
  const rows = usage?.routes ?? []

  const totalReq = rows.reduce((s, r) => s + (r.requests ?? 0), 0)
  const totalOk = rows.reduce((s, r) => s + (r.success ?? 0), 0)
  const totalFail = rows.reduce((s, r) => s + (r.failed ?? 0), 0)
  const avgDuration = (() => {
    const weighted = rows.reduce((s, r) => s + (r.avgDurationMs ?? 0) * (r.requests ?? 0), 0)
    return totalReq > 0 ? Math.round(weighted / totalReq) : null
  })()
  const activeKeys = usage?.keys?.filter(k => k.requests > 0).length ?? 0

  // 按上游服务的请求占比（固定顺序取色，第 5 名起并入 Other——不循环生成色）
  const byService: Record<string, number> = {}
  rows.forEach(r => {
    const k = r.service === '-' ? '网关' : r.service
    byService[k] = (byService[k] ?? 0) + (r.requests ?? 0)
  })
  const serviceEntries = Object.entries(byService).sort((a, b) => b[1] - a[1])
  const top = serviceEntries.slice(0, 4)
  const rest = serviceEntries.slice(4)
  const services = [
    ...top.map(([name, value], i) => ({ name, value, color: SERIES[i] })),
    ...(rest.length ? [{ name: '其他', value: rest.reduce((s, [, v]) => s + v, 0), color: SERIES[4] }] : []),
  ]
  const totalServiceReq = services.reduce((s, x) => s + x.value, 0)

  if (loading) {
    return (
      <div className="space-y-4">
        <PageHeader />
        <div className="text-center py-16 text-title" style={{ color: C.muted }}>加载中…</div>
      </div>
    )
  }

  const entries = logs?.items ?? []

  return (
    <div className="space-y-5">
      <PageHeader />

      {/* ---- KPI ---- */}
      <div className="grid grid-cols-4 gap-4">
        <KpiCard
          icon={<DollarSign className="w-5 h-5" style={{ color: C.primary }} />}
          bg="#EFF6FF" label="总消费金额（估算）" value={fmtCost(usage?.estimatedCosts)}
          sub={usage?.estimatedCosts?.length
            ? `基于已定价模型的 token 用量 · ${usage.routes.reduce((s, r) => s + (r.withUsage ?? 0), 0)} 条带 usage`
            : '在「模型单价」页维护单价后估算'}
        />
        <KpiCard
          icon={<Timer className="w-5 h-5" style={{ color: C.purple }} />}
          bg="#F5F3FF" label="平均耗时" value={avgDuration != null ? `${fmtNum(avgDuration)} ms` : '—'}
          sub={`在途 ${status?.inFlight ?? 0} · 运行 ${formatUptime(status?.uptimeSeconds)}${status?.ready ? '' : ' · 未就绪'}`}
        />
        <KpiCard
          icon={<Zap className="w-5 h-5" style={{ color: C.teal }} />}
          bg="#F0FDFA" label="调用总次数" value={fmtNum(totalReq)}
          sub={`成功 ${fmtNum(totalOk)} · 失败 ${fmtNum(totalFail)} · 入口 ${config?.modelApis.length ?? 0}`}
        />
        <KpiCard
          icon={<KeyRound className="w-5 h-5" style={{ color: C.success }} />}
          bg="#ECFDF5" label="活跃消费者" value={String(activeKeys)}
          sub="本进程周期内发起过调用的 key"
        />
      </div>

      {/* ---- 近 5 分钟窗口（分钟桶聚合，排障口径） ---- */}
      <RecentWindow usage={usage} />

      {/* ---- 图表行 ---- */}
      <div className="grid grid-cols-5 gap-4">
        {/* 请求分布（按服务）：真实数据 */}
        <Card className="col-span-2 p-5">
          <SectionHeader title="请求分布" sub="按上游服务的请求占比" />
          {!totalServiceReq ? (
            <div style={{ height: 220 }}>
              <EmptyState icon={Inbox} title="暂无请求数据" />
            </div>
          ) : (
            <div className="flex items-center gap-6 mt-3" style={{ height: 220 }}>
              <div className="relative flex items-center justify-center shrink-0">
                <ReactECharts option={{
                  series: [{
                    type: 'pie', radius: ['62%', '84%'], center: ['50%', '50%'],
                    label: { show: false },
                    itemStyle: { borderRadius: 5, borderColor: '#fff', borderWidth: 2 },
                    data: services,
                  }]
                }} style={{ width: 165, height: 165 }} opts={{ renderer: 'svg' }} />
                <div className="absolute text-center">
                  <div className="text-section font-bold tabular-nums" style={{ color: C.ink }}>{fmtNum(totalServiceReq)}</div>
                  <div className="text-caption" style={{ color: C.sub }}>总请求</div>
                </div>
              </div>
              <div className="flex-1 space-y-3">
                {services.map(s => (
                  <div key={s.name} className="flex items-center gap-2.5">
                    <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ background: s.color }} />
                    <span className="text-title flex-1 truncate" style={{ color: C.sub }}>{s.name}</span>
                    <span className="text-title font-semibold tabular-nums" style={{ color: C.ink }}>{(s.value / totalServiceReq * 100).toFixed(1)}%</span>
                  </div>
                ))}
              </div>
            </div>
          )}
        </Card>

        {/* 最近请求：/admin/logs ring buffer */}
        <Card className="col-span-3 p-5">
          <SectionHeader title="最近请求" sub="最近 20 条终态请求（进程内明细，重启归零）" />
          {!entries.length ? (
            <div style={{ height: 220 }}>
              <EmptyState icon={Inbox} title="暂无请求明细" hint="调用数据面接口后，这里将展示每次请求的归因与耗时" />
            </div>
          ) : (
            <div className="overflow-x-auto -mx-1">
              <table className="w-full text-body">
                <thead>
                  <tr className="text-left" style={{ color: C.muted }}>
                    <th className="font-medium py-1.5 px-1">时间</th>
                    <th className="font-medium py-1.5 px-1">入口</th>
                    <th className="font-medium py-1.5 px-1">模型</th>
                    <th className="font-medium py-1.5 px-1">上游</th>
                    <th className="font-medium py-1.5 px-1">Key</th>
                    <th className="font-medium py-1.5 px-1 text-right">状态</th>
                    <th className="font-medium py-1.5 px-1 text-right">耗时</th>
                    <th className="font-medium py-1.5 px-1 text-right">Tokens</th>
                    <th className="font-medium py-1.5 px-1 text-right">成本</th>
                  </tr>
                </thead>
                <tbody className="tabular-nums">
                  {entries.map((e, i) => (
                    <tr key={`${e.timestamp}-${i}`} className="border-t" style={{ borderColor: '#F1F5F9' }}>
                      <td className="py-1.5 px-1 whitespace-nowrap" style={{ color: C.sub }}>{formatDateTime(new Date(e.timestamp).toISOString())}</td>
                      <td className="py-1.5 px-1" style={{ color: C.ink }}>{e.api}</td>
                      <td className="py-1.5 px-1" style={{ color: C.ink }}>{e.model}</td>
                      <td className="py-1.5 px-1" style={{ color: C.sub }}>{e.service}</td>
                      <td className="py-1.5 px-1" style={{ color: C.sub }}>{e.keyHash || '—'}</td>
                      <td className="py-1.5 px-1 text-right">
                        <span className="font-medium" style={{ color: e.status < 400 ? STATUS_OK : STATUS_FAIL }}>{e.status}</span>
                      </td>
                      <td className="py-1.5 px-1 text-right" style={{ color: C.sub }}>{e.durationMs} ms</td>
                      <td className="py-1.5 px-1 text-right" style={{ color: C.sub }}
                        title={(e.cacheWriteTokens || e.cacheReadTokens)
                          ? `缓存写入 ${e.cacheWriteTokens ?? 0} · 缓存读取 ${e.cacheReadTokens ?? 0}`
                          : undefined}>
                        {e.promptTokens != null ? `${e.promptTokens}/${e.completionTokens}` : '—'}
                        {e.cacheReadTokens ? <span className="text-[#35C9C1]"> ⚡{e.cacheReadTokens}</span> : null}
                      </td>
                      <td className="py-1.5 px-1 text-right" style={{ color: C.sub }}>
                        {e.estimatedCost != null
                          ? (e.estimatedCost >= 0.01 ? e.estimatedCost.toFixed(4) : e.estimatedCost.toPrecision(3))
                          : '—'}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Card>
      </div>

      {/* ---- 底部：场景（入口）概览 ---- */}
      <Card className="p-5">
        <SectionHeader title="入口概览" sub="每个模型 API 入口的模型数与请求量" />
        {!config?.modelApis.length ? (
          <EmptyState icon={Boxes} title="暂无入口" hint="在「模型 API」页配置入口后此处将展示" />
        ) : (
          <div className="grid grid-cols-3 gap-3">
            {config.modelApis.map(api => {
              const apiRows = rows.filter(r => r.api === api.name)
              const req = apiRows.reduce((s, r) => s + (r.requests ?? 0), 0)
              const fail = apiRows.reduce((s, r) => s + (r.failed ?? 0), 0)
              return (
                <div key={api.name} className="p-3.5 rounded-xl border" style={{ borderColor: '#F1F5F9' }}>
                  <div className="flex items-center justify-between">
                    <span className="text-title font-medium" style={{ color: C.ink }}>{api.name}</span>
                    <span className="text-caption px-2 py-0.5 rounded font-medium"
                      style={{
                        background: status?.ready ? '#ECFDF5' : '#FFF7ED',
                        color: status?.ready ? C.success : C.warning,
                        border: `1px solid ${status?.ready ? '#D1FAE5' : '#FED7AA'}`,
                      }}>
                      {api.protocol}
                    </span>
                  </div>
                  <div className="text-body mt-1.5" style={{ color: C.sub }}>
                    {api.basePath === '/' ? '根路径' : api.basePath} · {api.models.length} 个模型 · 调用 {fmtNum(req)} 次
                    {fail > 0 && <span style={{ color: C.danger }}> · 失败 {fmtNum(fail)}</span>}
                  </div>
                </div>
              )
            })}
          </div>
        )}
      </Card>
    </div>
  )
}

function formatUptime(seconds?: number): string {
  if (seconds == null) return '—'
  if (seconds < 60) return `${seconds} 秒`
  if (seconds < 3600) return `${Math.floor(seconds / 60)} 分钟`
  return `${Math.floor(seconds / 3600)} 小时 ${Math.floor((seconds % 3600) / 60)} 分`
}
