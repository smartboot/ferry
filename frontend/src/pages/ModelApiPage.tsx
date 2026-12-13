import { useEffect, useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import {
  Plus, Network, ChevronUp, ChevronDown, ChevronRight, Trash2, KeyRound, Search, Loader2, X,
} from 'lucide-react'
import { cn } from '../lib/utils'
import { RequestError, errorMessage, isYamlModeError, modelApisApi, providersApi, modelsApi, apiKeysApi } from '../api'
import type { ModelApi, ModelApiInput, ApiKey, CreateApiKeyResponse } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Select } from '../components/ui/Select'
import { Textarea } from '../components/ui/Textarea'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { Pagination } from '../components/ui/Pagination'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, EmptyState, EmptyAction, ErrorState, YamlNotice, InfoNotice } from '../components/list'
import { StatusBadge, ProtocolBadge, ExpiryBadge } from '../components/badges'
import { CopyButton } from '../components/CopyButton'
import { UpstreamModelInput } from '../components/UpstreamModelInput'
import { ToggleGroup } from '../components/ui/ToggleGroup'
import { Switch } from '../components/ui/Switch'
import { formatDateTime } from '../lib/format'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle,
} from '../components/ui/Dialog'
import { Drawer, DrawerContent } from '../components/ui/Drawer'

const PAGE_SIZE = 20

/** 协议对应的默认路由（与后端 RouterTable 的端点注册一致） */
const PROTOCOL_ENDPOINTS: Record<string, string[]> = {
  openai: ['/v1/chat/completions', '/v1/completions', '/v1/embeddings', '/v1/models'],
  anthropic: ['/v1/messages', '/v1/models'],
}

/** 与后端 ModelApiConfig.normalize 同一口径："/" 归一为根路径空串，去尾斜杠 */
function normalizeBasePath(value: string): string {
  const t = value.trim()
  if (!t || t === '/') return ''
  return t.replace(/\/+$/, '')
}

/**
 * 模型 API 管理（对标阿里云 AI 网关"管理 Model API"）：
 * 一个模型 API = 协议 + BasePath + 公开模型映射（api_models），
 * 每个公开模型映射多条加权路由（route_strategies，支持透传/改写模型名），
 * 入口级 Fallback 兜底链（fallback_routes）。
 */
export function ModelApiPage() {
  const [editing, setEditing] = useState<ModelApi | 'new' | null>(null)
  return (
    <>
      <ModelApiList onEdit={setEditing} />
      {editing && (
        <Drawer open={true} onOpenChange={open => !open && setEditing(null)}>
          <DrawerContent title={editing === 'new' ? '创建模型 API' : `编辑模型 API · ${editing.name}`}
            widthClassName="w-[min(76vw,680px)]">
            <ModelApiEditor source={editing === 'new' ? null : editing} onClose={() => setEditing(null)} />
          </DrawerContent>
        </Drawer>
      )}
    </>
  )
}

// ---------------------------------------------------------------------------
// 模型 API 列表
// ---------------------------------------------------------------------------

