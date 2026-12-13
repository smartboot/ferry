import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Lock, RefreshCw, Activity, Server, KeyRound, Database, FileCode, LogOut } from 'lucide-react'
import { adminApi, errorMessage, loginApi, providersApi } from '../api'
import { Button } from '../components/ui/Button'
import { Badge } from '../components/ui/Badge'
import { PageHeader, EmptyState, InfoNotice } from '../components/list'
import { useToast } from '../components/ui/Toast'

function Card({ title, icon, children, action }: {
  title: string
  icon: React.ReactNode
  children: React.ReactNode
  action?: React.ReactNode
}) {
  return (
    <div className="bg-white rounded-xl border border-[#E8EDF5] shadow-sm p-5">
      <div className="flex items-center justify-between mb-4">
        <div className="flex items-center gap-2.5">
          <div className="w-8 h-8 rounded-lg bg-[#F6F8FC] flex items-center justify-center text-[#3478F6]">{icon}</div>
          <h2 className="text-title font-semibold text-slate-800 m-0">{title}</h2>
        </div>
        {action}
      </div>
      {children}
    </div>
  )
}

function Row({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div className="flex items-center justify-between py-2.5 border-b border-[#F1F5F9] last:border-0">
      <span className="text-body text-slate-500">{label}</span>
      <span className="text-body text-slate-800 font-medium">{children}</span>
    </div>
  )
}

export function SettingsPage() {
  /** 最近一次 reload 的变更摘要行（changes.changed=false 时为空数组不展示） */
  const [reloadChanges, setReloadChanges] = useState<string[]>([])
  const toast = useToast()
  const queryClient = useQueryClient()

  const status = useQuery({ queryKey: ['status'], queryFn: adminApi.status })
  const usage = useQuery({ queryKey: ['usage'], queryFn: adminApi.usage })
  // providers 列表带 mode 字段：判断 DB / YAML 模式
  const providers = useQuery({
    queryKey: ['providers'],
    queryFn: () => providersApi.list(),
    retry: false,
  })

  const logout = useMutation({
    mutationFn: loginApi.logout,
    onSuccess: () => {
      queryClient.clear()
      window.location.hash = '#/login'
    },
  })

  const reload = useMutation({
    mutationFn: adminApi.reload,
    onSuccess: (r) => {
      toast.success(r.message || '配置已热更新')
      setReloadChanges(r.changes && r.changes.changed ? describeChanges(r.changes) : [])
      queryClient.invalidateQueries()
    },
    onError: (e) => toast.error(errorMessage(e)),
  })

  const dbMode = providers.data?.mode === 'db'

  // 会话失效（401）由 api 层统一重定向到登录页，这里不再有密钥录入引导分支

  return (
    <div className="space-y-4">
      <PageHeader title="系统设置" desc="登录会话、运行状态与配置热更新" />

      <div className="grid grid-cols-2 gap-4">
        {/* 登录会话 */}
        <Card title="登录会话" icon={<KeyRound className="w-4 h-4" />}>
          <div className="space-y-3">
            <Row label="状态">
              <span className="inline-flex items-center gap-1.5 text-[#24B47E]">
                <Lock className="w-3.5 h-3.5" />已登录（服务端会话）
              </span>
            </Row>
            <Row label="凭证">ferry.yaml 的 admin.api-keys（登录时校验，浏览器不保存）</Row>
            <Row label="鉴权范围">
              公开面（五类资源/status/reload/metrics）：会话或 Bearer；管理台专属（usage/config/logs/gateway-instances）：仅会话
            </Row>
            <Row label="有效期">空闲超时（feat.yaml server.session.timeout，进程重启后需重新登录）</Row>
            <Row label="接口契约">
              <a href="/openapi.json" target="_blank" rel="noreferrer" className="text-[#3478F6] hover:underline">
                GET /openapi.json
              </a>
              （公开面 OpenAPI 3 规范）
            </Row>
            <div className="pt-1">
              <Button variant="outline" size="sm" loading={logout.isPending} onClick={() => logout.mutate()}>
                <LogOut className="w-3.5 h-3.5" /> 退出登录
              </Button>
            </div>
          </div>
        </Card>

        {/* 运行状态 */}
        <Card title="运行状态" icon={<Activity className="w-4 h-4" />}>
          {status.data ? (
            <div>
              <Row label="网关状态">
                <Badge variant={status.data.ready ? 'success' : 'warning'}>
                  {status.data.ready ? '就绪' : '未就绪'}
                </Badge>
              </Row>
              <Row label="管理面">
                <Badge variant={status.data.adminEnabled ? 'success' : 'destructive'}>
                  {status.data.adminEnabled ? '已启用' : '未启用'}
                </Badge>
              </Row>
              <Row label="配置模式">
                <span className="inline-flex items-center gap-1.5">
                  {dbMode ? <Database className="w-3.5 h-3.5 text-[#9875F5]" /> : <FileCode className="w-3.5 h-3.5 text-[#9875F5]" />}
                  {dbMode ? '数据库（CRUD + 热更新）' : 'YAML 文件（只读快照）'}
                </span>
              </Row>
              <Row label="服务 / 入口">{status.data.services} / {status.data.modelApis}</Row>
              <Row label="在途请求">{status.data.inFlight}</Row>
              <Row label="运行时长">{formatUptime(status.data.uptimeSeconds)}</Row>
              <Row label="统计起点">{usage.data ? new Date(usage.data.since).toLocaleString() : '—'}</Row>
            </div>
          ) : (
            <EmptyState icon={Server} title="状态加载中…" />
          )}
        </Card>
      </div>

      {/* 配置热更新 */}
      <Card title="配置热更新" icon={<RefreshCw className="w-4 h-4" />}>
        {dbMode ? (
          <div className="space-y-3">
            <InfoNotice>
              数据库模式下，各管理页的写操作保存后<b>即时热更新</b>（连接池与路由表整体换代，在途请求持旧引用收尾），无需手动 reload。
              本按钮仅在手动改动 ferry.yaml 的 admin 段等场景需要。
            </InfoNotice>
            <Button
              variant="outline" size="sm"
              loading={reload.isPending}
              onClick={() => reload.mutate()}
            >
              <RefreshCw className="w-3.5 h-3.5" /> 重新加载配置
            </Button>
            {reloadChanges.length > 0 && <ChangeSummary lines={reloadChanges} />}
          </div>
        ) : (
          <div className="space-y-3">
            <InfoNotice>
              YAML 模式下 ferry.yaml 是唯一真源。修改文件后点击下方按钮<b>不重启热更新</b>：
              重新读取并校验配置，校验失败返回 400 且运行时保持原状。
            </InfoNotice>
            <Button
              variant="default" size="sm"
              loading={reload.isPending}
              onClick={() => reload.mutate()}
            >
              <RefreshCw className="w-3.5 h-3.5" /> 热更新配置
            </Button>
            {reloadChanges.length > 0 && <ChangeSummary lines={reloadChanges} />}
          </div>
        )}
      </Card>
    </div>
  )
}

