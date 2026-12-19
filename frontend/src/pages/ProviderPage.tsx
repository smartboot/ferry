import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, Server, Globe, Search } from 'lucide-react'
import { RequestError, errorMessage, providersApi } from '../api'
import type { Provider } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Select } from '../components/ui/Select'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { Pagination } from '../components/ui/Pagination'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, EmptyState, EmptyAction, ErrorState, YamlNotice } from '../components/list'
import { StatusBadge, ProtocolBadge } from '../components/badges'
import { CopyButton } from '../components/CopyButton'
import { formatDateTime } from '../lib/format'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

const PAGE_SIZE = 20

const STATUS_OPTIONS = [
  { value: 'active', label: '启用中' },
  { value: 'disabled', label: '已停用' },
]

export function ProviderPage() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [showCreate, setShowCreate] = useState(false)
  const [editing, setEditing] = useState<Provider | null>(null)
  const [deleting, setDeleting] = useState<Provider | null>(null)
  const [search, setSearch] = useState('')
  const [statusFilter, setStatusFilter] = useState('')
  const [page, setPage] = useState(1)

  const { data, isLoading, error } = useQuery({
    queryKey: ['providers', statusFilter],
    queryFn: () => providersApi.list({ status: statusFilter || undefined }),
  })

  const yamlMode = data?.mode === 'yaml'

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['providers'] })

  const statusMutation = useMutation({
    mutationFn: (p: Provider) => p.status === 'active'
      ? providersApi.disable(p.id as number)
      : providersApi.enable(p.id as number),
    onSuccess: (_r, p) => {
      toast.success(p.status === 'active' ? `已停用供应商：${p.name}` : `已启用供应商：${p.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const deleteMutation = useMutation({
    mutationFn: (p: Provider) => providersApi.remove(p.id as number),
    onSuccess: (_r, p) => {
      toast.success(`供应商已删除：${p.name}`)
      setDeleting(null)
      invalidate()
    },
    onError: e => {
      // 引用冲突等业务错误展示在确认弹窗内，其余走全局通知
      if (e instanceof RequestError && e.status === 409) return
      toast.error(errorMessage(e))
    },
  })

  const items = (data?.items ?? [])
    .filter(p =>
      p.name.toLowerCase().includes(search.toLowerCase()) ||
      p.baseUrl.toLowerCase().includes(search.toLowerCase())
    )
  const pageCount = Math.max(1, Math.ceil(items.length / PAGE_SIZE))
  const currentPage = Math.min(page, pageCount)
  const pageItems = items.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE)

  const setFilter = (value: string) => {
    setStatusFilter(value)
    setPage(1)
  }

  return (
    <div className="space-y-4">
      <PageHeader
        title="供应商"
        desc="管理上游 AI 服务接入（OpenAI / Anthropic / 私有部署）"
        actions={!yamlMode && (
          <Button onClick={() => setShowCreate(true)}>
            <Plus className="w-3.5 h-3.5" /> 新增供应商
          </Button>
        )}
      />

      {yamlMode && <YamlNotice snapshot />}

      <ListCard
        toolbar={
          <>
            <div className="relative max-w-xs">
              <Search className="w-3.5 h-3.5 absolute left-3 top-1/2 -translate-y-1/2 text-slate-400" />
              <Input
                placeholder="搜索名称或地址…"
                value={search}
                onChange={e => { setSearch(e.target.value); setPage(1) }}
                className="pl-9"
              />
            </div>
            <div className="w-[170px]">
              <Select
                placeholder="全部状态"
                value={statusFilter}
                onChange={setFilter}
                options={STATUS_OPTIONS}
              />
            </div>
          </>
        }
      >
        {isLoading ? (
          <TableSkeleton rows={6} cols={7} />
        ) : error ? (
          <ErrorState message={errorMessage(error)} />
        ) : !pageItems.length ? (
          items.length ? (
            <div className="text-center py-10 text-body text-slate-400">当前筛选条件下没有供应商</div>
          ) : (
            <EmptyState
              icon={Server}
              title="暂无供应商"
              hint="添加上游服务后，路由即可分发到该供应商"
              action={!yamlMode && (
                <EmptyAction icon={Plus} label="新增供应商" onClick={() => setShowCreate(true)} />
              )}
            />
          )
        ) : (
          <>
            <Table>
              <THead>
                <TR className="hover:bg-transparent">
                  <TH>名称</TH>
                  <TH>协议</TH>
                  <TH>地址</TH>
                  <TH>密钥</TH>
                  <TH className="text-right">超时</TH>
                  <TH>状态</TH>
                  <TH>创建时间</TH>
                  <TH className="text-right">操作</TH>
                </TR>
              </THead>
              <TBody>
                {pageItems.map(p => (
                  <TR key={p.id != null ? p.id : p.name}>
                    <TD>
                      <div className="font-medium text-slate-800">
                        {p.name}
                        {p.vendor && (
                          <span className="ml-1.5 align-middle text-caption font-normal text-[#a78bfa] bg-[#F5F3FF] border border-[#EDE9FE] rounded-full px-1.5 py-0.5">
                            {p.vendor}
                          </span>
                        )}
                      </div>
                      {p.description && <div className="text-caption text-slate-400 mt-0.5">{p.description}</div>}
                    </TD>
                    <TD><ProtocolBadge protocol={p.protocol} /></TD>
                    <TD>
                      <span className="text-slate-600 font-mono text-caption flex items-center gap-0.5">
                        <Globe className="w-3 h-3 text-slate-300" />
                        {p.baseUrl.replace(/^https?:\/\//, '')}
                        <CopyButton text={p.baseUrl} title="复制完整地址" />
                      </span>
                    </TD>
                    <TD className="font-mono text-caption text-slate-500">
                      {p.apiKey || <span className="text-slate-300">未配置</span>}
                    </TD>
                    <TD className="text-right text-slate-500">{(p.timeoutMs / 1000).toFixed(0)}s</TD>
                    <TD><StatusBadge status={p.status} /></TD>
                    <TD className="text-slate-400 text-body tabular-nums">{formatDateTime(p.createdAt)}</TD>
                    <TD>
                      <div className="flex justify-end gap-1">
                        {!yamlMode && p.id != null && (
                          <>
                            <Button size="sm" variant="ghost" disabled={statusMutation.isPending}
                              onClick={() => statusMutation.mutate(p)}>
                              {p.status === 'active' ? '停用' : '启用'}
                            </Button>
                            <Button size="sm" variant="ghost" onClick={() => setEditing(p)}>编辑</Button>
                            <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                              onClick={() => setDeleting(p)}>删除</Button>
                          </>
                        )}
                      </div>
                    </TD>
                  </TR>
                ))}
              </TBody>
            </Table>
            <Pagination page={currentPage} pageCount={pageCount} total={items.length} onChange={setPage} />
          </>
        )}
      </ListCard>

      {/* 创建/编辑弹窗 */}
      {showCreate && <ProviderDialog onClose={() => setShowCreate(false)} />}
      {editing && <ProviderDialog provider={editing} onClose={() => setEditing(null)} />}

      {/* 删除确认 */}
      <AlertDialog open={deleting != null} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认删除供应商</AlertDialogTitle>
            <AlertDialogDescription asChild>
              <div>
                确定要删除 <b className="text-slate-700">{deleting?.name}</b> 吗？
                <span className="block mt-1 text-slate-400">如果该供应商被路由引用，删除会被拒绝。</span>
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
              {deleteMutation.isPending ? '删除中…' : '删除'}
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
// 创建 / 编辑供应商
// ---------------------------------------------------------------------------

interface FormData {
  name: string
  protocol: string
  baseUrl: string
  apiKey: string
  timeoutSeconds: string
  maxConcurrency: string
  description: string
  vendor: string
}

function ProviderDialog({ provider, onClose }: { provider?: Provider; onClose: () => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const isEdit = provider != null
  const [form, setForm] = useState<FormData>({
    name: provider?.name ?? '',
    protocol: provider?.protocol ?? 'openai',
    baseUrl: provider?.baseUrl ?? '',
    apiKey: '',
    timeoutSeconds: String((provider?.timeoutMs ?? 120000) / 1000),
    maxConcurrency: String(provider?.maxConcurrency ?? 500),
    description: provider?.description ?? '',
    vendor: provider?.vendor ?? '',
  })
  const [errors, setErrors] = useState<Partial<Record<keyof FormData, string>>>({})

  const mutation = useMutation({
    mutationFn: async () => {
      const body = {
        name: form.name.trim(),
        protocol: form.protocol,
        baseUrl: form.baseUrl.trim(),
        apiKey: form.apiKey.trim() || null,
        timeoutMs: Number(form.timeoutSeconds) * 1000,
        maxConcurrency: Number(form.maxConcurrency),
        description: form.description.trim() || null,
        vendor: form.vendor.trim() || null,
      }
      if (isEdit && provider?.id != null) {
        return providersApi.update(provider.id, body)
      }
      return providersApi.create(body)
    },
    onSuccess: () => {
      toast.success(isEdit ? `供应商已更新：${form.name.trim()}` : `供应商创建成功：${form.name.trim()}`)
      queryClient.invalidateQueries({ queryKey: ['providers'] })
      onClose()
    },
  })

  const set = (key: keyof FormData, value: string) => {
    setForm(f => ({ ...f, [key]: value }))
    setErrors(e => ({ ...e, [key]: undefined }))
  }

  const submit = () => {
    const errs: Partial<Record<keyof FormData, string>> = {}
    if (!form.name.trim()) errs.name = '供应商名称不能为空'
    if (!form.baseUrl.trim()) errs.baseUrl = '上游地址不能为空'
    else if (!/^https?:\/\//.test(form.baseUrl.trim())) errs.baseUrl = '必须以 http:// 或 https:// 开头'
    if (form.timeoutSeconds && (isNaN(Number(form.timeoutSeconds)) || Number(form.timeoutSeconds) <= 0)) {
      errs.timeoutSeconds = '必须是正数'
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
          <DialogTitle>{isEdit ? '编辑供应商' : '新增供应商'}</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}

          <Input label="供应商名称" placeholder="如：openai-official" value={form.name}
            onChange={e => set('name', e.target.value)} error={errors.name} />

          <Select label="模型协议" value={form.protocol} onChange={v => set('protocol', v)}
            options={[
              { value: 'openai', label: 'OpenAI/v1 兼容（大多数供应商）' },
              { value: 'anthropic', label: 'Anthropic 原生协议' },
            ]} />

          <Input label="服务接入点（BaseURL）" placeholder="https://api.openai.com/v1" value={form.baseUrl}
            onChange={e => set('baseUrl', e.target.value)} error={errors.baseUrl}
            hint="OpenAI 协议写到 /v1；Anthropic 写到根地址" />

          <Input label={isEdit ? 'API Key（留空不修改）' : 'API Key'} type="password"
            placeholder={isEdit ? 'sk-****（保留原值）' : 'sk-xxx…'} value={form.apiKey}
            onChange={e => set('apiKey', e.target.value)} hint="加密存储，永不回显" />

          <Input label="品牌归属（可选）" placeholder="如：aliyun / deepseek / 自建" value={form.vendor}
            onChange={e => set('vendor', e.target.value)}
            hint="仅用于按供应商统计消耗与成本，不影响路由与鉴权" />

          <div className="grid grid-cols-2 gap-3">
            <Input label="超时（秒）" type="number" value={form.timeoutSeconds}
              onChange={e => set('timeoutSeconds', e.target.value)} error={errors.timeoutSeconds} />
            <Input label="最大并发" type="number" value={form.maxConcurrency}
              onChange={e => set('maxConcurrency', e.target.value)} />
          </div>

          <Input label="描述" placeholder="这个供应商用于什么业务？" value={form.description}
            onChange={e => set('description', e.target.value)} />

          <div className="text-caption text-slate-400 bg-slate-50 border border-slate-100 rounded-lg px-3 py-2 leading-relaxed">
            本供应商提供的大模型能力由第三方服务提供，并非由 Ferry 直接提供。使用前请自行评估该服务的适用性与可靠性，
            并确保使用行为符合相关法律法规与服务协议。
          </div>
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>
            {isEdit ? '保存修改' : '创建供应商'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
