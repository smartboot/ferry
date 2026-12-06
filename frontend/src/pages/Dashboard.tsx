import { useQuery } from '@tanstack/react-query'
import ReactECharts from 'echarts-for-react'
import { ArrowRight, DollarSign, Wallet, Zap, Boxes, MessageSquare, PenTool, BarChart3, TrendingUp } from 'lucide-react'
import { fetchJson } from '../api'
import type { Status, Usage, Config } from '../types'

export function DashboardRoute() {
  const s = useQuery<Status>({ queryKey: ['status'], queryFn: () => fetchJson<Status>('/admin/status') })
  const u = useQuery<Usage>({ queryKey: ['usage'],  queryFn: () => fetchJson<Usage>('/admin/usage') })
  const c = useQuery<Config>({ queryKey: ['config'], queryFn: () => fetchJson<Config>('/admin/config') })
  return <Dashboard data={{ status: s.data, usage: u.data, config: c.data }} loading={s.isLoading || u.isLoading || c.isLoading} />
}

function fmtNum(n?: number) {
  if (n == null) return '—'
  if (n >= 1e6) return (n / 1e6).toFixed(1) + 'M'
  if (n >= 1e3) return (n / 1e3).toFixed(1) + 'K'
  return String(n)
}

const C = {
  primary: '#3478F6', purple: '#9875F5', teal: '#35C9C1',
  success: '#24B47E', warning: '#F5A623', danger: '#EF5350',
  border: '#E8EDF5',
  ink: '#18243B', sub: '#71809A', muted: '#8B99AE',
}

function Card({ children, className = '' }: { children: React.ReactNode; className?: string }) {
  return <div className={`bg-white rounded-[13px] border shadow-[0_1px_3px_rgba(0,0,0,0.03)] ${className}`} style={{ borderColor: C.border }}>{children}</div>
}

function KpiCard({ icon, bg, label, value, change, sub, empty }: {
  icon: React.ReactNode; bg: string; label: string; value: string;
  change?: string; sub?: string; empty?: boolean;
}) {
  return (
    <Card className="p-[18px]">
      <div className={`w-10 h-10 rounded-full flex items-center justify-center mb-3`} style={{ background: bg }}>{icon}</div>
      <div className="text-[13px]" style={{ color: C.sub }}>{label}</div>
      <div className="text-[26px] font-semibold mt-1 tracking-tight tabular-nums" style={{ color: C.ink }}>{value}</div>
      <div className="flex items-center gap-1.5 mt-1.5 h-4">
        {change && (
          <span className="inline-flex items-center gap-0.5 text-[11px] font-medium" style={{ color: C.success }}>
            <TrendingUp className="w-3 h-3" />{change}
          </span>
        )}
        {sub && <span className="text-[11px]" style={{ color: empty ? C.muted : C.sub }}>{sub}</span>}
      </div>
    </Card>
  )
}

function SectionHeader({ title, sub, action }: { title: string; sub?: string; action?: React.ReactNode }) {
  return (
    <div className="flex items-center justify-between mb-3">
      <div>
        <h2 className="text-[16px] font-semibold m-0" style={{ color: C.ink }}>{title}</h2>
        {sub && <p className="text-[12px] mt-0.5" style={{ color: C.sub }}>{sub}</p>}
      </div>
      {action}
    </div>
  )
}

function LinkAction({ text }: { text: string }) {
  return (
    <button className="text-[11px] flex items-center gap-0.5 hover:gap-1 transition-all" style={{ color: C.primary }}>
      {text} <ArrowRight className="w-3 h-3" />
    </button>
  )
}

/* 空状态占位（用于后端未支持的模块） */
function EmptyState({ icon, text, hint }: { icon: React.ReactNode; text: string; hint?: string }) {
  return (
    <div className="flex flex-col items-center justify-center py-10">
      <div className="w-12 h-12 rounded-full flex items-center justify-center mb-3" style={{ background: '#F6F8FC', color: C.muted }}>
        {icon}
      </div>
      <div className="text-[13px]" style={{ color: C.sub }}>{text}</div>
      {hint && <div className="text-[11px] mt-1" style={{ color: C.muted }}>{hint}</div>}
    </div>
  )
}

