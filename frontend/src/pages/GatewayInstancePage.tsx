import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, RefreshCw, RotateCw, Globe, ArrowRight } from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, gatewayInstancesApi, adminApi } from '../api'
import type { GatewayInstance, RemoteGatewayStatus, AdminStatus } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Badge } from '../components/ui/Badge'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, ErrorState, YamlNotice } from '../components/list'
import { StatusBadge } from '../components/badges'
import { CopyButton } from '../components/CopyButton'
import { formatDateTime } from '../lib/format'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

/** 在线状态徽章：在线 / 离线 / 未探测（禁用纳管的实例保留最后一次探测结果展示） */
function OnlineBadge({ g }: { g: GatewayInstance }) {
  if (g.lastProbeAt == null) return <Badge variant="secondary">未探测</Badge>
  return g.online
    ? <Badge variant="success">在线</Badge>
    : <Badge variant="destructive">离线</Badge>
}

/** uptime 秒数 → 人读格式（90 天内逐级降档） */
function formatUptime(seconds?: number): string {
  if (seconds == null) return '—'
  if (seconds < 60) return `${seconds}s`
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m`
  if (seconds < 86_400) return `${Math.floor(seconds / 3600)}h ${Math.floor((seconds % 3600) / 60)}m`
  return `${Math.floor(seconds / 86_400)}d ${Math.floor((seconds % 86_400) / 3600)}h`
}

/** 运行状态摘要（/admin/status 快照）：离线/未探测时折叠为一行说明。
 *  结构化入参而非完整 GatewayInstance——本网关行用本地 status 查询合成同构对象 */
function RemoteStatus({ g }: { g: { online: boolean; remote?: RemoteGatewayStatus | null; lastProbeError?: string | null } }) {
  if (!g.online) {
    return (
      <span className="text-[11px] text-slate-400" title={g.lastProbeError ?? undefined}>
        {g.lastProbeError ? '探测失败' : '无快照'}
      </span>
    )
  }
  const r: RemoteGatewayStatus | null = g.remote ?? null
  if (!r) return <span className="text-[11px] text-slate-400">无快照</span>
  return (
    <div className="text-[11px] text-slate-500 leading-relaxed">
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
  const [probingId, setProbingId] = useState<number | null>(null)
  const [search, setSearch] = useState('')

  // queryClient 全局 15s 自动轮询：后台探活 30s 一轮，页面天然跟进最新落库结果
  const { data, isLoading, error } = useQuery({
    queryKey: ['gateway-instances'],
    queryFn: () => gatewayInstancesApi.list(),
  })

  // 本网关行的运行状态：直接读本进程 /admin/status（不经 relay，本机永远可见）
  const { data: localStatus } = useQuery<AdminStatus>({
    queryKey: ['admin-status'],
    queryFn: () => adminApi.status(),
  })

  const yamlMode = isYamlModeError(error)
  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['gateway-instances'] })

  const statusMutation = useMutation({
    mutationFn: (g: GatewayInstance) => g.status === 'active'
      ? gatewayInstancesApi.disable(g.id)
      : gatewayInstancesApi.enable(g.id),
    onSuccess: (_r, g) => {
      toast.success(g.status === 'active' ? `已暂停纳管：${g.name}` : `已恢复纳管：${g.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const probeMutation = useMutation({
    mutationFn: (g: GatewayInstance) => gatewayInstancesApi.probe(g.id),
    onSuccess: (r, g) => {
      if (r.online) {
        toast.success(`${g.name} 在线（运行 ${formatUptime(r.remote?.uptimeSeconds)}）`)
      } else {
        toast.error(`${g.name} 离线：${r.lastProbeError ?? '未知原因'}`)
      }
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const reloadMutation = useMutation({
    mutationFn: (g: GatewayInstance) => gatewayInstancesApi.reload(g.id),
    onSuccess: (r, g) => {
      const msg = r.reload?.message ?? '远端已重新加载配置'
      if (r.reload?.success === false) toast.error(`${g.name} 远程 reload：${msg}`)
      else toast.success(`${g.name} 远程 reload 成功：${msg}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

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

  const onProbe = (g: GatewayInstance) => {
    setProbingId(g.id)
    probeMutation.mutate(g, { onSettled: () => setProbingId(null) })
  }

  return (
    <div className="space-y-4">
      <PageHeader
        title="网关实例"
        desc="各网关的管理入口：本网关 + 被纳管实例。进入后可维护该网关的模型 API、供应商与消费者"
        actions={!yamlMode && (
          <Button onClick={() => setShowCreate(true)}>
            <Plus className="w-3.5 h-3.5" /> 纳管网关实例
          </Button>
        )}
      />

      {yamlMode && <YamlNotice snapshot />}

      <ListCard
        toolbar={
          <div className="max-w-xs">
            <Input
              placeholder="搜索名称 / 地址 / 环境…"
              value={search}
              onChange={e => setSearch(e.target.value)}
            />
          </div>
        }
      >
        {isLoading ? (
          <TableSkeleton rows={6} cols={7} />
        ) : error ? (
          !yamlMode && <ErrorState message={errorMessage(error)} />
        ) : (
          <Table>
            <THead>
              <TR className="hover:bg-transparent">
                <TH>实例</TH>
                <TH>地址</TH>
                <TH>纳管状态</TH>
                <TH>连通性</TH>
                <TH>运行状态</TH>
                <TH>最近探测</TH>
                <TH className="text-right">操作</TH>
              </TR>
            </THead>
            <TBody>
              {/* 本网关：置顶固定行——管理台所在实例，无需登记、永远在线 */}
              <TR key="self" className="bg-[#F8FAFF]">
                <TD>
                  <div className="font-medium text-slate-800">
                    本网关
                    <span className="ml-1.5 align-middle text-[10px] font-normal text-[#3478F6] bg-[#EFF6FF] border border-[#DBEAFE] rounded-full px-1.5 py-0.5">
                      本机
                    </span>
                  </div>
                  <div className="text-[10px] text-slate-400 mt-0.5">管理台所在实例，无需纳管登记</div>
                </TD>
                <TD>
                  <span className="text-slate-600 font-mono text-[10px] flex items-center gap-0.5">
                    <Globe className="w-3 h-3 text-slate-300" />
                    {typeof window !== 'undefined' ? window.location.host : 'localhost'}
                  </span>
                </TD>
                <TD><span className="text-[11px] text-slate-400">—</span></TD>
                <TD><Badge variant="success">运行中</Badge></TD>
                <TD><RemoteStatus g={{ online: true, remote: localStatus ?? null, lastProbeError: null }} /></TD>
                <TD><span className="text-[11px] text-slate-400">—</span></TD>
                <TD>
                  <div className="flex justify-end">
                    <Button size="sm" variant="outline" onClick={() => navigate('/gw/self')}>
                      <ArrowRight className="w-3 h-3" /> 进入管理
                    </Button>
                  </div>
                </TD>
              </TR>

              {items.length === 0 ? (
                <TR>
                  <TD colSpan={7}>
                    <div className="text-center py-8 text-[12px] text-slate-400">
                      暂无被纳管的网关实例——登记其他 Ferry 实例后，可在此进入它的管理界面
                    </div>
                  </TD>
                </TR>
              ) : items.map(g => (
                <TR key={g.id}>
                  <TD>
                    <div className="font-medium text-slate-800">
                      {g.name}
                      {g.environment && (
                        <span className="ml-1.5 align-middle text-[10px] font-normal text-[#7c3aed] bg-[#F5F3FF] border border-[#EDE9FE] rounded-full px-1.5 py-0.5">
                          {g.environment}
                        </span>
                      )}
                    </div>
                    {g.description && <div className="text-[10px] text-slate-400 mt-0.5">{g.description}</div>}
                  </TD>
                  <TD>
                    <span className="text-slate-600 font-mono text-[10px] flex items-center gap-0.5">
                      <Globe className="w-3 h-3 text-slate-300" />
                      {g.baseUrl.replace(/^https?:\/\//, '')}
                      <CopyButton text={g.baseUrl} title="复制完整地址" />
                    </span>
                  </TD>
                  <TD><StatusBadge status={g.status} /></TD>
                  <TD>
                    <div className="flex flex-col gap-0.5">
                      <OnlineBadge g={g} />
                      {!g.online && g.lastProbeError && (
                        <div className="text-[10px] text-red-400 max-w-[260px] truncate" title={g.lastProbeError}>
                          {g.lastProbeError}
                        </div>
                      )}
                    </div>
                  </TD>
                  <TD><RemoteStatus g={g} /></TD>
                  <TD className="text-slate-400 text-[11px] tabular-nums">{formatDateTime(g.lastProbeAt)}</TD>
                  <TD>
                    <div className="flex justify-end gap-1">
                      <Button size="sm" variant="outline" title={g.online ? '进入该网关的管理界面' : '实例离线，探测恢复在线后可进入'}
                        disabled={!g.online || g.status !== 'active'}
                        onClick={() => navigate(`/gw/${g.id}`)}>
                        <ArrowRight className="w-3 h-3" /> 进入管理
                      </Button>
                      <Button size="sm" variant="ghost" title="立即探测一次（同步等待结果）"
                        loading={probeMutation.isPending && probingId === g.id}
                        disabled={reloadMutation.isPending}
                        onClick={() => onProbe(g)}>
                        <RefreshCw className="w-3 h-3" /> 探测
                      </Button>
                      <Button size="sm" variant="ghost" title="远程触发该网关配置热更新"
                        disabled={probeMutation.isPending}
                        loading={reloadMutation.isPending && reloadMutation.variables?.id === g.id}
                        onClick={() => reloadMutation.mutate(g)}>
                        <RotateCw className="w-3 h-3" /> 远程 reload
                      </Button>
                      <Button size="sm" variant="ghost" disabled={statusMutation.isPending}
                        onClick={() => statusMutation.mutate(g)}>
                        {g.status === 'active' ? '暂停纳管' : '恢复纳管'}
                      </Button>
                      <Button size="sm" variant="ghost" onClick={() => setEditing(g)}>编辑</Button>
                      <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                        onClick={() => setDeleting(g)}>解除纳管</Button>
                    </div>
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </ListCard>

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
            <div className="text-[11px] text-red-600 px-6 pb-3">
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
            <div className="text-[11px] text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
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

          <div className="text-[10px] text-slate-400 bg-slate-50 border border-slate-100 rounded-lg px-3 py-2 leading-relaxed">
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
