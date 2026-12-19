import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Lock, RefreshCw, Activity, Server, KeyRound, Database, LogOut } from 'lucide-react'
import { adminApi, loginApi, providersApi } from '../api'
import { Button } from '../components/ui/Button'
import { Badge } from '../components/ui/Badge'
import { PageHeader, EmptyState } from '../components/list'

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
          <div className="w-8 h-8 rounded-lg bg-[#F6F8FC] flex items-center justify-center text-[#4F46E5]">{icon}</div>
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
  const queryClient = useQueryClient()

  const status = useQuery({ queryKey: ['status'], queryFn: adminApi.status })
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

  const dbMode = providers.data?.mode === 'db'

  // 会话失效（401）由 api 层统一重定向到登录页，这里不再有密钥录入引导分支

  return (
    <div className="space-y-4">
      <PageHeader title="系统设置" desc="登录会话、运行状态与配置自动热更新" />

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
              /admin 全部：仅登录会话；/api/v1 资源接口：Authorization 优先（服务间/脚本），未传回落会话
            </Row>
            <Row label="有效期">空闲超时（feat.yaml server.session.timeout）</Row>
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
              <Row label="运行时长">{formatUptime(status.data.uptimeSeconds)}</Row>
              <Row label="在途请求">{status.data.inFlight}</Row>
              <Row label="配置模式">
                <Badge variant="info">
                  {dbMode ? '数据库模式（DB）' : 'YAML 模式'}
                </Badge>
              </Row>
              <Row label="就绪检查">
                <a href="/readyz" target="_blank" rel="noreferrer" className="text-[#4F46E5] hover:underline">
                  GET /readyz
                </a>
              </Row>
            </div>
          ) : (
            <EmptyState icon={Server} title="状态加载中…" />
          )}
        </Card>

        {/* 配置热更新 */}
        <Card title="配置热更新" icon={<RefreshCw className="w-4 h-4" />}>
          <div className="space-y-2">
            <Row label="触发方式">
              <Badge variant="success">自动（后台 30s 轮询）</Badge>
            </Row>
            {dbMode ? (
              <div className="text-body text-slate-500 leading-relaxed">
                数据库模式下，本网关的写操作保存后<b>即时热更新</b>；数据面同时每 30s 轮询
                配置表指纹（行数 + 变更时间），其他实例或外部对 DB 的改动会在下一轮
                自动收敛——多实例共享同一 DB 时配置天然一致。
              </div>
            ) : (
              <div className="text-body text-slate-500 leading-relaxed">
                YAML 模式下 ferry.yaml 是唯一真源。数据面每 30s 检查文件 mtime，
                修改保存后自动重读校验（校验失败保持原快照，下轮重试），无需任何手动操作。
              </div>
            )}
          </div>
        </Card>

        {/* 数据与存储 */}
        <Card title="数据与存储" icon={<Database className="w-4 h-4" />}>
          <Row label="消费者密钥">SHA-256 不可逆存储</Row>
          <Row label="供应商密钥">AES-256-GCM 加密存储</Row>
          <Row label="请求日志">进程内 ring buffer（最近 200 条）</Row>
          <Row label="用量统计">按 api × model × service × keyHash 归集</Row>
          <Row label="费用统计">请求时记录 token 用量，定时任务结合单价区间聚合（规划中）</Row>
        </Card>
      </div>
    </div>
  )
}

function formatUptime(seconds?: number): string {
  if (seconds == null) return '—'
  if (seconds < 60) return `${seconds} 秒`
  if (seconds < 3600) return `${Math.floor(seconds / 60)} 分钟`
  return `${Math.floor(seconds / 3600)} 小时 ${Math.floor((seconds % 3600) / 60)} 分`
}
