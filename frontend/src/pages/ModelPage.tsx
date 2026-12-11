import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, Cpu } from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, modelsApi, providersApi } from '../api'
import type { Provider, Model } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Select } from '../components/ui/Select'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { Pagination } from '../components/ui/Pagination'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, EmptyState, EmptyAction, ErrorState, YamlNotice } from '../components/list'
import { StatusBadge } from '../components/badges'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

const PAGE_SIZE = 20

export function ModelPage() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [showCreate, setShowCreate] = useState(false)
  const [editing, setEditing] = useState<Model | null>(null)
  const [deleting, setDeleting] = useState<Model | null>(null)
  const [search, setSearch] = useState('')
  const [providerFilter, setProviderFilter] = useState('')
  const [statusFilter, setStatusFilter] = useState('')
  const [page, setPage] = useState(1)

  const { data: modelsData, isLoading, error } = useQuery({
    queryKey: ['models', providerFilter, statusFilter],
    queryFn: () => modelsApi.list({
      providerId: providerFilter ? Number(providerFilter) : undefined,
      status: statusFilter || undefined,
    }),
  })

  const { data: providersData } = useQuery({
    queryKey: ['providers'],
    queryFn: () => providersApi.list(),
  })

  const yamlMode = isYamlModeError(error)

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['models'] })

  const statusMutation = useMutation({
    mutationFn: (m: Model) => modelsApi.update(m.id, { status: m.status === 'active' ? 'disabled' : 'active' }),
    onSuccess: (_r, m) => {
      toast.success(m.status === 'active' ? `模型已停用：${m.name}` : `模型已启用：${m.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const deleteMutation = useMutation({
    mutationFn: (m: Model) => modelsApi.remove(m.id),
    onSuccess: (_r, m) => {
      toast.success(`模型已删除：${m.name}`)
      setDeleting(null)
      invalidate()
    },
    onError: e => {
      if (e instanceof RequestError && e.status === 409) return
      toast.error(errorMessage(e))
    },
  })

  const providers = (providersData?.items ?? []).filter(p => p.id != null)
  const items = (modelsData?.items ?? []).filter(m => {
    const q = search.toLowerCase()
    return !q || m.name.toLowerCase().includes(q) || (m.displayName ?? '').toLowerCase().includes(q)
  })
  const pageCount = Math.max(1, Math.ceil(items.length / PAGE_SIZE))
  const currentPage = Math.min(page, pageCount)
  const pageItems = items.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE)

  const setFilter = (setter: (v: string) => void) => (value: string) => {
    setter(value)
    setPage(1)
  }

  return (
    <div className="space-y-4">
      <PageHeader
        title="模型管理"
        desc="管理各供应商提供的模型能力清单"
        actions={!yamlMode && (
          <Button onClick={() => setShowCreate(true)}>
            <Plus className="w-3.5 h-3.5" /> 新增模型
          </Button>
        )}
      />

      {yamlMode && <YamlNotice />}

      <ListCard
        toolbar={
          <>
            <div className="max-w-xs">
              <Input
                placeholder="搜索模型名…"
                value={search}
                onChange={e => { setSearch(e.target.value); setPage(1) }}
              />
            </div>
            <div className="w-[180px]">
              <Select
                placeholder="全部供应商"
                value={providerFilter}
                onChange={setFilter(setProviderFilter)}
                options={providers.map(p => ({ value: String(p.id), label: p.name }))}
              />
            </div>
            <div className="w-[120px]">
              <Select
                placeholder="全部状态"
                value={statusFilter}
                onChange={setFilter(setStatusFilter)}
                options={[
                  { value: 'active', label: '启用中' },
                  { value: 'disabled', label: '已停用' },
                ]}
              />
            </div>
          </>
        }
      >
        {isLoading ? (
          <TableSkeleton rows={6} cols={7} />
        ) : error && !yamlMode ? (
          <ErrorState message={errorMessage(error)} />
        ) : yamlMode ? (
          <div className="text-center py-10 text-[12px] text-slate-400">模型管理需要数据库模式</div>
        ) : !pageItems.length ? (
          items.length ? (
            <div className="text-center py-10 text-[12px] text-slate-400">当前筛选条件下没有模型</div>
          ) : (
            <EmptyState
              icon={Cpu}
              title="暂无模型"
              hint="添加模型后，入口路由可以引用它们"
              action={<EmptyAction icon={Plus} label="新增模型" onClick={() => setShowCreate(true)} />}
            />
          )
        ) : (
          <>
            <Table>
              <THead>
                <TR className="hover:bg-transparent">
                  <TH>模型名</TH>
                  <TH>显示名</TH>
                  <TH>供应商</TH>
                  <TH>类型</TH>
                  <TH className="text-right">上下文</TH>
                  <TH>状态</TH>
                  <TH className="text-right">操作</TH>
                </TR>
              </THead>
              <TBody>
                {pageItems.map(m => (
                  <TR key={m.id}>
                    <TD className="font-medium text-slate-800 font-mono text-[11px]">{m.name}</TD>
                    <TD className="text-slate-600">{m.displayName || m.name}</TD>
                    <TD>
                      <span className="text-[#3b82f6] bg-[#EFF6FF] border border-[#DBEAFE] rounded-full px-2 py-0.5 text-[10px] font-medium">
                        {m.providerName ?? m.providerId}
                      </span>
                    </TD>
                    <TD className="text-slate-500">{m.modelType ?? 'chat'}</TD>
                    <TD className="text-right text-slate-500">
                      {m.contextLength ? `${(m.contextLength / 1000).toFixed(0)}k` : '—'}
                    </TD>
                    <TD><StatusBadge status={m.status} /></TD>
                    <TD>
                      <div className="flex justify-end gap-1">
                        <Button size="sm" variant="ghost" disabled={statusMutation.isPending}
                          onClick={() => statusMutation.mutate(m)}>
                          {m.status === 'active' ? '停用' : '启用'}
                        </Button>
                        <Button size="sm" variant="ghost" onClick={() => setEditing(m)}>编辑</Button>
                        <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                          onClick={() => setDeleting(m)}>删除</Button>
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

      {showCreate && <ModelDialog providers={providers} onClose={() => setShowCreate(false)} />}
      {editing && <ModelDialog providers={providers} model={editing} onClose={() => setEditing(null)} />}

      <AlertDialog open={deleting != null} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认删除模型</AlertDialogTitle>
            <AlertDialogDescription asChild>
              <div>
                确定要删除 <b className="text-slate-700 font-mono">{deleting?.name}</b> 吗？
                <span className="block mt-1 text-slate-400">如果被路由引用，删除会被拒绝。</span>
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
// 创建 / 编辑模型
// ---------------------------------------------------------------------------

function ModelDialog({ providers, model, onClose }: { providers: Provider[]; model?: Model; onClose: () => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const isEdit = model != null
  const [form, setForm] = useState({
    providerId: model ? String(model.providerId) : '',
    name: model?.name ?? '',
    displayName: model?.displayName ?? '',
    modelType: model?.modelType ?? 'chat',
    contextLength: model?.contextLength ? String(model.contextLength) : '',
  })
  const [errors, setErrors] = useState<Partial<Record<string, string>>>({})

  const mutation = useMutation({
    mutationFn: async () => {
      if (isEdit && model) {
        // 后端 PUT 不支持改名/换供应商，只提交可编辑字段
        return modelsApi.update(model.id, {
          displayName: form.displayName.trim() || null,
          modelType: form.modelType,
          contextLength: form.contextLength ? Number(form.contextLength) : null,
        })
      }
      return modelsApi.create({
        providerId: Number(form.providerId),
        name: form.name.trim(),
        displayName: form.displayName.trim() || null,
        modelType: form.modelType,
        contextLength: form.contextLength ? Number(form.contextLength) : null,
      })
    },
    onSuccess: () => {
      toast.success(isEdit ? `模型已更新：${form.name.trim()}` : `模型创建成功：${form.name.trim()}`)
      queryClient.invalidateQueries({ queryKey: ['models'] })
      onClose()
    },
  })

  const submit = () => {
    const errs: Partial<Record<string, string>> = {}
    if (!isEdit && !form.providerId) errs.providerId = '必须选择供应商'
    if (!isEdit && !form.name.trim()) errs.name = '模型名称不能为空'
    if (form.contextLength && (isNaN(Number(form.contextLength)) || Number(form.contextLength) <= 0)) {
      errs.contextLength = '必须是正数'
    }
    setErrors(errs)
    if (Object.keys(errs).length > 0) return
    mutation.mutate()
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[480px]">
        <DialogHeader>
          <DialogTitle>{isEdit ? '编辑模型' : '新增模型'}</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-[11px] text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}

          <Select
            label="所属供应商"
            value={form.providerId}
            onChange={v => setForm(f => ({ ...f, providerId: v }))}
            error={errors.providerId}
            disabled={isEdit}
            options={providers.map(p => ({ value: String(p.id), label: p.name }))}
          />

          <Input label="模型名称（上游真实名）" placeholder="如：glm-5.2" value={form.name}
            onChange={e => setForm(f => ({ ...f, name: e.target.value }))} error={errors.name}
            hint="请求体里 model 字段会替换为此名称" disabled={isEdit} />

          <Input label="显示名" placeholder="如：GLM 5.2" value={form.displayName}
            onChange={e => setForm(f => ({ ...f, displayName: e.target.value }))} />

          <div className="grid grid-cols-2 gap-3">
            <Select
              label="类型"
              value={form.modelType}
              onChange={v => setForm(f => ({ ...f, modelType: v }))}
              options={[
                { value: 'chat', label: '对话' },
                { value: 'embedding', label: '向量' },
                { value: 'completion', label: '补全' },
              ]}
            />
            <Input label="上下文长度" type="number" placeholder="如 128000" value={form.contextLength}
              onChange={e => setForm(f => ({ ...f, contextLength: e.target.value }))}
              error={errors.contextLength} />
          </div>
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>
            {isEdit ? '保存修改' : '创建模型'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
