import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, KeyRound, Copy, Check } from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, apiKeysApi, modelApisApi } from '../api'
import type { ApiKey, CreateApiKeyResponse, ModelApi } from '../api'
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
import { CopyButton } from '../components/CopyButton'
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
  const [revoking, setRevoking] = useState<ApiKey | null>(null)
  const [deleting, setDeleting] = useState<ApiKey | null>(null)
  const [search, setSearch] = useState('')
  const [apiFilter, setApiFilter] = useState('')
  const [statusFilter, setStatusFilter] = useState('')
  const [page, setPage] = useState(1)

  const { data, isLoading, error } = useQuery({
    queryKey: ['api-keys', apiFilter, statusFilter],
    queryFn: () => apiKeysApi.list({
      apiId: apiFilter ? Number(apiFilter) : undefined,
      status: statusFilter || undefined,
    }),
  })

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
    onError: e => toast.error(errorMessage(e)),
  })

  const modelApis = apisData?.items ?? []
  const items = (data?.items ?? []).filter(k =>
    !search || k.name.toLowerCase().includes(search.toLowerCase())
  )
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
        title="API Keys"
        desc="业务系统调用 Ferry 的鉴权密钥（SHA-256 存储，无法找回）"
        actions={!yamlMode && (
          <Button onClick={() => setShowCreate(true)} disabled={!modelApis.length}
            title={!modelApis.length ? '需要先在“Model API”页创建 API' : undefined}>
            <Plus className="w-3.5 h-3.5" /> 创建密钥
          </Button>
        )}
      />

      {yamlMode && <YamlNotice />}

      <ListCard
        toolbar={
          <>
            <div className="max-w-xs">
              <Input
                placeholder="搜索密钥名称…"
                value={search}
                onChange={e => { setSearch(e.target.value); setPage(1) }}
              />
            </div>
            <div className="w-[180px]">
              <Select
                placeholder="全部 Model API"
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
        {isLoading ? (
          <TableSkeleton rows={6} cols={8} />
        ) : error && !yamlMode ? (
          <ErrorState message={errorMessage(error)} />
        ) : yamlMode ? (
          <div className="text-center py-10 text-[12px] text-slate-400">API Key 管理需要数据库模式</div>
        ) : !pageItems.length ? (
          items.length ? (
            <div className="text-center py-10 text-[12px] text-slate-400">当前筛选条件下没有密钥</div>
          ) : (
            <EmptyState
              icon={KeyRound}
              title="暂无 API Key"
              hint="业务系统需要密钥才能调用 Model API"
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
                  <TH>名称</TH>
                  <TH>密钥前缀</TH>
                  <TH>Model API</TH>
                  <TH>状态</TH>
                  <TH>有效期</TH>
                  <TH>最近使用</TH>
                  <TH>创建时间</TH>
                  <TH className="text-right">操作</TH>
                </TR>
              </THead>
              <TBody>
                {pageItems.map(k => (
                  <TR key={k.id}>
                    <TD className="font-medium text-slate-800">{k.name}</TD>
                    <TD className="font-mono text-[10px] text-slate-500">
                      <span className="inline-flex items-center gap-0.5">
                        {k.keyPrefix}…
                        <CopyButton text={k.keyPrefix} title="复制前缀" />
                      </span>
                    </TD>
                    <TD className="text-slate-600">
                      {modelApis.find(a => a.id === k.apiId)?.name ?? k.apiId}
                    </TD>
                    <TD><StatusBadge status={k.status} /></TD>
                    <TD><ExpiryBadge expiresAt={k.expiresAt} /></TD>
                    <TD className="text-slate-400 text-[11px] tabular-nums">
                      {k.lastUsedAt ? formatDateTime(k.lastUsedAt) : '从未使用'}
                    </TD>
                    <TD className="text-slate-400 text-[11px] tabular-nums">
                      {formatDateTime(k.createdAt)}
                    </TD>
                    <TD>
                      <div className="flex justify-end gap-1">
                        {k.status !== 'revoked' && (
                          <>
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
            <Pagination page={currentPage} pageCount={pageCount} total={items.length} onChange={setPage} />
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
  const [apiId, setApiId] = useState('')
  const [expiresAt, setExpiresAt] = useState('')  // datetime-local 值（本地时区）
  const [errors, setErrors] = useState<Partial<Record<string, string>>>({})

  const mutation = useMutation({
    mutationFn: () => apiKeysApi.create({
      name: name.trim(),
      apiId: Number(apiId),
      // datetime-local → Date（按本地时区解析）→ ISO UTC（后端 OffsetDateTime.parse 可解析）
      expiresAt: expiresAt ? new Date(expiresAt).toISOString() : null,
    }),
    onSuccess: onCreated,
  })

  const submit = () => {
    const errs: Partial<Record<string, string>> = {}
    if (!name.trim()) errs.name = '密钥名称不能为空'
    if (!apiId) errs.apiId = '必须选择关联入口'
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
      <DialogContent className="max-w-[440px]">
        <DialogHeader>
          <DialogTitle>创建 API Key</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {serverError && (
            <div className="text-[11px] text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {serverError}
            </div>
          )}

          <Input label="密钥名称" placeholder="如：客服前端" value={name}
            onChange={e => { setName(e.target.value); setErrors(errs => ({ ...errs, name: undefined })) }}
            error={errors.name} />

          <Select label="关联 Model API" value={apiId}
            onChange={v => { setApiId(v); setErrors(errs => ({ ...errs, apiId: undefined })) }}
            error={errors.apiId}
            options={modelApis.map(a => ({ value: String(a.id), label: `${a.name} (${a.basePath})` }))} />

          <Input label="有效期（可选）" type="datetime-local" value={expiresAt}
            onChange={e => { setExpiresAt(e.target.value); setErrors(errs => ({ ...errs, expiresAt: undefined })) }}
            error={errors.expiresAt} hint="留空表示永不过期；按本地时区解析" />

          <div className="text-[11px] text-slate-400 bg-slate-50 rounded-lg px-3 py-2 leading-relaxed">
            密钥使用 <b>SHA-256</b> 不可逆存储，创建后<b>立即生效</b>（鉴权逐请求实时校验，禁用/吊销/过期即时拦截）。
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
// 密钥创建成功 → 一次性显示
// ---------------------------------------------------------------------------

function KeyDisplayDialog({ response, onClose }: { response: CreateApiKeyResponse; onClose: () => void }) {
  const [copied, setCopied] = useState(false)

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(response.key)
    } catch {
      return
    }
    setCopied(true)
    setTimeout(() => setCopied(false), 2000)
  }

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[500px]">
        <DialogHeader>
          <DialogTitle className="text-[#10b981]">密钥创建成功</DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          <div className="text-[12px] text-slate-500 leading-relaxed">
            {response.message}
          </div>

          <div className="relative">
            <div className="bg-slate-900 text-slate-100 font-mono text-[11px] rounded-lg p-4 pr-12 break-all leading-relaxed">
              {response.key}
            </div>
            <button
              onClick={copy}
              className="absolute right-2.5 top-2.5 w-7 h-7 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 flex items-center justify-center transition-colors"
              title="复制密钥"
            >
              {copied ? <Check className="w-3.5 h-3.5 text-green-400" /> : <Copy className="w-3.5 h-3.5" />}
            </button>
          </div>

          <div className="text-[11px] text-amber-600 bg-amber-50 border border-amber-100 rounded-lg px-3 py-2 leading-relaxed">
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