/** reload 响应的变更摘要 → 人类可读行（服务 / 入口两级，值不回显只报字段名） */
function describeChanges(changes: NonNullable<Awaited<ReturnType<typeof adminApi.reload>>['changes']>): string[] {
  const lines: string[] = []
  const svc = changes.services ?? {}
  ;(svc.added ?? []).forEach(n => lines.push(`+ 服务 ${n}`))
  ;(svc.removed ?? []).forEach(n => lines.push(`- 服务 ${n}`))
  ;(svc.changed ?? []).forEach(c => lines.push(`~ 服务 ${c}`))
  const apis = changes.modelApis ?? {}
  ;(apis.added ?? []).forEach(n => lines.push(`+ 入口 ${n}`))
  ;(apis.removed ?? []).forEach(n => lines.push(`- 入口 ${n}`))
  ;(apis.changed ?? []).forEach(c => lines.push(`~ 入口 ${c}`))
  return lines
}

/** 变更摘要列表（最近一次 reload 的结果，操作后即时展示） */
function ChangeSummary({ lines }: { lines: string[] }) {
  return (
    <div className="rounded-lg border border-[#E8EDF5] bg-[#F8FAFC] p-3">
      <div className="text-body font-medium mb-1.5" style={{ color: '#18243B' }}>本次变更摘要</div>
      <ul className="m-0 pl-4 space-y-1">
        {lines.map((line, i) => (
          <li key={i} className="text-body tabular-nums" style={{ color: line.startsWith('+') ? '#24B47E' : line.startsWith('-') ? '#EF5350' : '#71809A' }}>
            {line}
          </li>
        ))}
      </ul>
    </div>
  )
}

function formatUptime(seconds?: number): string {
  if (seconds == null) return '—'
  if (seconds < 60) return `${seconds} 秒`
  if (seconds < 3600) return `${Math.floor(seconds / 60)} 分钟`
  return `${Math.floor(seconds / 3600)} 小时 ${Math.floor((seconds % 3600) / 60)} 分`
}
