import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, Globe, ArrowRight, Pencil, Trash2, Search } from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, gatewayInstancesApi, adminApi } from '../api'
import type { GatewayInstance, RemoteGatewayStatus, AdminStatus } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, ErrorState, YamlNotice } from '../components/list'
import { CopyButton } from '../components/CopyButton'
import { formatDateTime } from '../lib/format'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

/** uptime 秒数 → 人读格式（90 天内逐级降档） */
function formatUptime(seconds?: number): string {
  if (seconds == null) return '—'
  if (seconds < 60) return `${seconds}s`
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m`
  if (seconds < 86_400) return `${Math.floor(seconds / 3600)}h ${Math.floor((seconds % 3600) / 60)}m`
  return `${Math.floor(seconds / 86_400)}d ${Math.floor((seconds % 86_400) / 3600)}h`
}

/** 运行状态摘要（/admin/status 快照）：在线时一行摘要；离线时原因说明 */
function StatusSummary({ online, remote, error }: {
  online: boolean
  remote?: RemoteGatewayStatus | null
  error?: string | null
}) {
  if (!online) {
    return (
      <div className="text-body text-red-400 truncate" title={error ?? undefined}>
        {error ? `离线 · ${error}` : '离线'}
      </div>
    )
  }
  const r = remote ?? null
  if (!r) return <div className="text-body text-slate-400">在线</div>
  return (
    <div className="text-body text-slate-500 leading-relaxed">
      <span title={`ready=${r.ready}（连接池就绪与否）`} className={r.ready ? 'text-[#24B47E]' : 'text-[#F5A623]'}>
        {r.ready ? '就绪' : '未就绪'}
      </span>
      <span className="mx-1.5 text-slate-200">|</span>
      运行 {formatUptime(r.uptimeSeconds)}
      <span className="mx-1.5 text-slate-200">|</span>
      {r.services} 服务 · {r.modelApis} 入口
      <span className="mx-1.5 text-slate-200">|</span>
      在途 {r.inFlight}
    </div>
  )
}

export function GatewayInstancePage() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const navigate = useNavigate()
  const [showCreate, setShowCreate] = useState(false)
  const [editing, setEditing] = useState<GatewayInstance | null>(null)
  const [deleting, setDeleting] = useState<GatewayInstance | null>(null)
  const [search, setSearch] = useState('')

  const { data, isLoading, error } = useQuery({
    queryKey: ['gateway-instances'],
    queryFn: () => gatewayInstancesApi.list(),
  })

  // 本网关卡片的状态：读本进程 /admin/status（本机永远可见，不随网关作用域变化）
  const { data: localStatus } = useQuery<AdminStatus>({
    queryKey: ['admin-status'],
    queryFn: () => adminApi.status(),
  })

  const yamlMode = isYamlModeError(error)
  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['gateway-instances'] })

  const deleteMutation = useMutation({
    mutationFn: (g: GatewayInstance) => gatewayInstancesApi.remove(g.id),
    onSuccess: (_r, g) => {
      toast.success(`已解除纳管：${g.name}`)
      setDeleting(null)
      invalidate()
    },
    onError: e => {
      if (e instanceof RequestError && e.status === 409) return
      toast.error(errorMessage(e))
    },
  })

  const items = (data?.items ?? []).filter(g =>
    g.name.toLowerCase().includes(search.toLowerCase()) ||
    g.baseUrl.toLowerCase().includes(search.toLowerCase()) ||
    (g.environment ?? '').toLowerCase().includes(search.toLowerCase())
  )

  return (
    <div className="space-y-4">
      <PageHeader
        title="网关实例"
        desc="点击卡片进入对应网关的管理界面，维护它的模型 API、供应商与消费者"
        actions={!yamlMode && (
          <Button onClick={() => setShowCreate(true)}>
            <Plus className="w-3.5 h-3.5" /> 纳管网关实例
          </Button>
        )}
      />

      {yamlMode && <YamlNotice snapshot />}

      {error && !yamlMode ? (
        <ListCard><ErrorState message={errorMessage(error)} /></ListCard>
      ) : isLoading ? (
        <div className="grid grid-cols-1 xl:grid-cols-2 2xl:grid-cols-3 gap-4">
          {[0, 1, 2].map(i => (
            <div key={i} className="h-[150px] rounded-xl border border-[#E8EDF5] bg-white animate-pulse" />
          ))}
        </div>
      ) : (
        <ListCard
          toolbar={
            <div className="relative max-w-xs">
              <Search className="w-3.5 h-3.5 absolute left-3 top-1/2 -translate-y-1/2 text-slate-400" />
              <Input
                placeholder="搜索名称 / 地址 / 环境…"
                value={search}
                onChange={e => setSearch(e.target.value)}
                className="pl-9"
              />
            </div>
          }
        >
          <div className="grid grid-cols-1 xl:grid-cols-2 2xl:grid-cols-3 gap-4">
            {/* ---- 本网关：管理台所在实例，无需登记，常驻入口 ---- */}
            <button
              onClick={() => navigate('/gw/self')}
              className="text-left rounded-xl border border-[#DBEAFE] bg-gradient-to-b from-[#F5F9FF] to-white p-4 hover:border-[#93C5FD] hover:shadow-sm transition-all group"
              title="进入本网关的管理界面"
            >
              <div className="flex items-center gap-2">
                <span className="w-2 h-2 rounded-full bg-[#24B47E] shrink-0" />
                <span className="font-medium text-title text-slate-800 group-hover:text-[#4F46E5] transition-colors">本网关</span>
                <span className="text-caption text-[#4F46E5] bg-white border border-[#DBEAFE] rounded-full px-1.5 py-0.5">本机</span>
                <ArrowRight className="w-4 h-4 ml-auto text-slate-300 group-hover:text-[#4F46E5] group-hover:translate-x-0.5 transition-all" />
              </div>
              <div className="mt-1.5 text-caption text-slate-400">管理台所在实例，无需纳管登记</div>
              <div className="mt-3 flex items-center gap-1.5 text-body text-slate-500 font-mono">
                <Globe className="w-3 h-3 text-slate-300" />
                {typeof window !== 'undefined' ? window.location.host : 'localhost'}
              </div>
              <div className="mt-2.5">
                <StatusSummary online remote={localStatus ?? null} />
              </div>
            </button>

            {/* ---- 被纳管实例卡片 ---- */}
            {items.map(g => {
              const enterable = g.online
              return (
                <div
                  key={g.id}
                  onClick={() => enterable && navigate(`/gw/${g.id}`)}
                  className={`relative rounded-xl border p-4 transition-all group ${
                    enterable
                      ? 'border-[#E8EDF5] bg-white hover:border-[#93C5FD] hover:shadow-sm cursor-pointer'
                      : 'border-[#E8EDF5] bg-[#FAFBFC] opacity-70'
                  }`}
                  title={enterable ? '进入该网关的管理界面' : '实例离线，恢复在线后可进入'}
                >
                  {/* 悬停出现的行内操作（阻止冒泡，不触发进入） */}
                  <div className="absolute top-3 right-3 flex gap-1 opacity-0 group-hover:opacity-100 transition-opacity">
                    <button
                      onClick={e => { e.stopPropagation(); setEditing(g) }}
                      className="w-6 h-6 flex items-center justify-center rounded-md text-slate-400 hover:text-[#4F46E5] hover:bg-[#EFF6FF] transition-colors"
                      title="编辑登记信息"
                    >
                      <Pencil className="w-3 h-3" />
                    </button>
                    <button
                      onClick={e => { e.stopPropagation(); setDeleting(g) }}
                      className="w-6 h-6 flex items-center justify-center rounded-md text-slate-400 hover:text-red-500 hover:bg-red-50 transition-colors"
                      title="解除纳管（只删登记，不影响该网关运行）"
                    >
                      <Trash2 className="w-3 h-3" />
                    </button>
                  </div>

                  <div className="flex items-center gap-2 pr-14">
                    <span className={`w-2 h-2 rounded-full shrink-0 ${g.online ? 'bg-[#24B47E]' : 'bg-[#EF4444]'}`} />
                    <span className={`font-medium text-title truncate transition-colors ${
                      enterable ? 'text-slate-800 group-hover:text-[#4F46E5]' : 'text-slate-500'
                    }`}>
                      {g.name}
                    </span>
                    {g.environment && (
                      <span className="text-caption text-[#7c3aed] bg-[#F5F3FF] border border-[#EDE9FE] rounded-full px-1.5 py-0.5 shrink-0">
                        {g.environment}
                      </span>
                    )}
                    {enterable && (
                      <ArrowRight className="w-4 h-4 ml-auto text-slate-300 group-hover:text-[#4F46E5] group-hover:translate-x-0.5 transition-all shrink-0" />
                    )}
                  </div>
                  {g.description && <div className="mt-1.5 text-caption text-slate-400 truncate pr-12">{g.description}</div>}

                  <div className="mt-3 flex items-center gap-1.5 text-body text-slate-500 font-mono min-w-0">
                    <Globe className="w-3 h-3 text-slate-300 shrink-0" />
                    <span className="truncate">{g.baseUrl.replace(/^https?:\/\//, '')}</span>
                    <CopyButton text={g.baseUrl} title="复制完整地址" />
                  </div>

                  <div className="mt-2.5">
                    <StatusSummary online={g.online} remote={g.remote} error={g.lastProbeError} />
                  </div>
                  <div className="mt-1.5 text-caption text-slate-400">
                    {g.lastProbeAt ? `最近探测 ${formatDateTime(g.lastProbeAt)}` : '尚未探测'}
                  </div>
                </div>
              )
            })}

            {items.length === 0 && !yamlMode && (
              <div className="rounded-xl border border-dashed border-[#E8EDF5] p-8 text-center">
                <div className="text-body text-slate-400">暂无被纳管的网关实例</div>
                <div className="text-body text-slate-300 mt-1">登记其他 Ferry 实例的地址与管理密钥后，即可在此进入它的管理界面</div>
                <div className="mt-4">
                  <Button size="sm" onClick={() => setShowCreate(true)}>
                    <Plus className="w-3 h-3" /> 纳管网关实例
                  </Button>
                </div>
              </div>
            )}
          </div>
        </ListCard>
      )}

      {/* 创建/编辑弹窗 */}
      {showCreate && <InstanceDialog onClose={() => setShowCreate(false)} />}
      {editing && <InstanceDialog instance={editing} onClose={() => setEditing(null)} />}

      {/* 解除纳管确认 */}
      <AlertDialog open={deleting != null} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认解除纳管</AlertDialogTitle>
            <AlertDialogDescription asChild>
              <div>
                确定要解除对 <b className="text-slate-700">{deleting?.name}</b> 的纳管吗？
                <span className="block mt-1 text-slate-400">只删除本管理台的登记记录，不影响该网关自身的运行。</span>
              </div>
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel disabled={deleteMutation.isPending}>取消</AlertDialogCancel>
            <AlertDialogAction
              variant="destructive"
              disabled={deleteMutation.isPending}
              onClick={e => { e.preventDefault(); if (deleting) deleteMutation.mutate(deleting) }}
            >
              {deleteMutation.isPending ? '删除中…' : '解除纳管'}
            </AlertDialogAction>
          </AlertDialogFooter>
          {deleteMutation.error instanceof RequestError && (
            <div className="text-body text-red-600 px-6 pb-3">
              {deleteMutation.error.serverMessage}
            </div>
          )}
        </AlertDialogContent>
      </AlertDialog>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 纳管登记 / 编辑
// ---------------------------------------------------------------------------

interface FormData {
  name: string
  baseUrl: string
  adminKey: string
  environment: string
  description: string
}

function InstanceDialog({ instance, onClose }: { instance?: GatewayInstance; onClose: () => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const isEdit = instance != null
  const [form, setForm] = useState<FormData>({
    name: instance?.name ?? '',
    baseUrl: instance?.baseUrl ?? '',
    adminKey: '',
    environment: instance?.environment ?? '',
    description: instance?.description ?? '',
  })
  const [errors, setErrors] = useState<Partial<Record<keyof FormData, string>>>({})

  const mutation = useMutation({
    mutationFn: async () => {
      const body = {
        name: form.name.trim(),
        baseUrl: form.baseUrl.trim(),
        adminKey: form.adminKey.trim() || null,
        environment: form.environment.trim() || null,
        description: form.description.trim() || null,
      }
      if (isEdit && instance?.id != null) {
        return gatewayInstancesApi.update(instance.id, body)
      }
      return gatewayInstancesApi.create(body)
    },
    onSuccess: () => {
      toast.success(isEdit ? `登记已更新：${form.name.trim()}` : `纳管成功：${form.name.trim()}`)
      queryClient.invalidateQueries({ queryKey: ['gateway-instances'] })
      onClose()
    },
  })

  const set = (key: keyof FormData, value: string) => {
    setForm(f => ({ ...f, [key]: value }))
    setErrors(e => ({ ...e, [key]: undefined }))
  }

  const submit = () => {
    const errs: Partial<Record<keyof FormData, string>> = {}
    if (!form.name.trim()) errs.name = '实例名称不能为空'
    if (!form.baseUrl.trim()) errs.baseUrl = '实例地址不能为空'
    else if (!/^https?:\/\//.test(form.baseUrl.trim())) errs.baseUrl = '必须以 http:// 或 https:// 开头'
    if (!isEdit && !form.adminKey.trim()) {
      errs.adminKey = '管理密钥不能为空（需为该网关 admin.api-keys 之一）'
    }
    setErrors(errs)
    if (Object.keys(errs).length > 0) return
    mutation.mutate()
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[540px]">
        <DialogHeader>
          <DialogTitle>{isEdit ? '编辑网关实例' : '纳管网关实例'}</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}

          <Input label="实例名称" placeholder="如：prod-gateway-1" value={form.name}
            onChange={e => set('name', e.target.value)} error={errors.name} />

          <Input label="实例地址（BaseURL）" placeholder="http://10.0.0.8:8080" value={form.baseUrl}
            onChange={e => set('baseUrl', e.target.value)} error={errors.baseUrl}
            hint="该网关的监听地址（协议头必填）；管理台通过它的 /admin/* OpenAPI 探活与热更新" />

          <Input label={isEdit ? '管理密钥（留空不修改）' : '管理密钥'} type="password"
            placeholder={isEdit ? 'sk-****（保留原值）' : '该网关 admin.api-keys 之一'} value={form.adminKey}
            onChange={e => set('adminKey', e.target.value)} error={errors.adminKey}
            hint="加密存储，永不回显；密钥不正确时远端 fail-closed 返回 404（表现为实例离线）" />

          <Input label="环境（可选）" placeholder="如：prod / test / dev" value={form.environment}
            onChange={e => set('environment', e.target.value)}
            hint="纯管理标签，便于分组与识别，不参与任何路由行为" />

          <Input label="描述（可选）" placeholder="这个实例跑在哪个机房、服务哪个业务？" value={form.description}
            onChange={e => set('description', e.target.value)} />

          <div className="text-caption text-slate-400 bg-slate-50 border border-slate-100 rounded-lg px-3 py-2 leading-relaxed">
            纳管只是管理台单方面登记——被纳管的网关无感知、无需任何上报配置。登记后后台每 30 秒
            调用一次它的 /admin/status 探活，状态异常只影响展示，不影响该网关运行。
          </div>
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>
            {isEdit ? '保存修改' : '纳管'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
