import { useEffect, useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, KeyRound, Copy, Check, ShieldCheck, Trash2, Search } from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, apiKeysApi, modelApisApi } from '../api'
import type { ApiKey, CreateApiKeyResponse, ModelApi, ListResponse } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Select } from '../components/ui/Select'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { Pagination } from '../components/ui/Pagination'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, EmptyState, EmptyAction, ErrorState, YamlNotice } from '../components/list'
import { StatusBadge, ExpiryBadge } from '../components/badges'
import { formatDateTime } from '../lib/format'
import { copyText } from '../lib/clipboard'
import { CopyButton } from '../components/CopyButton'
import { cn } from '../lib/utils'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

const PAGE_SIZE = 20

export function ApiKeyPage() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [showCreate, setShowCreate] = useState(false)
  const [createdKey, setCreatedKey] = useState<CreateApiKeyResponse | null>(null)
  const [managing, setManaging] = useState<ApiKey | null>(null)
  const [revoking, setRevoking] = useState<ApiKey | null>(null)
  const [deleting, setDeleting] = useState<ApiKey | null>(null)
  const [search, setSearch] = useState('')
  const [apiFilter, setApiFilter] = useState('')
  const [statusFilter, setStatusFilter] = useState('')
  const [page, setPage] = useState(1)
  // 批量选择
  const [selected, setSelected] = useState<Set<number>>(new Set())
  const [batchConfirm, setBatchConfirm] = useState<'enable' | 'disable' | 'delete' | null>(null)

  // 搜索防抖：减少服务端 LIKE 查询频率
  const [debouncedSearch, setDebouncedSearch] = useState('')
  useEffect(() => {
    const t = setTimeout(() => setDebouncedSearch(search.trim()), 300)
    return () => clearTimeout(t)
  }, [search])

  const { data, isLoading, error } = useQuery({
    queryKey: ['api-keys', apiFilter, statusFilter, debouncedSearch, page],
    queryFn: () => apiKeysApi.list({
      apiId: apiFilter ? Number(apiFilter) : undefined,
      status: statusFilter || undefined,
      name: debouncedSearch || undefined,
      page,
      pageSize: PAGE_SIZE,
    }),
    placeholderData: (prev: ListResponse<ApiKey> | undefined) => prev,
  })

  // 末页删空 / 筛选收缩后 total 变小，页码自动回退到有效范围
  const total = data?.total ?? 0
  const pageCount = Math.max(1, Math.ceil(total / PAGE_SIZE))
  useEffect(() => {
    if (page > pageCount) setPage(pageCount)
  }, [page, pageCount])

  const { data: apisData } = useQuery({
    queryKey: ['model-apis'],
    queryFn: () => modelApisApi.list(),
  })

  const yamlMode = isYamlModeError(error)

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['api-keys'] })

  const statusMutation = useMutation({
    mutationFn: (k: ApiKey) => k.status === 'active'
      ? apiKeysApi.disable(k.id)
      : apiKeysApi.enable(k.id),
    onSuccess: (_r, k) => {
      toast.success(k.status === 'active' ? `密钥已禁用：${k.name}` : `密钥已启用：${k.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const revokeMutation = useMutation({
    mutationFn: (k: ApiKey) => apiKeysApi.revoke(k.id),
    onSuccess: (_r, k) => {
      toast.success(`密钥已吊销：${k.name}`)
      setRevoking(null)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const deleteMutation = useMutation({
    mutationFn: (k: ApiKey) => apiKeysApi.remove(k.id),
    onSuccess: (_r, k) => {
      toast.success(`密钥已删除：${k.name}`)
      setDeleting(null)
      invalidate()
    },
    onError: e => {
      // 409（仍有授权关系等引用约束）在确认弹窗内联展示，不另弹 toast
      if (e instanceof RequestError && e.status === 409) return
      toast.error(errorMessage(e))
    },
  })

  // 批量操作
  const batchMutation = useMutation({
    mutationFn: ({ action, ids }: { action: 'enable' | 'disable' | 'delete'; ids: number[] }):
      Promise<{ count: number; message: string }> => {
      if (action === 'delete') return apiKeysApi.batchDelete(ids).then(r => ({ count: r.deleted, message: r.message }))
      if (action === 'disable') return apiKeysApi.batchDisable(ids).then(r => ({ count: r.updated, message: r.message }))
      return apiKeysApi.batchEnable(ids).then(r => ({ count: r.updated, message: r.message }))
    },
    onSuccess: (r, { action }) => {
      const label = action === 'delete' ? '删除' : action === 'disable' ? '禁用' : '启用'
      toast.success(`批量${label}完成：${r.message}`)
      setBatchConfirm(null)
      setSelected(new Set())
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  // 翻页/筛选变化时清空选择
  useEffect(() => { setSelected(new Set()) }, [apiFilter, statusFilter, debouncedSearch, page])

  const toggleItem = (id: number) => {
    setSelected(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id); else next.add(id)
      return next
    })
  }

  const toggleAll = () => {
    setSelected(prev => {
      const allSelected = items.length > 0 && items.every(k => prev.has(k.id))
      if (allSelected) return new Set()
      return new Set(items.map(k => k.id))
    })
  }

  const runBatch = () => {
    if (!batchConfirm || selected.size === 0) return
    batchMutation.mutate({ action: batchConfirm, ids: [...selected] })
  }

  const modelApis = apisData?.items ?? []
  // 服务端分页：items 即当前页，total 为过滤后总数
  const items = data?.items ?? []

  const setFilter = (setter: (v: string) => void) => (value: string) => {
    setter(value)
    setPage(1)
  }

  return (
    <div className="space-y-4">
      <PageHeader
        title={
          <span className="flex items-center gap-2">
            消费者
            {data && (
              <span className="text-body font-normal text-slate-500 bg-slate-100 border border-slate-200 rounded-full px-2 py-0.5 tabular-nums">
                {data.total.toLocaleString()}
              </span>
            )}
          </span>
        }
        desc="业务系统调用 Ferry 的鉴权密钥（SHA-256 存储，无法找回）"
        actions={!yamlMode && (
          <Button onClick={() => setShowCreate(true)} disabled={!modelApis.length}
            title={!modelApis.length ? '需要先在“模型 API”页创建 API' : undefined}>
            <Plus className="w-3.5 h-3.5" /> 创建密钥
          </Button>
        )}
      />

      {yamlMode && <YamlNotice />}

      <ListCard
        toolbar={
          <>
            <div className="relative max-w-xs">
              <Search className="w-3.5 h-3.5 absolute left-3 top-1/2 -translate-y-1/2 text-slate-400" />
              <Input
                placeholder="搜索密钥名称…"
                value={search}
                onChange={e => { setSearch(e.target.value); setPage(1) }}
                className="pl-9"
              />
            </div>
            <div className="w-[180px]">
              <Select
                placeholder="全部模型 API"
                value={apiFilter}
                onChange={setFilter(setApiFilter)}
                options={modelApis.map(a => ({ value: String(a.id), label: a.name }))}
              />
            </div>
            <div className="w-[120px]">
              <Select
                placeholder="全部状态"
                value={statusFilter}
                onChange={setFilter(setStatusFilter)}
                options={[
                  { value: 'active', label: '活跃' },
                  { value: 'disabled', label: '已禁用' },
                  { value: 'revoked', label: '已吊销' },
                ]}
              />
            </div>
          </>
        }
      >
        {/* 批量操作栏：选中项 > 0 时浮现 */}
        {selected.size > 0 && (
          <div className="flex items-center gap-3 px-4 py-2 bg-[#EFF6FF] border-b border-[#DBEAFE] text-body text-slate-700">
            <span className="font-medium">已选 {selected.size} 项</span>
            <span className="text-slate-300">|</span>
            <Button size="sm" variant="outline" disabled={batchMutation.isPending}
              onClick={() => setBatchConfirm('enable')}>批量启用</Button>
            <Button size="sm" variant="outline" disabled={batchMutation.isPending}
              onClick={() => setBatchConfirm('disable')}>批量禁用</Button>
            <Button size="sm" variant="destructive" disabled={batchMutation.isPending}
              onClick={() => setBatchConfirm('delete')}>
              <Trash2 className="w-3 h-3" /> 批量删除
            </Button>
            <button className="ml-auto text-slate-400 hover:text-slate-600 text-body"
              onClick={() => setSelected(new Set())}>取消选择</button>
          </div>
        )}
        {isLoading ? (
          <TableSkeleton rows={6} cols={8} />
        ) : error && !yamlMode ? (
          <ErrorState message={errorMessage(error)} />
        ) : yamlMode ? (
          <div className="text-center py-10 text-body text-slate-400">消费者管理需要数据库模式</div>
        ) : !items.length ? (
          total > 0 ? (
            <div className="text-center py-10 text-body text-slate-400">当前筛选条件下没有密钥</div>
          ) : (
            <EmptyState
              icon={KeyRound}
              title="暂无消费者"
              hint="业务系统需要密钥才能调用模型 API"
              action={!yamlMode && modelApis.length > 0 && (
                <EmptyAction icon={Plus} label="创建密钥" onClick={() => setShowCreate(true)} />
              )}
            />
          )
        ) : (
          <>
            <Table>
              <THead>
                <TR className="hover:bg-transparent">
                  <TH className="w-8">
                    <input type="checkbox" checked={items.length > 0 && items.every(k => selected.has(k.id))}
                      onChange={toggleAll} className="w-3.5 h-3.5 accent-[#4F46E5]" />
                  </TH>
                  <TH>名称</TH>
                  <TH>密钥前缀</TH>
                  <TH>授权模型 API</TH>
                  <TH>状态</TH>
                  <TH>有效期</TH>
                  <TH>最近使用</TH>
                  <TH>创建时间</TH>
                  <TH className="text-right">操作</TH>
                </TR>
              </THead>
              <TBody>
                {items.map(k => (
                  <TR key={k.id} className={selected.has(k.id) ? 'bg-[#EFF6FF]/50' : undefined}>
                    <TD>
                      <input type="checkbox" checked={selected.has(k.id)}
                        onChange={() => toggleItem(k.id)} className="w-3.5 h-3.5 accent-[#4F46E5]" />
                    </TD>
                    <TD className="font-medium text-slate-800">{k.name}</TD>
                    <TD className="font-mono text-caption text-slate-500">
                      <span className="inline-flex items-center gap-0.5">
                        {k.keyPrefix}…
                        <CopyButton text={k.keyPrefix} title="复制前缀" />
                      </span>
                    </TD>
                    <TD>
                      {k.grantedApis?.length ? (
                        <span className="inline-flex items-center gap-1.5 flex-wrap">
                          {k.grantedApis.slice(0, 2).map(name => (
                            <span key={name}
                              className="text-[#047857] bg-[#ECFDF5] border border-[#D1FAE5] rounded-full px-2 py-0.5 text-caption font-medium">
                              {name}
                            </span>
                          ))}
                          {k.grantedApis.length > 2 && (
                            <span className="text-slate-400 text-caption">+{k.grantedApis.length - 2}</span>
                          )}
                        </span>
                      ) : (
                        <span className="text-caption text-red-400">未授权（无法访问任何 API）</span>
                      )}
                    </TD>
                    <TD><StatusBadge status={k.status} /></TD>
                    <TD><ExpiryBadge expiresAt={k.expiresAt} /></TD>
                    <TD className="text-slate-400 text-body tabular-nums">
                      {k.lastUsedAt ? formatDateTime(k.lastUsedAt) : '从未使用'}
                    </TD>
                    <TD className="text-slate-400 text-body tabular-nums">
                      {formatDateTime(k.createdAt)}
                    </TD>
                    <TD>
                      <div className="flex justify-end gap-1">
                        {k.status !== 'revoked' && (
                          <>
                            <Button size="sm" variant="ghost" onClick={() => setManaging(k)}>管理授权</Button>
                            <Button size="sm" variant="ghost" disabled={statusMutation.isPending}
                              onClick={() => statusMutation.mutate(k)}>
                              {k.status === 'active' ? '禁用' : '启用'}
                            </Button>
                            <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                              onClick={() => setRevoking(k)}>吊销</Button>
                          </>
                        )}
                        <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                          onClick={() => setDeleting(k)}>删除</Button>
                      </div>
                    </TD>
                  </TR>
                ))}
              </TBody>
            </Table>
            <Pagination page={page} pageCount={pageCount} total={total} onChange={setPage} />
          </>
        )}
      </ListCard>

      {/* 创建弹窗 */}
      {showCreate && (
        <CreateKeyDialog
          modelApis={modelApis}
          onCreated={response => {
            setShowCreate(false)
            setCreatedKey(response)
            invalidate()
          }}
          onClose={() => setShowCreate(false)}
        />
      )}

      {/* 创建成功 → 一次性显示完整密钥 */}
      {createdKey && <KeyDisplayDialog key={createdKey.id} response={createdKey} onClose={() => setCreatedKey(null)} />}

      {/* 管理授权（对标阿里云"消费者授权"面板：整体替换已选集合） */}
      {managing && (
        <GrantsDialog apiKey={managing} modelApis={modelApis}
          onDone={() => { setManaging(null); invalidate() }}
          onClose={() => setManaging(null)} />
      )}

      {/* 吊销确认 */}
      <AlertDialog open={revoking != null} onOpenChange={(open) => !open && setRevoking(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认吊销密钥</AlertDialogTitle>
            <AlertDialogDescription asChild>
              <div>
                吊销 <b className="text-slate-700">{revoking?.name}</b> 后，使用该密钥的所有请求会立即被拒绝。
                <span className="block mt-1 text-slate-400">此操作不可恢复。</span>
              </div>
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel disabled={revokeMutation.isPending}>取消</AlertDialogCancel>
            <AlertDialogAction
              variant="destructive"
              disabled={revokeMutation.isPending}
              onClick={e => { e.preventDefault(); if (revoking) revokeMutation.mutate(revoking) }}
            >
              {revokeMutation.isPending ? '吊销中…' : '吊销'}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>

      {/* 删除确认 */}
      <AlertDialog open={deleting != null} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认删除密钥</AlertDialogTitle>
            <AlertDialogDescription>
              物理删除 <b className="text-slate-700">{deleting?.name}</b> 的记录。此操作不可恢复。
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
        </AlertDialogContent>
      </AlertDialog>

      {/* 批量操作确认 */}
      <AlertDialog open={batchConfirm != null} onOpenChange={(open) => !open && setBatchConfirm(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>
              {batchConfirm === 'delete' ? '确认批量删除'
                : batchConfirm === 'disable' ? '确认批量禁用' : '确认批量启用'}
            </AlertDialogTitle>
            <AlertDialogDescription>
              {batchConfirm === 'delete'
                ? <>将物理删除 <b className="text-slate-700">{selected.size}</b> 个密钥的记录。此操作不可恢复。</>
                : batchConfirm === 'disable'
                  ? <>将禁用 <b className="text-slate-700">{selected.size}</b> 个密钥，禁用后相关请求会被立即拒绝。</>
                  : <>将启用 <b className="text-slate-700">{selected.size}</b> 个密钥，启用后可立即用于请求。</>}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel disabled={batchMutation.isPending}>取消</AlertDialogCancel>
            <AlertDialogAction
              variant={batchConfirm === 'delete' ? 'destructive' : 'default'}
              disabled={batchMutation.isPending}
              onClick={e => { e.preventDefault(); runBatch() }}
            >
              {batchMutation.isPending ? '处理中…'
                : batchConfirm === 'delete' ? '删除'
                : batchConfirm === 'disable' ? '禁用' : '启用'}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  )
}

// ---------------------------------------------------------------------------
// 模型 API 复选列表（创建密钥 / 管理授权共用，对标阿里云授权面板的"可选/已选"）
// ---------------------------------------------------------------------------

function ApiCheckList({ modelApis, selected, onToggle, error }: {
  modelApis: ModelApi[]
  selected: number[]
  onToggle: (apiId: number) => void
  error?: string
}) {
  return (
    <div>
      <label className="block text-body font-medium text-slate-700 mb-1.5">授权模型 API</label>
      <div className={cn(
        "rounded-lg border max-h-[220px] overflow-y-auto divide-y divide-slate-50",
        error ? "border-red-400" : "border-[#E8EDF5]"
      )}>
        {modelApis.map(a => {
          const checked = selected.includes(a.id)
          return (
            <label key={a.id}
              className={cn(
                "flex items-center gap-2.5 px-3 py-2 cursor-pointer transition-colors",
                checked ? 'bg-[#EFF6FF]/60' : 'hover:bg-slate-50'
              )}>
              <input
                type="checkbox"
                checked={checked}
                onChange={() => onToggle(a.id)}
                className="w-3.5 h-3.5 accent-[#4F46E5]"
              />
              <span className="text-body font-medium text-slate-700">{a.name}</span>
              <span className="font-mono text-caption text-slate-400">{a.basePath || '/'}</span>
              <span className="ml-auto text-caption text-slate-400">{a.models.length} 个模型</span>
            </label>
          )
        })}
      </div>
      {error && <p className="text-caption text-red-600 mt-0.5">{error}</p>}
      {!error && (
        <p className="text-caption text-slate-400 mt-0.5">
          已选 {selected.length} 个；保存后授权即时生效，解除授权的入口会立即拒绝该密钥
        </p>
      )}
    </div>
  )
}

// ---------------------------------------------------------------------------
// 创建密钥
// ---------------------------------------------------------------------------

function CreateKeyDialog({ modelApis, onCreated, onClose }: {
  modelApis: ModelApi[]
  onCreated: (response: CreateApiKeyResponse) => void
  onClose: () => void
}) {
  const [name, setName] = useState('')
  const [selectedApis, setSelectedApis] = useState<number[]>([])
  const [expiresAt, setExpiresAt] = useState('')  // datetime-local 值（本地时区）
  const [errors, setErrors] = useState<Partial<Record<string, string>>>({})

  const mutation = useMutation({
    mutationFn: () => apiKeysApi.create({
      name: name.trim(),
      apiIds: selectedApis,
      // datetime-local → Date（按本地时区解析）→ ISO UTC（后端 OffsetDateTime.parse 可解析）
      expiresAt: expiresAt ? new Date(expiresAt).toISOString() : null,
    }),
    onSuccess: onCreated,
  })

  const toggle = (apiId: number) => {
    setSelectedApis(list =>
      list.includes(apiId) ? list.filter(id => id !== apiId) : [...list, apiId])
    setErrors(errs => ({ ...errs, apis: undefined }))
  }

  const submit = () => {
    const errs: Partial<Record<string, string>> = {}
    if (!name.trim()) errs.name = '密钥名称不能为空'
    if (selectedApis.length === 0) errs.apis = '至少授权一个模型 API'
    if (expiresAt && new Date(expiresAt).getTime() <= Date.now()) {
      errs.expiresAt = '过期时间必须晚于当前时间'
    }
    setErrors(errs)
    if (Object.keys(errs).length > 0) return
    mutation.mutate()
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[460px]">
        <DialogHeader>
          <DialogTitle>创建 API Key</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}

          <Input label="密钥名称" placeholder="如：客服前端" value={name}
            onChange={e => { setName(e.target.value); setErrors(errs => ({ ...errs, name: undefined })) }}
            error={errors.name} />

          <ApiCheckList modelApis={modelApis} selected={selectedApis} onToggle={toggle} error={errors.apis} />

          <Input label="有效期（可选）" type="datetime-local" value={expiresAt}
            onChange={e => { setExpiresAt(e.target.value); setErrors(errs => ({ ...errs, expiresAt: undefined })) }}
            error={errors.expiresAt} hint="留空表示永不过期；按本地时区解析" />

          <div className="text-body text-slate-400 bg-slate-50 rounded-lg px-3 py-2 leading-relaxed">
            密钥使用 <b>SHA-256</b> 不可逆存储，创建后<b>立即生效</b>（鉴权逐请求实时校验，禁用/吊销/过期/解除授权即时拦截）。
            完整密钥只在创建成功后显示一次，请立即保存。
          </div>
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>创建密钥</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

// ---------------------------------------------------------------------------
// 管理授权（整体替换已选集合，对标阿里云消费者授权面板）
// ---------------------------------------------------------------------------

function GrantsDialog({ apiKey, modelApis, onDone, onClose }: {
  apiKey: ApiKey
  modelApis: ModelApi[]
  onDone: () => void
  onClose: () => void
}) {
  const toast = useToast()
  // 初始勾选 = 列表响应的授权集合（服务端口径：api_id 主授权 ∪ grants 多选，名称去重），
  // 映射回 id；名字找不到（入口已被删）的授权忽略
  const [selected, setSelected] = useState<number[]>(() =>
    (apiKey.grantedApis ?? [])
      .map(name => modelApis.find(a => a.name === name)?.id)
      .filter((id): id is number => id != null))
  const [error, setError] = useState<string | undefined>()
  const mutation = useMutation({
    mutationFn: (apiIds: number[]) => apiKeysApi.replaceGrants(apiKey.id, apiIds),
    onSuccess: r => {
      toast.success(r.message)
      onDone()
    },
    onError: e => setError(errorMessage(e)),
  })

  const toggle = (apiId: number) => {
    setSelected(list => list.includes(apiId)
      ? list.filter(id => id !== apiId)
      : [...list, apiId])
    setError(undefined)
  }

  const submit = () => {
    // 允许空集合 = 清空全部授权（数据面 fail-closed，密钥会被全部拒绝）
    mutation.mutate(selected)
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[480px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <ShieldCheck className="w-4 h-4 text-[#4F46E5]" /> 管理授权：{apiKey.name}
          </DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {(serverError || error) && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError ?? error}
            </div>
          )}

          <ApiCheckList modelApis={modelApis} selected={selected} onToggle={toggle} />
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>保存授权</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

// ---------------------------------------------------------------------------
// 密钥创建成功 → 一次性显示
// ---------------------------------------------------------------------------

function KeyDisplayDialog({ response, onClose }: { response: CreateApiKeyResponse; onClose: () => void }) {
  const [copied, setCopied] = useState(false)
  const [failed, setFailed] = useState(false)

  const copy = async () => {
    const ok = await copyText(response.key)
    setCopied(ok)
    setFailed(!ok)
    setTimeout(() => { setCopied(false); setFailed(false) }, 2000)
  }

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[500px]">
        <DialogHeader>
          <DialogTitle className="text-[#10b981]">密钥创建成功</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          <div className="text-body text-slate-500 leading-relaxed">
            {response.message}
          </div>

          <div className="relative">
            <div className="bg-slate-900 text-slate-100 font-mono text-body rounded-lg p-4 pr-32 break-all leading-relaxed">
              {response.key}
            </div>
            <button
              onClick={copy}
              className="absolute right-2.5 top-2.5 inline-flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg text-body font-medium bg-white/10 border border-white/15 text-slate-300 hover:bg-white/20 hover:text-white transition-colors"
              title={copied ? '已复制' : failed ? '复制失败，请手动选择复制' : '复制密钥'}
            >
              {copied ? <Check className="w-3 h-3 text-emerald-400" /> : <Copy className="w-3 h-3" />}
              {copied ? '已复制' : failed ? '复制失败' : '复制密钥'}
            </button>
          </div>

          <div className="text-body text-amber-600 bg-amber-50 border border-amber-100 rounded-lg px-3 py-2 leading-relaxed">
            ⚠️ 出于安全原因，此密钥<b>不会再次显示</b>。关闭此弹窗后无法找回，请立即保存到安全位置。
          </div>
        </div>

        <DialogFooter>
          <Button onClick={onClose}>我已保存，关闭</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
