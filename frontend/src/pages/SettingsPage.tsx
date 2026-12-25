import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import {
  Lock, RefreshCw, Activity, Server, KeyRound, Database, LogOut,
  ShieldCheck, UserRound, UserPlus, RotateCcw, Trash2, Power,
} from 'lucide-react'
import { adminApi, adminUsersApi, loginApi, providersApi, errorMessage, RequestError } from '../api'
import type { AdminUser } from '../api'
import { Button } from '../components/ui/Button'
import { Badge } from '../components/ui/Badge'
import { Input } from '../components/ui/Input'
import { useToast } from '../components/ui/Toast'
import { PageHeader, EmptyState } from '../components/list'
import { formatDateTime } from '../lib/format'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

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
    <div className="flex items-center justify-between gap-4 py-2.5 border-b border-[#F1F5F9] last:border-0">
      <span className="shrink-0 text-body text-slate-500">{label}</span>
      <span className="text-body text-slate-800 font-medium text-right">{children}</span>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 修改密码（本人）
// ---------------------------------------------------------------------------

function ChangePasswordCard() {
  const toast = useToast()
  const [current, setCurrent] = useState('')
  const [next, setNext] = useState('')
  const [confirm, setConfirm] = useState('')
  const [error, setError] = useState<string | undefined>()

  const mutation = useMutation({
    mutationFn: () => adminUsersApi.changePassword(current, next),
    onSuccess: () => {
      toast.success('密码已修改，其他已登录会话已失效')
      setCurrent('')
      setNext('')
      setConfirm('')
      setError(undefined)
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const submit = () => {
    if (!current) {
      setError('请输入当前密码')
      return
    }
    if (next.length < 8) {
      setError('新密码长度至少 8 位')
      return
    }
    if (next !== confirm) {
      setError('两次输入的新密码不一致')
      return
    }
    setError(undefined)
    mutation.mutate()
  }

  return (
    <Card title="修改密码" icon={<ShieldCheck className="w-4 h-4" />}>
      <form
        noValidate
        className="space-y-3"
        onSubmit={e => {
          e.preventDefault()
          submit()
        }}
      >
        <Input label="当前密码" type="password" autoComplete="current-password"
          value={current} onChange={e => setCurrent(e.target.value)} />
        <Input label="新密码（至少 8 位）" type="password" autoComplete="new-password"
          value={next} onChange={e => setNext(e.target.value)} />
        <Input label="确认新密码" type="password" autoComplete="new-password"
          value={confirm} onChange={e => setConfirm(e.target.value)} error={error} />
        <div className="flex items-center justify-between gap-3 pt-1">
          <span className="text-caption text-slate-400">修改后其他已登录会话自动失效</span>
          <Button type="submit" size="sm" loading={mutation.isPending}>保存新密码</Button>
        </div>
      </form>
    </Card>
  )
}

// ---------------------------------------------------------------------------
// 管理员账户（列表 / 新增 / 启停 / 重置密码 / 删除）
// ---------------------------------------------------------------------------

function AdminUsersCard({ currentUsername }: { currentUsername?: string }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [creating, setCreating] = useState(false)
  const [resetting, setResetting] = useState<AdminUser | null>(null)
  const [deleting, setDeleting] = useState<AdminUser | null>(null)

  const users = useQuery({ queryKey: ['admin-users'], queryFn: () => adminUsersApi.list() })
  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['admin-users'] })

  const toggle = useMutation({
    mutationFn: (user: AdminUser) =>
      user.status === 'active' ? adminUsersApi.disable(user.id) : adminUsersApi.enable(user.id),
    onSuccess: (_, user) => {
      toast.success(user.status === 'active' ? `已停用：${user.username}` : `已启用：${user.username}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const remove = useMutation({
    mutationFn: (user: AdminUser) => adminUsersApi.remove(user.id),
    onSuccess: (_, user) => {
      toast.success(`已删除：${user.username}`)
      setDeleting(null)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const items = users.data?.items ?? []

  return (
    <Card
      title="管理员账户"
      icon={<UserRound className="w-4 h-4" />}
      action={
        <Button size="sm" onClick={() => setCreating(true)}>
          <UserPlus className="w-3.5 h-3.5" /> 新增管理员
        </Button>
      }
    >
      {users.isLoading ? (
        <EmptyState icon={Server} title="加载中…" />
      ) : items.length === 0 ? (
        <EmptyState icon={UserRound} title="暂无管理员账户" />
      ) : (
        <div className="divide-y divide-[#F1F5F9]">
          {items.map(user => {
            const active = user.status === 'active'
            return (
              <div key={user.id} className="flex items-center justify-between gap-3 py-2.5">
                <div className="min-w-0">
                  <div className="flex items-center gap-2 text-body">
                    <span className="font-medium text-slate-800 truncate">{user.username}</span>
                    {user.displayName && (
                      <span className="text-caption text-slate-400 truncate">{user.displayName}</span>
                    )}
                    {user.username === currentUsername && <Badge variant="info">当前登录</Badge>}
                    <Badge variant={active ? 'success' : 'destructive'}>{active ? '启用' : '停用'}</Badge>
                  </div>
                  <div className="mt-0.5 text-caption text-slate-400">
                    创建于 {formatDateTime(user.createdAt)}
                  </div>
                </div>
                <div className="flex shrink-0 items-center gap-1">
                  <Button
                    variant="ghost"
                    size="sm"
                    loading={toggle.isPending && toggle.variables?.id === user.id}
                    onClick={() => toggle.mutate(user)}
                  >
                    <Power className="w-3.5 h-3.5" /> {active ? '停用' : '启用'}
                  </Button>
                  <Button variant="ghost" size="sm" onClick={() => setResetting(user)}>
                    <RotateCcw className="w-3.5 h-3.5" /> 重置密码
                  </Button>
                  <Button variant="ghost" size="sm" onClick={() => setDeleting(user)}>
                    <Trash2 className="w-3.5 h-3.5" /> 删除
                  </Button>
                </div>
              </div>
            )
          })}
        </div>
      )}

      {creating && <CreateUserDialog onClose={() => setCreating(false)} onSaved={invalidate} />}
      {resetting && <ResetPasswordDialog user={resetting} onClose={() => setResetting(null)} onSaved={invalidate} />}
      {deleting && (
        <AlertDialog open onOpenChange={open => !open && setDeleting(null)}>
          <AlertDialogContent>
            <AlertDialogHeader>
              <AlertDialogTitle>删除管理员</AlertDialogTitle>
              <AlertDialogDescription>
                确认删除管理员「{deleting.username}」？删除后该账户的登录会话立即失效，且无法恢复。
              </AlertDialogDescription>
            </AlertDialogHeader>
            <AlertDialogFooter>
              <AlertDialogCancel disabled={remove.isPending}>取消</AlertDialogCancel>
              <AlertDialogAction
                variant="destructive"
                disabled={remove.isPending}
                onClick={e => {
                  e.preventDefault()
                  remove.mutate(deleting)
                }}
              >
                {remove.isPending ? '删除中…' : '删除'}
              </AlertDialogAction>
            </AlertDialogFooter>
            {remove.error != null && (
              <div className="text-body text-red-600 px-6 pb-3">{errorMessage(remove.error)}</div>
            )}
          </AlertDialogContent>
        </AlertDialog>
      )}
    </Card>
  )
}

function CreateUserDialog({ onClose, onSaved }: { onClose: () => void; onSaved: () => void }) {
  const toast = useToast()
  const [username, setUsername] = useState('')
  const [displayName, setDisplayName] = useState('')
  const [password, setPassword] = useState('')
  const [errors, setErrors] = useState<{ username?: string; password?: string }>({})

  const mutation = useMutation({
    mutationFn: () => adminUsersApi.create({
      username: username.trim(),
      password,
      displayName: displayName.trim() || null,
    }),
    onSuccess: () => {
      toast.success(`管理员已创建：${username.trim()}`)
      onSaved()
      onClose()
    },
  })

  const submit = () => {
    const errs: { username?: string; password?: string } = {}
    if (!username.trim()) errs.username = '用户名不能为空'
    if (password.length < 8) errs.password = '密码长度至少 8 位'
    setErrors(errs)
    if (Object.keys(errs).length > 0) return
    mutation.mutate()
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[460px]">
        <DialogHeader>
          <DialogTitle>新增管理员</DialogTitle>
        </DialogHeader>
        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}
          <Input label="用户名" placeholder="如：ops" value={username}
            onChange={e => setUsername(e.target.value)} error={errors.username} />
          <Input label="显示名（可选）" placeholder="如：运维同学" value={displayName}
            onChange={e => setDisplayName(e.target.value)} />
          <Input label="初始密码（至少 8 位）" type="password" value={password}
            onChange={e => setPassword(e.target.value)} error={errors.password}
            hint="密码以 PBKDF2 哈希存储，创建后不再回显" />
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>创建</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function ResetPasswordDialog({ user, onClose, onSaved }: {
  user: AdminUser
  onClose: () => void
  onSaved: () => void
}) {
  const toast = useToast()
  const [password, setPassword] = useState('')
  const [confirm, setConfirm] = useState('')
  const [error, setError] = useState<string | undefined>()

  const mutation = useMutation({
    mutationFn: () => adminUsersApi.resetPassword(user.id, password),
    onSuccess: () => {
      toast.success(`已重置密码：${user.username}`)
      onSaved()
      onClose()
    },
  })

  const submit = () => {
    if (password.length < 8) {
      setError('新密码长度至少 8 位')
      return
    }
    if (password !== confirm) {
      setError('两次输入的新密码不一致')
      return
    }
    setError(undefined)
    mutation.mutate()
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[460px]">
        <DialogHeader>
          <DialogTitle>重置密码 · {user.username}</DialogTitle>
        </DialogHeader>
        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}
          <Input label="新密码（至少 8 位）" type="password" autoComplete="new-password"
            value={password} onChange={e => setPassword(e.target.value)} />
          <Input label="确认新密码" type="password" autoComplete="new-password"
            value={confirm} onChange={e => setConfirm(e.target.value)} error={error} />
          <div className="text-caption text-slate-400 bg-slate-50 border border-slate-100 rounded-lg px-3 py-2 leading-relaxed">
            重置后该账户已登录的会话立即失效，需用新密码重新登录。
          </div>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>重置密码</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

// ---------------------------------------------------------------------------
// 页面
// ---------------------------------------------------------------------------

export function SettingsPage() {
  const queryClient = useQueryClient()

  const status = useQuery({ queryKey: ['status'], queryFn: adminApi.status })
  const me = useQuery({ queryKey: ['admin-me'], queryFn: adminApi.me })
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
  const currentName = me.data?.displayName || me.data?.username || '管理员'

  return (
    <div className="space-y-4">
      <PageHeader title="系统设置" desc="登录会话、管理员账户、运行状态与配置自动热更新" />

      <div className="grid grid-cols-2 gap-4">
        {/* 登录会话 */}
        <Card title="登录会话" icon={<KeyRound className="w-4 h-4" />}>
          <div className="space-y-3">
            <Row label="状态">
              <span className="inline-flex items-center gap-1.5 text-[#24B47E]">
                <Lock className="w-3.5 h-3.5" />已登录（{currentName}）
              </span>
            </Row>
            <Row label="凭证">管理员账户（admin_users，密码哈希存储，浏览器不保存）</Row>
            <Row label="鉴权范围">
              /admin 与 /api/v1：Authorization 服务令牌优先（脚本/纳管），未传回落登录会话
            </Row>
            <Row label="有效期">空闲超时（feat.yaml server.session.timeout）</Row>
            <div className="pt-1">
              <Button variant="outline" size="sm" loading={logout.isPending} onClick={() => logout.mutate()}>
                <LogOut className="w-3.5 h-3.5" /> 退出登录
              </Button>
            </div>
          </div>
        </Card>

        <ChangePasswordCard />

        {/* 管理员账户 */}
        <div className="col-span-2">
          <AdminUsersCard currentUsername={me.data?.username} />
        </div>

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
        <div className="col-span-2">
          <Card title="数据与存储" icon={<Database className="w-4 h-4" />}>
            <Row label="管理员密码">PBKDF2-HMAC-SHA256（随机盐，不可逆）</Row>
            <Row label="消费者密钥">SHA-256 不可逆存储</Row>
            <Row label="供应商密钥">AES-256-GCM 加密存储</Row>
            <Row label="请求日志">进程内 ring buffer（最近 200 条）</Row>
            <Row label="用量统计">按 api × model × service × keyHash 归集</Row>
            <Row label="费用统计">请求时记录 token 用量，定时任务结合单价区间聚合（规划中）</Row>
          </Card>
        </div>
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