export function Dashboard({ data, loading }: { data: { status?: Status; usage?: Usage; config?: Config }; loading: boolean }) {
  const { status, usage, config } = data
  const rows = usage?.routes ?? []

  const totalReq = rows.reduce((s, r) => s + (r.requests ?? 0), 0)
  const totalOk = rows.reduce((s, r) => s + (r.success ?? 0), 0)
  const totalFail = rows.reduce((s, r) => s + (r.failed ?? 0), 0)

  const byService: Record<string, number> = {}
  rows.forEach(r => { const k = r.service === '-' ? '网关' : r.service; byService[k] = (byService[k] ?? 0) + (r.requests ?? 0) })
  const services = Object.entries(byService).map(([name, value], i) => ({ name, value, color: [C.primary, C.purple, C.teal, C.warning, '#F472B6'][i % 5] }))
  const totalServiceReq = services.reduce((s, x) => s + x.value, 0)

  const scenarios = (config?.modelApis ?? []).map(api => ({
    name: api.name,
    protocol: api.protocol,
    modelCount: api.models.length,
    requests: rows.filter(r => r.api === api.name).reduce((s, r) => s + (r.requests ?? 0), 0),
    failed: rows.filter(r => r.api === api.name).reduce((s, r) => s + (r.failed ?? 0), 0),
  }))

  const scenarioIcons = [
    { icon: MessageSquare, bg: '#EFF6FF', color: C.primary },
    { icon: PenTool, bg: '#F5F3FF', color: C.purple },
    { icon: BarChart3, bg: '#ECFDF5', color: C.success },
    { icon: Boxes, bg: '#FFFBEB', color: C.warning },
  ]

  if (loading) {
    return <div className="text-center py-20 text-sm" style={{ color: C.muted }}>加载中…</div>
  }

  return (
    <div className="space-y-5">
      {/* ---- 问候 ---- */}
      <div className="flex items-end justify-between">
        <div>
          <h1 className="text-[28px] font-bold m-0 tracking-tight" style={{ color: C.ink }}>你好，张三 <span className="text-[22px]">👋</span></h1>
          <p className="text-[14px] mt-1.5" style={{ color: C.sub }}>欢迎使用 Ferry AI 企业智能管理平台，开启高效的 AI 应用之旅</p>
        </div>
        <button className="flex items-center gap-2 px-4 py-2 bg-white rounded-lg text-[13px] border hover:shadow transition-shadow"
          style={{ color: C.sub, borderColor: C.border }}>
          <svg className="w-3.5 h-3.5" fill="none" stroke="currentColor" strokeWidth="2" viewBox="0 0 24 24" style={{ color: C.muted }}>
            <rect x="3" y="4" width="18" height="18" rx="2"/><path d="M16 2v4M8 2v4M3 10h18"/>
          </svg>
          最近 30 天
          <svg className="w-3.5 h-3.5" fill="none" stroke="currentColor" strokeWidth="2" viewBox="0 0 24 24" style={{ color: C.muted }}><path d="M6 9l6 6 6-6"/></svg>
        </button>
      </div>

      {/* ---- KPI：全部真实数据或明确标注待接入 ---- */}
      <div className="grid grid-cols-4 gap-4">
        <KpiCard
          icon={<DollarSign className="w-5 h-5" style={{ color: C.primary }} />}
          bg="#EFF6FF" label="总消费金额" value="—"
          sub="待接入计费引擎" empty
        />
        <KpiCard
          icon={<Wallet className="w-5 h-5" style={{ color: C.success }} />}
          bg="#ECFDF5" label="本月预算使用" value="—"
          sub="待配置预算" empty
        />
        <KpiCard
          icon={<Zap className="w-5 h-5" style={{ color: C.purple }} />}
          bg="#F5F3FF" label="调用总次数" value={fmtNum(totalReq)}
          sub={`成功 ${fmtNum(totalOk)} · 失败 ${fmtNum(totalFail)}`}
        />
        <KpiCard
          icon={<Boxes className="w-5 h-5" style={{ color: C.teal }} />}
          bg="#F0FDFA" label="活跃场景数" value={String(config?.modelApis.length ?? 0)}
          sub={`服务 ${config?.services.length ?? 0} 个`}
        />
      </div>

      {/* ---- 图表行 ---- */}
      <div className="grid grid-cols-5 gap-4">
        {/* 费用趋势：后端无计费数据，空状态 */}
        <Card className="col-span-3 p-5">
          <div className="flex items-center justify-between mb-3">
            <div>
              <h2 className="text-[16px] font-semibold m-0" style={{ color: C.ink }}>费用趋势</h2>
              <p className="text-[12px] mt-0.5" style={{ color: C.sub }}>按时间维度的费用变化</p>
            </div>
          </div>
          <div style={{ height: 240 }}>
            <EmptyState
              icon={<svg className="w-6 h-6" fill="none" stroke="currentColor" strokeWidth="1.5" viewBox="0 0 24 24"><path d="M3 3v18h18"/><path d="M7 14l4-4 3 3 5-6"/></svg>}
              text="暂无费用数据"
              hint="接入计费引擎（阶段三）后，此处将展示费用趋势"
            />
          </div>
        </Card>

        {/* 请求分布：真实数据（注意标题语义诚实——统计的是请求次数，不是费用） */}
        <Card className="col-span-2 p-5">
          <SectionHeader title="请求分布" sub="按上游服务的请求占比" />
          {!totalServiceReq ? (
            <div style={{ height: 220 }}>
              <EmptyState
                icon={<svg className="w-6 h-6" fill="none" stroke="currentColor" strokeWidth="1.5" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><path d="M12 8v4l3 3"/></svg>}
                text="暂无请求数据"
              />
            </div>
          ) : (
            <div className="flex items-center gap-6 mt-3" style={{ height: 220 }}>
              <div className="relative flex items-center justify-center shrink-0">
                <ReactECharts option={{
                  series: [{
                    type: 'pie', radius: ['62%', '84%'], center: ['50%','50%'],
                    label: { show: false },
                    itemStyle: { borderRadius: 5, borderColor: '#fff', borderWidth: 2 },
                    data: services,
                  }]
                }} style={{ width: 165, height: 165 }} opts={{ renderer: 'svg' }} />
                <div className="absolute text-center">
                  <div className="text-[20px] font-bold tabular-nums" style={{ color: C.ink }}>{fmtNum(totalServiceReq)}</div>
                  <div className="text-[10px]" style={{ color: C.sub }}>总请求</div>
                </div>
              </div>
              <div className="flex-1 space-y-3">
                {services.map(s => (
                  <div key={s.name} className="flex items-center gap-2.5">
                    <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ background: s.color }} />
                    <span className="text-[13px] flex-1 truncate" style={{ color: C.sub }}>{s.name}</span>
                    <span className="text-[13px] font-semibold tabular-nums" style={{ color: C.ink }}>{(s.value / totalServiceReq * 100).toFixed(1)}%</span>
                  </div>
                ))}
              </div>
            </div>
          )}
        </Card>
      </div>

      {/* ---- 底部三卡 ---- */}
      <div className="grid grid-cols-3 gap-4">
        {/* 场景概览：真实数据 */}
        <Card className="p-5">
          <SectionHeader title="场景概览" action={<LinkAction text="查看全部" />} />
          {!scenarios.length ? (
            <EmptyState
              icon={<svg className="w-6 h-6" fill="none" stroke="currentColor" strokeWidth="1.5" viewBox="0 0 24 24"><rect x="3" y="3" width="18" height="18" rx="2"/><path d="M3 9h18M9 3v18"/></svg>}
              text="暂无场景"
              hint="配置 model-apis 后此处将展示场景列表"
            />
          ) : (
            <div className="space-y-3">
              {scenarios.map((sc, i) => {
                const cfg = scenarioIcons[i % scenarioIcons.length]
                const Icon = cfg.icon
                const running = status?.ready
                return (
                  <div key={sc.name} className="flex items-center gap-3">
                    <div className="w-9 h-9 rounded-lg flex items-center justify-center shrink-0" style={{ background: cfg.bg }}>
                      <Icon className="w-4 h-4" style={{ color: cfg.color }} />
                    </div>
                    <div className="flex-1 min-w-0">
                      <div className="text-[13px] font-medium" style={{ color: C.ink }}>{sc.name}</div>
                      <div className="text-[11px] mt-0.5" style={{ color: C.sub }}>{sc.modelCount} 个模型 · 调用 {fmtNum(sc.requests)} 次{sc.failed ? ` · 失败 ${fmtNum(sc.failed)}` : ''}</div>
                    </div>
                    <span className="text-[10px] px-2 py-0.5 rounded font-medium shrink-0"
                      style={{ background: running ? '#ECFDF5' : '#FFF7ED', color: running ? C.success : C.warning, border: `1px solid ${running ? '#D1FAE5' : '#FED7AA'}` }}>
                      {running ? '运行中' : '未就绪'}
                    </span>
                  </div>
                )
              })}
            </div>
          )}
        </Card>

        {/* 预算管理：后端无预算数据，空状态 */}
        <Card className="p-5">
          <SectionHeader title="预算管理" action={<LinkAction text="查看详情" />} />
          <div className="flex flex-col items-center justify-center py-8">
            <div className="w-14 h-14 rounded-full flex items-center justify-center mb-3" style={{ background: '#F6F8FC', color: C.muted }}>
              <Wallet className="w-6 h-6" />
            </div>
            <div className="text-[13px]" style={{ color: C.sub }}>尚未配置预算</div>
            <div className="text-[11px] mt-1 text-center max-w-[220px]" style={{ color: C.muted }}>
              配置预算后，Ferry 将实时追踪消费并执行预警与限制
            </div>
            <button className="mt-3 px-4 py-1.5 rounded-lg text-[12px] font-medium text-white transition-opacity hover:opacity-90" style={{ background: C.primary }}>
              配置预算
            </button>
          </div>
        </Card>

        {/* 最新动态：无事件流 API，空状态 */}
        <Card className="p-5">
          <SectionHeader title="最新动态" action={<LinkAction text="查看全部" />} />
          {status?.ready && totalReq >= 0 ? (
            <div className="space-y-3">
              {/* 仅展示可从 status/usage 推导的真实运行事件，不虚构业务动态 */}
              <div className="flex gap-3">
                <div className="flex flex-col items-center">
                  <span className="w-1.5 h-1.5 rounded-full mt-1 shrink-0" style={{ background: C.success }} />
                  <span className="w-px flex-1 mt-1" style={{ background: '#F1F5F9' }} />
                </div>
                <div className="flex-1 min-w-0 pb-1">
                  <div className="text-[10px]" style={{ color: C.muted }}>实时</div>
                  <div className="text-[11px] mt-0.5 leading-relaxed" style={{ color: C.sub }}>
                    网关运行中 · 在途 {status?.inFlight ?? 0} 请求 · 累计处理 {fmtNum(totalReq)} 次
                  </div>
                </div>
              </div>
              <div className="flex gap-3">
                <div className="flex flex-col items-center">
                  <span className="w-1.5 h-1.5 rounded-full mt-1 shrink-0" style={{ background: C.primary }} />
                </div>
                <div className="flex-1 min-w-0">
                  <div className="text-[10px]" style={{ color: C.muted }}>系统</div>
                  <div className="text-[11px] mt-0.5 leading-relaxed" style={{ color: C.sub }}>
                    服务 {config?.services.length ?? 0} 个 · 入口 {config?.modelApis.length ?? 0} 个 · 运行 {Math.floor((status?.uptimeSeconds ?? 0) / 60)} 分钟
                  </div>
                </div>
              </div>
            </div>
          ) : (
            <EmptyState
              icon={<svg className="w-6 h-6" fill="none" stroke="currentColor" strokeWidth="1.5" viewBox="0 0 24 24"><path d="M3 12h4l3-8 4 16 3-8h4"/></svg>}
              text="暂无动态"
            />
          )}
        </Card>
      </div>
    </div>
  )
}