function ModelApiList({ onEdit }: { onEdit: (api: ModelApi | 'new') => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [deleting, setDeleting] = useState<ModelApi | null>(null)
  const [viewing, setViewing] = useState<ModelApi | null>(null)
  const [showingExample, setShowingExample] = useState<ModelApi | null>(null)
  const [confirmName, setConfirmName] = useState('')
  const [statusFilter, setStatusFilter] = useState('')
  const [search, setSearch] = useState('')
  const [page, setPage] = useState(1)

  const { data, isLoading, error } = useQuery({
    queryKey: ['model-apis'],
    queryFn: () => modelApisApi.list(),
  })

  const yamlMode = isYamlModeError(error)

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['model-apis'] })

  const statusMutation = useMutation({
    mutationFn: (a: ModelApi) => a.status === 'active' ? modelApisApi.disable(a.id) : modelApisApi.enable(a.id),
    onSuccess: (_r, a) => {
      toast.success(a.status === 'active' ? `模型 API 已停用：${a.name}` : `模型 API 已启用：${a.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const deleteMutation = useMutation({
    mutationFn: (a: ModelApi) => modelApisApi.remove(a.id),
    onSuccess: (_r, a) => {
      toast.success(`模型 API 已删除：${a.name}`)
      setDeleting(null)
      setConfirmName('')
      invalidate()
    },
    onError: e => {
      if (e instanceof RequestError && e.status === 409) return
      toast.error(errorMessage(e))
    },
  })

  const items = (data?.items ?? [])
    .filter(a => !statusFilter || a.status === statusFilter)
    .filter(a => {
      if (!search.trim()) return true
      const q = search.trim().toLowerCase()
      return a.name.toLowerCase().includes(q)
        || (a.basePath || '/').toLowerCase().includes(q)
        || a.models.some(m => m.publicName.toLowerCase().includes(q))
    })
  const pageCount = Math.max(1, Math.ceil(items.length / PAGE_SIZE))
  const currentPage = Math.min(page, pageCount)
  const pageItems = items.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE)

  const confirmDelete = (a: ModelApi) => {
    setDeleting(a)
    setConfirmName('')
  }

  return (
    <div className="space-y-4">
      <PageHeader
        title="模型 API"
        desc="对外模型 API 入口：协议 + BasePath + 公开模型映射，支持多供应商加权路由与 Fallback 兜底"
        actions={!yamlMode && (
          <Button onClick={() => onEdit('new')}>
            <Plus className="w-3.5 h-3.5" /> 创建模型 API
          </Button>
        )}
      />

      {yamlMode && <YamlNotice />}
      {!yamlMode && (
        <InfoNotice>
          选型建议：同一业务的多个模型互备，在<b>单个模型 API</b> 内配置多个模型即可（客户端按模型名调用，免改造）；
          仅当需要独立的路径或鉴权时才拆分多个模型 API。
          保存后<b>立即对数据面生效</b>（运行时热更新）；消费者鉴权逐请求实时校验（含禁用/吊销/过期）。
        </InfoNotice>
      )}

      <ListCard
        toolbar={
          <>
            <Input
              placeholder="搜索名称 / 路径 / 公开模型…"
              value={search}
              onChange={e => { setSearch(e.target.value); setPage(1) }}
              className="w-[240px]"
            />
            <div className="w-[130px]">
              <Select
                placeholder="全部状态"
                value={statusFilter}
                onChange={v => { setStatusFilter(v); setPage(1) }}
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
          <TableSkeleton rows={5} cols={8} />
        ) : error && !yamlMode ? (
          <ErrorState message={errorMessage(error)} />
        ) : yamlMode ? (
          <div className="text-center py-10 text-body text-slate-400">模型 API 管理需要数据库模式</div>
        ) : !pageItems.length ? (
          items.length ? (
            <div className="text-center py-10 text-body text-slate-400">当前筛选条件下没有模型 API</div>
          ) : (
            <EmptyState
              icon={Network}
              title="暂无模型 API"
              hint="创建模型 API 后，业务系统即可按入口地址调用模型"
              action={<EmptyAction icon={Plus} label="创建模型 API" onClick={() => onEdit('new')} />}
            />
          )
        ) : (
          <>
            <Table>
              <THead>
                <TR className="hover:bg-transparent">
                  <TH>API 名称</TH>
                  <TH>协议</TH>
                  <TH>Base Path</TH>
                  <TH>公开模型</TH>
                  <TH className="text-right">路由数</TH>
                  <TH className="text-right">Fallback</TH>
                  <TH>鉴权</TH>
                  <TH>状态</TH>
                  <TH className="text-right">操作</TH>
                </TR>
              </THead>
              <TBody>
                {pageItems.map(a => {
                  const routeCount = a.models.reduce((sum, m) => sum + m.routes.length, 0)
                  return (
                    <TR key={a.id}>
                      <TD>
                        <div className="font-medium text-slate-800">{a.name}</div>
                        {a.description && <div className="text-caption text-slate-400 mt-0.5">{a.description}</div>}
                      </TD>
                      <TD><ProtocolBadge protocol={a.protocol} /></TD>
                      <TD>
                        <span className="text-slate-600 font-mono text-caption inline-flex items-center gap-0.5">
                          {a.basePath || '（根路径）'}
                          <CopyButton text={(a.basePath || '') + (PROTOCOL_ENDPOINTS[a.protocol]?.[0] ?? '')}
                            title="复制首个端点路径" />
                        </span>
                      </TD>
                      <TD>
                        <div className="text-slate-600">
                          {a.models.length} 个
                          {a.models.length > 0 && (
                            <span className="text-slate-400 font-mono text-caption ml-1.5">
                              {a.models.slice(0, 2).map(m => m.publicName).join(' / ')}
                              {a.models.length > 2 ? ` / +${a.models.length - 2}` : ''}
                            </span>
                          )}
                        </div>
                      </TD>
                      <TD className="text-right text-slate-500 tabular-nums">{routeCount}</TD>
                      <TD className="text-right text-slate-500 tabular-nums">{a.fallbacks.length}</TD>
                      <TD>
                        {a.authEnabled
                          ? <span className="text-[#047857] bg-[#ECFDF5] border border-[#D1FAE5] rounded-full px-2 py-0.5 text-caption font-medium">需 API Key</span>
                          : <span className="text-slate-500 bg-slate-50 border border-[#E8EDF5] rounded-full px-2 py-0.5 text-caption font-medium">免鉴权</span>}
                      </TD>
                      <TD><StatusBadge status={a.status} /></TD>
                      <TD>
                        <div className="flex justify-end gap-1">
                          <Button size="sm" variant="ghost" onClick={() => setShowingExample(a)}>示例</Button>
                          <Button size="sm" variant="ghost" onClick={() => setViewing(a)}>消费者</Button>
                          <Button size="sm" variant="ghost" disabled={statusMutation.isPending}
                            onClick={() => statusMutation.mutate(a)}>
                            {a.status === 'active' ? '停用' : '启用'}
                          </Button>
                          <Button size="sm" variant="ghost" onClick={() => onEdit(a)}>配置路由</Button>
                          <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                            onClick={() => confirmDelete(a)}>删除</Button>
                        </div>
                      </TD>
                    </TR>
                  )
                })}
              </TBody>
            </Table>
            <Pagination page={currentPage} pageCount={pageCount} total={items.length} onChange={setPage} />
          </>
        )}
      </ListCard>

      {/* 删除确认：输入 API 名称（对标阿里云删除交互）；CASCADE 连带子资源与关联密钥 */}
      <AlertDialog open={deleting != null} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>确认删除模型 API</AlertDialogTitle>
            <AlertDialogDescription asChild>
              <div>
                删除 <b className="text-slate-700">{deleting?.name}</b> 将<b className="text-red-500">级联删除</b>
                其下的公开模型、路由、Fallback 配置，以及关联的所有 API Key。
                <span className="block mt-1 text-slate-400">输入 API 名称 <b className="font-mono text-slate-600">{deleting?.name}</b> 以确认删除：</span>
              </div>
            </AlertDialogDescription>
            <div className="px-6 pt-2">
              <Input placeholder={deleting?.name} value={confirmName}
                onChange={e => setConfirmName(e.target.value)} autoComplete="off" />
            </div>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel disabled={deleteMutation.isPending}>取消</AlertDialogCancel>
            <AlertDialogAction
              variant="destructive"
              disabled={deleteMutation.isPending || confirmName !== deleting?.name}
              onClick={e => { e.preventDefault(); if (deleting) deleteMutation.mutate(deleting) }}
            >
              {deleteMutation.isPending ? '删除中…' : '删除'}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>

      {/* 查看已授权消费者（api_id 主授权 ∪ grants 多选，与鉴权口径一致） */}
      {viewing && (
        <ConsumersDialog modelApi={viewing} modelApis={data?.items ?? []} onClose={() => setViewing(null)} />
      )}

      {/* 快速验证示例：BaseURL + curl */}
      {showingExample && (
        <ExampleDialog modelApi={showingExample} onClose={() => setShowingExample(null)} />
      )}
    </div>
  )
}

// ---------------------------------------------------------------------------
// 消费者管理弹窗：查看 / 添加 / 移除对该模型 API 具备授权的消费者。
// 添加与移除统一走 replaceGrants 整体替换（后端会同步 api_id 主授权列）——
// 鉴权判定是 api_id 主授权 ∪ grants 两路 UNION，仅删授权表行不会让移除生效。
// 列表与候选均服务端分页（2 万级数据量下不能全量拉取）。
// ---------------------------------------------------------------------------

const DIALOG_PAGE_SIZE = 50
const CANDIDATE_PAGE_SIZE = 10

function ConsumersDialog({ modelApi, modelApis, onClose }: {
  modelApi: ModelApi
  modelApis: ModelApi[]
  onClose: () => void
}) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [actionError, setActionError] = useState<string | undefined>()
  const [page, setPage] = useState(1)
  // 添加候选按名称搜索（2 万级数据量下下拉列表不可用）
  const [candidateSearch, setCandidateSearch] = useState('')

  const { data, isLoading, error } = useQuery({
    queryKey: ['api-keys', 'by-api', modelApi.id, page],
    queryFn: () => apiKeysApi.list({ apiId: modelApi.id, page, pageSize: DIALOG_PAGE_SIZE }),
  })

  // 搜索防抖后查候选（服务端反向过滤排除已授权的）
  const [debouncedCandidateSearch, setDebouncedCandidateSearch] = useState('')
  useEffect(() => {
    const t = setTimeout(() => setDebouncedCandidateSearch(candidateSearch.trim()), 300)
    return () => clearTimeout(t)
  }, [candidateSearch])

  const { data: candidatesData, isFetching: candidatesFetching } = useQuery({
    queryKey: ['api-keys', 'candidates', modelApi.id, debouncedCandidateSearch],
    queryFn: () => apiKeysApi.list({
      excludeApiId: modelApi.id,
      name: debouncedCandidateSearch || undefined,
      page: 1,
      pageSize: CANDIDATE_PAGE_SIZE,
    }),
  })

  const items = data?.items ?? []
  const total = data?.total ?? 0
  const pageCount = Math.max(1, Math.ceil(total / DIALOG_PAGE_SIZE))
  const candidates = candidatesData?.items ?? []

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['api-keys'] })

  /** 把某把 key 的当前授权集合（grantedApis 名称 → id）整体替换为 apiIds */
  const replaceMutation = useMutation({
    mutationFn: ({ key, apiIds }: { key: ApiKey; apiIds: number[] }) =>
      apiKeysApi.replaceGrants(key.id, apiIds),
    onSuccess: () => {
      invalidate()
      toast.success('授权已更新（即时生效）')
      setActionError(undefined)
    },
    onError: e => setActionError(errorMessage(e)),
  })

  /** 该 key 当前授权集合的 id 形式（名称映射回 id，名称找不到的授权忽略） */
  const currentApiIds = (k: ApiKey) =>
    (k.grantedApis ?? [])
      .map(name => modelApis.find(a => a.name === name)?.id)
      .filter((id): id is number => id != null)

  const add = (k: ApiKey) => {
    const apiIds = currentApiIds(k)
    if (!apiIds.includes(modelApi.id)) apiIds.push(modelApi.id)
    replaceMutation.mutate({ key: k, apiIds })
    setCandidateSearch('')
  }

  const remove = (k: ApiKey) => {
    const remaining = currentApiIds(k).filter(id => id !== modelApi.id)
    replaceMutation.mutate({ key: k, apiIds: remaining })
  }

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[620px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <KeyRound className="w-4 h-4 text-[#4F46E5]" /> 授权消费者：{modelApi.name}
          </DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4">
          <p className="text-body text-slate-400 mb-3 leading-relaxed">
            以下消费者的密钥可调用该入口（授权口径与鉴权一致：主授权 ∪ 多选授权，实时生效）。
            {modelApi.authEnabled
              ? <>该入口已开启鉴权，<b>未在列表中的密钥将被拒绝</b>。</>
              : <>该入口当前<b>免鉴权</b>——列表仅展示授权关系，实际不做校验。</>}
          </p>

          {actionError && (
            <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2 mb-3">
              {actionError}
            </div>
          )}

          {/* 添加消费者：按名称搜索候选（大数量级下下拉列表不可用） */}
          <div className="rounded-lg border border-[#E8EDF5] mb-3">
            <div className="flex items-center gap-2 px-3 py-2 border-b border-[#E8EDF5]">
              <Search className="w-3.5 h-3.5 text-slate-400 shrink-0" />
              <input
                className="flex-1 text-body text-slate-700 outline-none placeholder:text-slate-400"
                placeholder="搜索消费者名称以添加…"
                value={candidateSearch}
                onChange={e => setCandidateSearch(e.target.value)}
              />
              {candidatesFetching && <Loader2 className="w-3.5 h-3.5 text-slate-300 animate-spin" />}
            </div>
            {candidates.length > 0 && (
              <div className="max-h-[132px] overflow-y-auto divide-y divide-slate-50">
                {candidates.map(k => (
                  <div key={k.id} className="flex items-center gap-2 px-3 py-1.5 hover:bg-slate-50">
                    <span className="text-body font-medium text-slate-700 truncate">{k.name}</span>
                    <span className="font-mono text-caption text-slate-400 shrink-0">{k.keyPrefix}…</span>
                    <span className="ml-auto shrink-0">
                      <Button size="sm" variant="ghost" disabled={replaceMutation.isPending}
                        onClick={() => add(k)}>
                        <Plus className="w-3 h-3" /> 添加
                      </Button>
                    </span>
                  </div>
                ))}
              </div>
            )}
            {candidatesData && candidates.length === 0 && (
              <div className="px-3 py-2 text-body text-slate-400">
                {debouncedCandidateSearch ? '没有匹配且未授权的消费者' : '所有消费者均已授权本入口'}
              </div>
            )}
          </div>

          {isLoading ? (
            <TableSkeleton rows={4} cols={6} />
          ) : error ? (
            <ErrorState message={errorMessage(error)} />
          ) : !items.length ? (
            <EmptyState
              icon={KeyRound}
              title="暂无授权消费者"
              hint="从上方选择已有消费者添加，或在「消费者」页创建新密钥并授权本 API"
            />
          ) : (
            <div className="max-h-[320px] overflow-y-auto">
              <Table>
                <THead>
                  <TR className="hover:bg-transparent">
                    <TH>名称</TH>
                    <TH>密钥前缀</TH>
                    <TH>状态</TH>
                    <TH>有效期</TH>
                    <TH>最近使用</TH>
                    <TH className="text-right">操作</TH>
                  </TR>
                </THead>
                <TBody>
                  {items.map(k => (
                    <TR key={k.id}>
                      <TD className="font-medium text-slate-800">{k.name}</TD>
                      <TD className="font-mono text-caption text-slate-500">{k.keyPrefix}…</TD>
                      <TD><StatusBadge status={k.status} /></TD>
                      <TD><ExpiryBadge expiresAt={k.expiresAt} /></TD>
                      <TD className="text-slate-400 text-body tabular-nums">
                        {k.lastUsedAt ? formatDateTime(k.lastUsedAt) : '从未使用'}
                      </TD>
                      <TD>
                        <div className="flex justify-end">
                          <Button size="sm" variant="ghost" className="text-red-500 hover:bg-red-50"
                            disabled={replaceMutation.isPending}
                            onClick={() => remove(k)}>
                            移除
                          </Button>
                        </div>
                      </TD>
                    </TR>
                  ))}
                </TBody>
              </Table>
            </div>
          )}

          {total > DIALOG_PAGE_SIZE && (
            <div className="mt-2">
              <Pagination page={page} pageCount={pageCount} total={total} onChange={setPage} />
            </div>
          )}
        </div>
      </DialogContent>
    </Dialog>
  )
}

// ---------------------------------------------------------------------------
// 快速验证示例：BaseURL + 端点选择联动生成可复制的 curl 命令
// ---------------------------------------------------------------------------

function ExampleDialog({ modelApi, onClose }: { modelApi: ModelApi; onClose: () => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  // 前端由 Ferry 自身托管，管理台地址即数据面地址
  const base = window.location.origin + (modelApi.basePath || '')
  const model = modelApi.models[0]?.publicName ?? '<公开模型名>'

  // 端点选择（与 RouterTable 注册一致），切换后 curl 跟随
  const endpoints = PROTOCOL_ENDPOINTS[modelApi.protocol] ?? []
  const [endpoint, setEndpoint] = useState(endpoints[0] ?? '')
  const full = `${base}${endpoint}`

  // 消费者选择：已授权本 API 的 active 消费者列表（取前 100 个；
  // 非 active 的密钥鉴权必 401，不进候选）
  const { data: consumersData } = useQuery({
    queryKey: ['api-keys', 'authorized', modelApi.id],
    queryFn: () => apiKeysApi.list({ apiId: modelApi.id, status: 'active', page: 1, pageSize: 100 }),
  })
  const consumers = consumersData?.items ?? []
  const [selectedConsumerId, setSelectedConsumerId] = useState<number | null>(null)
  const selectedConsumer = consumers.find(c => c.id === selectedConsumerId)

  // 默认选中第一个消费者：弹窗一打开 curl 就是可运行形态，
  // 不给「拷贝示例 → 占位符 → 运行 401」留默认出场机会
  useEffect(() => {
    if (selectedConsumerId == null && consumers.length > 0) {
      setSelectedConsumerId(consumers[0].id)
    }
  }, [consumers, selectedConsumerId])

  // 选中消费者后按需回显完整密钥（服务端解密副本；历史密钥无副本 → null）。
  // 只用于生成 curl，不在界面单独展示密钥
  const { data: revealed } = useQuery({
    queryKey: ['api-keys', 'reveal', selectedConsumerId],
    queryFn: () => apiKeysApi.revealKey(selectedConsumerId!),
    enabled: selectedConsumerId != null,
  })

  // 即用测试密钥：创建即授权本 API，完整密钥直接填入 curl
  const [createdKey, setCreatedKey] = useState<CreateApiKeyResponse | null>(null)
  const createKeyMutation = useMutation({
    mutationFn: () => apiKeysApi.create({
      name: `示例验证-${modelApi.name}`,
      apiIds: [modelApi.id],
      expiresAt: null,
    }),
    onSuccess: response => {
      setCreatedKey(response)
      queryClient.invalidateQueries({ queryKey: ['api-keys'] })
    },
    onError: e => toast.error(errorMessage(e)),
  })

  // 端点形态决定请求体：/models 列表是 GET 无请求体；embeddings 是 input；
  // messages 是 anthropic 形态；其余为 openai chat 形态
  const body = endpoint.endsWith('/models')
    ? null
    : endpoint.endsWith('/embeddings')
      ? `{"model": "${model}", "input": "你好"}`
      : endpoint === '/v1/messages'
        ? `{"model": "${model}", "max_tokens": 32, "messages": [{"role": "user", "content": "你好"}]}`
        : `{"model": "${model}", "messages": [{"role": "user", "content": "你好"}], "max_tokens": 32}`

  // Bearer 凭证优先级：已选消费者（回显的真实密钥）> 新建测试密钥 > 占位符。
  // 前缀永远不进命令——它只是管理页的辨识标识，不能鉴权，放进去只会诱导复制后 401
  const bearerCredential = selectedConsumer
    ? (revealed?.key ?? '<完整密钥>')
    : createdKey
      ? createdKey.key
      : '<完整密钥>'

  // 鉴权头与请求体独立：/models 虽是 GET 无请求体，开了鉴权一样要带 Authorization
  const parts = [`curl ${full}`]
  if (modelApi.authEnabled) parts.push(`-H "Authorization: Bearer ${bearerCredential}"`)
  if (body) {
    parts.push(`-H "Content-Type: application/json"`)
    parts.push(`-d '${body}'`)
  }
  const curl = parts.map((p, i) => i === parts.length - 1 ? p : `${p} \\`).join('\n')

  return (
    <Dialog open onOpenChange={open => !open && onClose()}>
      <DialogContent className="max-w-[560px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Network className="w-4 h-4 text-[#4F46E5]" /> 快速验证：{modelApi.name}
          </DialogTitle>
        </DialogHeader>

        <div className="px-6 py-4 space-y-4">
          {/* Base URL */}
          <div>
            <div className="text-body font-medium text-slate-700 mb-1.5">Base URL</div>
            <code className="w-full block bg-slate-50 border border-slate-200 rounded-lg px-3 py-2 font-mono text-body text-slate-700 truncate">
              {base}
            </code>
          </div>

          {/* 端点选择：curl 示例跟随切换 */}
          <div>
            <div className="text-body font-medium text-slate-700 mb-1.5">调用端点</div>
            <Select
              value={endpoint}
              onChange={setEndpoint}
              options={endpoints.map(ep => ({ value: ep, label: ep }))}
            />
          </div>

          {/* 消费者密钥（仅鉴权开启时显示）：选中后真实密钥填入 curl */}
          {modelApi.authEnabled && (
            <div>
              <div className="text-body font-medium text-slate-700 mb-1.5">
                选择消费者
                <span className="ml-2 text-body text-slate-400 font-normal">
                  选中后真实密钥填入 curl
                </span>
              </div>
              <Select
                value={selectedConsumerId ? String(selectedConsumerId) : ''}
                onChange={v => setSelectedConsumerId(v ? Number(v) : null)}
                placeholder={consumers.length ? '选择消费者' : '暂无已授权消费者'}
                options={consumers.map(c => ({
                  value: String(c.id),
                  label: `${c.name}（${c.keyPrefix}…）`,
                }))}
              />

              <div className="mt-2 flex items-center gap-1.5">
                <div className="flex-1 min-w-0 text-caption text-slate-400">
                  {createdKey ? `已创建 ${createdKey.name}，未选消费者时命令用这把密钥` : '没有合用密钥时可创建一把新的'}
                </div>
                <Button size="sm" variant="ghost" loading={createKeyMutation.isPending}
                  onClick={() => createKeyMutation.mutate()}>
                  <KeyRound className="w-3 h-3" /> 创建测试密钥
                </Button>
              </div>
            </div>
          )}

          {/* curl 示例（随端点联动）——复制按钮放在标题旁，不压在代码块上 */}
          <div>
            <div className="flex items-center justify-between mb-1.5">
              <div className="text-body font-medium text-slate-700">curl 示例</div>
              <CopyButton text={curl} label="复制命令" title="复制完整 curl 命令" />
            </div>
            <pre className="bg-slate-900 text-slate-100 font-mono text-body rounded-lg p-4 overflow-x-auto whitespace-pre leading-relaxed">
              {curl}
            </pre>
          </div>

          <div className="text-body text-slate-400 bg-slate-50 rounded-lg px-3 py-2 leading-relaxed">
            {modelApi.authEnabled
              ? selectedConsumer
                ? revealed?.key
                  ? <>curl 已填入 <b>{selectedConsumer.name}</b> 的真实密钥，复制后可直接运行。</>
                  : <>命令中的 <code className="font-mono">&lt;完整密钥&gt;</code> 需替换为你保存的完整密钥。</>
                : createdKey
                  ? <>curl 已填入测试密钥的完整值，复制后可直接运行。</>
                  : <>该入口已开启鉴权：选择消费者（或创建测试密钥）后真实密钥填入 <b>Bearer</b> 头。</>
              : <>该入口当前<b>免鉴权</b>：无需 Authorization 头即可调用。</>}
            {endpoint.endsWith('/models') && <> 列表端点为 GET，无需请求体。</>}
            {modelApi.status !== 'active' && <> 该入口已停用，调用会被拒绝。</>}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  )
}

// ---------------------------------------------------------------------------
// 模型 API 编辑器（整页）
// ---------------------------------------------------------------------------

interface EditableRoute {
  providerId: string
  /** 上游模型名（'' = 透传）；保存时后端在该供应商名下 select-or-create 目录条目 */
  model: string
  weight: string
}

interface EditableModel {
  publicName: string
  description: string
  routes: EditableRoute[]
}

interface EditableFallback {
  providerId: string
  model: string
}

function ModelApiEditor({ source, onClose }: { source: ModelApi | null; onClose: () => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const isEdit = source != null

  // 初始值独立构造：用于 dirty 快照对比（未保存离开守卫）
  const initialBase = {
    name: source?.name ?? '',
    protocol: source?.protocol ?? 'openai',
    basePath: source?.basePath ?? '',
    authEnabled: source != null ? source.authEnabled : true,
    description: source?.description ?? '',
  }
  const initialModels: EditableModel[] = source
    ? source.models.map(m => ({
      publicName: m.publicName,
      description: m.description ?? '',
      routes: m.routes.map(r => ({
        providerId: String(r.providerId),
        model: r.modelName ?? '',
        weight: String(r.weight),
      })),
    }))
    : [{ publicName: '', description: '', routes: [{ providerId: '', model: '', weight: '100' }] }]
  const initialFallbacks: EditableFallback[] = source
    ? source.fallbacks.map(f => ({
      providerId: String(f.providerId),
      model: f.modelName ?? '',
    }))
    : []
  const initialSnapshot = JSON.stringify({ initialBase, initialModels, initialFallbacks })

  const [base, setBase] = useState(initialBase)
  const [models, setModels] = useState<EditableModel[]>(initialModels)
  const [fallbacks, setFallbacks] = useState<EditableFallback[]>(initialFallbacks)
  const [submitErrors, setSubmitErrors] = useState<string[]>([])
  const [baseErrors, setBaseErrors] = useState<Partial<Record<string, string>>>({})
  const [confirmLeave, setConfirmLeave] = useState(false)
  // 公开模型卡片折叠态（index → collapsed）。挂载时按初始模型数一次性决定默认折叠：
  // ≤2 个全展开；>2 个（编辑已有多模型入口的常见场景）默认折叠收纳。之后完全由用户控制，
  // 新增模型不影响已有卡片的折叠状态
  const [collapsed, setCollapsed] = useState<Record<number, boolean>>(() =>
    initialModels.length > 2
      ? Object.fromEntries(initialModels.map((_, i) => [i, true]))
      : {}
  )
  // 鉴权警告条关闭标记（表单级一次性提示，不影响语义）
  const [authNoticeDismissed, setAuthNoticeDismissed] = useState(false)

  /** 有未保存修改（快照对比——所有编辑路径都会改这三个 state，无需逐个打标） */
  const dirty = JSON.stringify({ base, models, fallbacks }) !== initialSnapshot

  const requestClose = () => {
    if (dirty && !mutation.isPending) {
      setConfirmLeave(true)
    } else {
      onClose()
    }
  }

  const { data: providersData } = useQuery({
    queryKey: ['providers'],
    queryFn: () => providersApi.list(),
  })
  const { data: modelsData } = useQuery({
    queryKey: ['models'],
    queryFn: () => modelsApi.list(),
  })
  // 已有入口列表：创建/改名时做名称与路径唯一性预校验（后端仅强制名称唯一）
  const { data: apisData } = useQuery({
    queryKey: ['model-apis'],
    queryFn: () => modelApisApi.list(),
  })

  const providers = (providersData?.items ?? []).filter(p => p.id != null)
  const allModels = modelsData?.items ?? []
  const existingApis = apisData?.items ?? []

  const providerOptions = providers.map(p => ({
    value: String(p.id),
    label: p.status === 'active' ? p.name : `${p.name}（已停用）`,
  }))

  /** 该供应商名下的上游模型名（目录联想用——保存时按名字 select-or-create） */
  const modelNamesFor = (providerId: string) =>
    allModels.filter(m => String(m.providerId) === providerId).map(m => m.name)

  // 对外端点预览：与 RouterTable 同口径（basePath + 端点字面拼接）
  const normalizedBasePath = normalizeBasePath(base.basePath)
  const endpoints = (PROTOCOL_ENDPOINTS[base.protocol] ?? []).map(ep => normalizedBasePath + ep)

  const mutation = useMutation({
    mutationFn: (body: ModelApiInput) =>
      isEdit && source ? modelApisApi.update(source.id, body) : modelApisApi.create(body),
    onSuccess: () => {
      toast.success(isEdit ? `模型 API 已更新：${base.name.trim()}` : `模型 API 创建成功：${base.name.trim()}`)
      queryClient.invalidateQueries({ queryKey: ['model-apis'] })
      onClose()
    },
  })

  // ---- 子列表操作 ----
  const setModel = (index: number, patch: Partial<EditableModel>) => {
    setModels(list => list.map((m, i) => i === index ? { ...m, ...patch } : m))
  }
  const setRoute = (mi: number, ri: number, patch: Partial<EditableRoute>) => {
    setModels(list => list.map((m, i) =>
      i === mi ? { ...m, routes: m.routes.map((r, j) => j === ri ? { ...r, ...patch } : r) } : m
    ))
  }
  const addRoute = (mi: number) => {
    setModels(list => list.map((m, i) =>
      i === mi ? { ...m, routes: [...m.routes, { providerId: '', model: '', weight: '100' }] } : m
    ))
  }
  const removeRoute = (mi: number, ri: number) => {
    setModels(list => list.map((m, i) =>
      i === mi ? { ...m, routes: m.routes.filter((_, j) => j !== ri) } : m
    ))
  }
  const moveModel = (index: number, delta: -1 | 1) => {
    setModels(list => {
      const next = [...list]
      const target = index + delta
      if (target < 0 || target >= next.length) return list
      ;[next[index], next[target]] = [next[target], next[index]]
      return next
    })
  }
  const setFallback = (index: number, patch: Partial<EditableFallback>) => {
    setFallbacks(list => list.map((f, i) => i === index ? { ...f, ...patch } : f))
  }
  const moveFallback = (index: number, delta: -1 | 1) => {
    setFallbacks(list => {
      const next = [...list]
      const target = index + delta
      if (target < 0 || target >= next.length) return list
      ;[next[index], next[target]] = [next[target], next[index]]
      return next
    })
  }

  // ---- 校验 + 提交 ----
  const submit = () => {
    const errors: string[] = []
    const bErrors: Partial<Record<string, string>> = {}
    const name = base.name.trim()
    const basePath = normalizeBasePath(base.basePath)

    if (!name) { bErrors.name = 'API 名称不能为空'; errors.push('API 名称不能为空') }
    else {
      const taken = existingApis.find(a => a.name === name && a.id !== source?.id)
      if (taken) { bErrors.name = '名称已被占用'; errors.push(`API 名称已被占用：${name}（全局唯一）`) }
    }
    if (base.basePath.trim() && !base.basePath.trim().startsWith('/')) {
      bErrors.basePath = '必须以 / 开头（留空为根路径）'
      errors.push('Base Path 必须以 / 开头（留空为根路径）')
    } else {
      // 路径唯一性：任何协议都会注册 basePath + /v1/models，相同 basePath 的两个入口必然路由冲突
      const conflict = existingApis.find(a =>
        a.id !== source?.id && normalizeBasePath(a.basePath) === basePath)
      if (conflict) {
        bErrors.basePath = '路径已被占用'
        errors.push(`路径「${basePath || '/'}」已被模型 API「${conflict.name}」占用（同一入口路径只能归属一个模型 API）`)
      }
    }

    if (models.length === 0) errors.push('至少需要一个公开模型')
    models.forEach((m, mi) => {
      const label = m.publicName.trim() || `模型 ${mi + 1}`
      if (!m.publicName.trim()) errors.push(`${label}：公开模型名不能为空`)
      if (m.routes.length === 0) {
        errors.push(`${label}：至少需要一个路由变体`)
        return
      }
      m.routes.forEach((r, ri) => {
        if (!r.providerId) errors.push(`${label} 的路由 ${ri + 1}：必须选择供应商`)
        const weight = Number(r.weight)
        if (!r.weight || isNaN(weight) || weight <= 0 || !Number.isInteger(weight)) {
          errors.push(`${label} 的路由 ${ri + 1}：权重必须是正整数`)
        }
      })
    })
    fallbacks.forEach((f, fi) => {
      if (!f.providerId) errors.push(`Fallback ${fi + 1}：必须选择供应商`)
    })

    setBaseErrors(bErrors)
    setSubmitErrors(errors)
    if (errors.length > 0) return

    mutation.mutate({
      name,
      protocol: base.protocol,
      basePath,
      authEnabled: base.authEnabled,
      description: base.description.trim() || null,
      models: models.map(m => ({
        publicName: m.publicName.trim(),
        description: m.description.trim() || null,
        routes: m.routes.map(r => ({
          providerId: Number(r.providerId),
          model: r.model.trim() || null,
          weight: Number(r.weight) || 100,
        })),
      })),
      fallbacks: fallbacks.map(f => ({
        providerId: Number(f.providerId),
        model: f.model.trim() || null,
      })),
    })
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <div className="flex-1 flex flex-col min-h-0">
      {/* 滚动内容区 */}
      <div className="flex-1 overflow-y-auto px-6 py-4 space-y-4">
        {(serverError || submitErrors.length > 0) && (
          <div className="text-body text-red-600 bg-red-50 border border-red-100 rounded-xl px-4 py-3 leading-relaxed">
            {serverError}
            {submitErrors.length > 0 && (
              <ul className="list-disc pl-4 space-y-0.5 mt-0.5">
                {submitErrors.map((e, i) => <li key={i}>{e}</li>)}
              </ul>
            )}
          </div>
        )}

      {/* 基本信息 */}
      <section className="bg-white rounded-xl border border-[#E8EDF5] shadow-sm p-5">
        <h2 className="text-title font-semibold text-slate-700 mb-4">基本信息</h2>
        <div className="grid grid-cols-2 gap-x-4 gap-y-3.5">
          <Input label="API 名称（全局唯一）" placeholder="如：chat" value={base.name}
            onChange={e => setBase(b => ({ ...b, name: e.target.value }))} error={baseErrors.name}
            hint="英文、数字、下划线、中划线" />
          <ToggleGroup label="对外协议" value={base.protocol}
            onChange={v => setBase(b => ({ ...b, protocol: v }))}
            options={[
              { value: 'openai', label: 'OpenAI 兼容' },
              { value: 'anthropic', label: 'Anthropic Messages' },
            ]}
            hint={base.protocol === 'openai'
              ? 'chat / completions / embeddings'
              : '/v1/messages'} />
          <Input label="Base Path" placeholder="留空 = 根路径（如 /chat）" value={base.basePath}
            onChange={e => setBase(b => ({ ...b, basePath: e.target.value }))} error={baseErrors.basePath}
            hint="必须以 / 开头或留空；结尾斜杠保存时自动去除" />
          <div>
            <label className="block text-body font-medium text-slate-700 mb-1.5">消费者鉴权</label>
            <div className="flex items-center gap-2">
              <Switch checked={base.authEnabled}
                onCheckedChange={checked => setBase(b => ({ ...b, authEnabled: checked }))} />
              <span className="text-body text-slate-600">
                {base.authEnabled ? '开启（调用需 API Key）' : '关闭（免鉴权）'}
              </span>
            </div>
          </div>
          {base.authEnabled && !authNoticeDismissed && (
            <div className="col-span-2 -mt-1.5 flex items-start gap-2 text-body text-[#9a3412] bg-[#FFF7ED] border border-[#FED7AA] rounded-lg px-3 py-2 leading-relaxed">
              <div className="flex-1">
                开启鉴权后，请求必须携带 <b>Authorization: Bearer &lt;key&gt;</b>；密钥在「消费者」页创建并关联本 API。
                开启但未配置任何密钥时，<b>所有请求都会被拒绝</b>（fail-closed）。
              </div>
              <button type="button" className="shrink-0 -mt-0.5 p-0.5 rounded text-[#c2410c]/60 hover:text-[#c2410c] hover:bg-[#FED7AA]/60"
                onClick={() => setAuthNoticeDismissed(true)} title="知道了">
                <X className="w-3.5 h-3.5" />
              </button>
            </div>
          )}
          <div className="col-span-2">
            <Textarea label="描述" rows={2} placeholder="这个模型 API 服务什么业务？"
              value={base.description}
              onChange={e => setBase(b => ({ ...b, description: e.target.value }))} />
          </div>
        </div>
        {/* 默认路由预览（与后端 RouterTable 端点注册一致） */}
        <div className="mt-4 rounded-lg bg-slate-50 border border-slate-100 px-3.5 py-2.5">
          <div className="text-caption text-slate-400 mb-1.5">该 API 将暴露的端点</div>
          <div className="flex flex-wrap gap-1.5">
            {endpoints.map(ep => (
              <span key={ep} className="font-mono text-caption text-slate-600 bg-white border border-slate-200 rounded px-1.5 py-0.5">
                {ep}
              </span>
            ))}
          </div>
        </div>
      </section>

      {/* 公开模型与路由 */}
      <section className="bg-white rounded-xl border border-[#E8EDF5] shadow-sm p-5 space-y-3.5">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="text-title font-semibold text-slate-700">公开模型与路由</h2>
            <p className="text-body text-slate-400 mt-0.5">
              请求体 model 与公开模型名精确匹配；路由选择具体上游模型 = <b className="text-slate-500">改写</b> model 字段，
              选择透传 = <b className="text-slate-500">原样转发</b>；同池多路由按权重分流、失败自动切换
            </p>
          </div>
          <Button size="sm" variant="outline"
            onClick={() => setModels(list => [...list, { publicName: '', description: '', routes: [{ providerId: '', model: '', weight: '100' }] }])}>
            <Plus className="w-3 h-3" /> 添加公开模型
          </Button>
        </div>

        {models.length === 0 && (
          <div className="text-center py-6 text-body text-slate-400 border border-dashed border-slate-200 rounded-lg">
            还没有公开模型——至少添加一个
          </div>
        )}

        {models.map((m, mi) => {
          const totalWeight = m.routes.reduce((sum, r) => sum + (Number(r.weight) || 0), 0)
          const isCollapsed = collapsed[mi] ?? false
          const toggleCollapse = () => setCollapsed(prev => ({ ...prev, [mi]: !isCollapsed }))
          return (
            <div key={mi} className={cn(
              "rounded-lg border bg-white transition-colors",
              isCollapsed ? "border-slate-200 bg-slate-50/50" : "border-[#4F46E5]/30"
            )}>
              {/* 卡片头：折叠箭头 + 公开模型名 + 路由摘要 + 操作 */}
              <div className="flex items-center gap-2.5 px-3.5 py-2.5">
                <button type="button" className="shrink-0 flex items-center justify-center w-6 h-6 rounded-md text-slate-400 hover:text-slate-600 hover:bg-slate-100"
                  onClick={toggleCollapse} title={isCollapsed ? '展开路由' : '折叠路由'}>
                  <ChevronRight className={cn("w-4 h-4 transition-transform", !isCollapsed && "rotate-90")} />
                </button>
                <div className={cn("min-w-0", isCollapsed ? "flex items-center gap-2" : "w-[260px]")}>
                  {isCollapsed ? (
                    <>
                      <span className="text-body font-medium text-slate-700 truncate">
                        {m.publicName || '未命名模型'}
                      </span>
                      <span className="shrink-0 text-caption text-slate-400 bg-slate-100 border border-slate-200 rounded-full px-2 py-0.5">
                        {m.routes.length} 条路由
                      </span>
                      {m.description && (
                        <span className="text-caption text-slate-400 truncate">
                          {m.description}
                        </span>
                      )}
                    </>
                  ) : (
                    <Input placeholder="公开模型名，如 gpt-4o" value={m.publicName}
                      onChange={e => setModel(mi, { publicName: e.target.value })} />
                  )}
                </div>
                <div className="ml-auto flex gap-0.5">
                  <Button size="icon" variant="ghost" className="h-7 w-7" disabled={mi === 0}
                    onClick={() => moveModel(mi, -1)} title="上移">
                    <ChevronUp className="w-3.5 h-3.5" />
                  </Button>
                  <Button size="icon" variant="ghost" className="h-7 w-7" disabled={mi === models.length - 1}
                    onClick={() => moveModel(mi, 1)} title="下移">
                    <ChevronDown className="w-3.5 h-3.5" />
                  </Button>
                  <Button size="icon" variant="ghost" className="h-7 w-7 text-red-400 hover:text-red-500 hover:bg-red-50"
                    onClick={() => setModels(list => list.filter((_, i) => i !== mi))} title="删除模型">
                    <Trash2 className="w-3.5 h-3.5" />
                  </Button>
                </div>
              </div>

              {/* 展开内容 */}
              {!isCollapsed && (
                <div className="border-t border-slate-200/60 px-3.5 pt-3 pb-3.5 space-y-3 bg-slate-50/50 rounded-b-lg">
                  {/* 描述独立一行 */}
                  <div>
                    <Input placeholder="描述（可选）" value={m.description}
                      onChange={e => setModel(mi, { description: e.target.value })} />
                  </div>
                  {/* 路由列表 */}
                  <div className="space-y-2">
                    {m.routes.map((r, ri) => (
                      <div key={ri} className="flex items-start gap-2">
                        <div className="w-[190px]">
                          <Select placeholder="供应商" value={r.providerId}
                            onChange={v => setRoute(mi, ri, { providerId: v, model: '' })}
                            options={providerOptions} />
                        </div>
                        <div className="flex-1">
                          <UpstreamModelInput
                            value={r.model}
                            onChange={v => setRoute(mi, ri, { model: v })}
                            disabled={!r.providerId}
                            suggestions={modelNamesFor(r.providerId)} />
                        </div>
                        <div className="w-[100px]">
                          <Input type="number" placeholder="权重" value={r.weight}
                            onChange={e => setRoute(mi, ri, { weight: e.target.value })} />
                        </div>
                        <div className="w-[38px] pt-2 text-caption text-slate-400 tabular-nums text-right">
                          {totalWeight > 0 && Number(r.weight) > 0
                            ? `${Math.round((Number(r.weight) / totalWeight) * 100)}%` : '—'}
                        </div>
                        <Button size="icon" variant="ghost" className="h-7 w-7 text-red-400 hover:text-red-500 hover:bg-red-50"
                          onClick={() => removeRoute(mi, ri)} title="删除路由">
                          <Trash2 className="w-3.5 h-3.5" />
                        </Button>
                      </div>
                    ))}
                    <Button size="sm" variant="ghost" onClick={() => addRoute(mi)}>
                      <Plus className="w-3 h-3" /> 添加路由
                    </Button>
                  </div>
                </div>
              )}
            </div>
          )
        })}
      </section>

      {/* Fallback 兜底链 */}
      <section className="bg-white rounded-xl border border-[#E8EDF5] shadow-sm p-5 space-y-3.5">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="text-title font-semibold text-slate-700">Fallback 兜底链</h2>
            <p className="text-body text-slate-400 mt-0.5">
              主路由全部失败时，按顺序逐个尝试的兜底上游（可复用主路由中的供应商）
            </p>
          </div>
          <Button size="sm" variant="outline"
            onClick={() => setFallbacks(list => [...list, { providerId: '', model: '' }])}>
            <Plus className="w-3 h-3" /> 添加 Fallback
          </Button>
        </div>

        {fallbacks.length === 0 && (
          <div className="text-center py-5 text-body text-slate-400 border border-dashed border-slate-200 rounded-lg">
            未配置兜底链（可选）
          </div>
        )}

        {fallbacks.map((f, fi) => (
          <div key={fi} className="flex items-start gap-2">
            <div className="w-[190px]">
              <Select placeholder="供应商" value={f.providerId}
                onChange={v => setFallback(fi, { providerId: v, model: '' })}
                options={providerOptions} />
            </div>
            <div className="flex-1">
              <UpstreamModelInput
                value={f.model}
                onChange={v => setFallback(fi, { model: v })}
                disabled={!f.providerId}
                suggestions={modelNamesFor(f.providerId)} />
            </div>
            <div className="flex gap-0.5 pt-0.5">
              <Button size="icon" variant="ghost" className="h-7 w-7" disabled={fi === 0}
                onClick={() => moveFallback(fi, -1)} title="上移">
                <ChevronUp className="w-3.5 h-3.5" />
              </Button>
              <Button size="icon" variant="ghost" className="h-7 w-7" disabled={fi === fallbacks.length - 1}
                onClick={() => moveFallback(fi, 1)} title="下移">
                <ChevronDown className="w-3.5 h-3.5" />
              </Button>
              <Button size="icon" variant="ghost" className="h-7 w-7 text-red-400 hover:text-red-500 hover:bg-red-50"
                onClick={() => setFallbacks(list => list.filter((_, i) => i !== fi))} title="删除">
                <Trash2 className="w-3.5 h-3.5" />
              </Button>
            </div>
          </div>
        ))}
      </section>
      </div>

      {/* 吸底操作栏：在抽屉内滚动区下方固定 */}
      <div className="shrink-0 border-t border-[#E8EDF5] bg-white px-6 py-3 flex justify-end gap-2">
        <Button variant="outline" onClick={requestClose} disabled={mutation.isPending}>取消</Button>
        <Button onClick={submit} loading={mutation.isPending}>
          {isEdit ? '保存' : '创建'}
        </Button>
      </div>

      {/* 未保存离开确认 */}
      <AlertDialog open={confirmLeave} onOpenChange={setConfirmLeave}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>有未保存的修改</AlertDialogTitle>
            <AlertDialogDescription>
              当前表单与保存内容不一致（整体提交语义下离开即丢弃全部编辑）。确定离开吗？
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>继续编辑</AlertDialogCancel>
            <AlertDialogAction onClick={onClose}>放弃修改并离开</AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  )
}
