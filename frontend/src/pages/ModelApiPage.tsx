import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import {
  Plus, Network, ArrowLeft, ChevronUp, ChevronDown, Trash2,
} from 'lucide-react'
import { RequestError, errorMessage, isYamlModeError, modelApisApi, providersApi, modelsApi } from '../api'
import type { ModelApi, ModelApiInput } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Select } from '../components/ui/Select'
import { Textarea } from '../components/ui/Textarea'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { Pagination } from '../components/ui/Pagination'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, EmptyState, EmptyAction, ErrorState, YamlNotice, InfoNotice } from '../components/list'
import { StatusBadge, ProtocolBadge } from '../components/badges'
import { CopyButton } from '../components/CopyButton'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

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
 * Model API 管理（对标阿里云 AI 网关"管理 Model API"）：
 * 一个 Model API = 协议 + BasePath + 公开模型映射（api_models），
 * 每个公开模型映射多条加权路由（route_strategies，支持透传/改写模型名），
 * 入口级 Fallback 兜底链（fallback_routes）。
 */
export function ModelApiPage() {
  const [editing, setEditing] = useState<ModelApi | 'new' | null>(null)

  if (editing) {
    return <ModelApiEditor source={editing === 'new' ? null : editing} onClose={() => setEditing(null)} />
  }
  return <ModelApiList onEdit={setEditing} />
}

// ---------------------------------------------------------------------------
// Model API 列表
// ---------------------------------------------------------------------------

function ModelApiList({ onEdit }: { onEdit: (api: ModelApi | 'new') => void }) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [deleting, setDeleting] = useState<ModelApi | null>(null)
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
      toast.success(a.status === 'active' ? `Model API 已停用：${a.name}` : `Model API 已启用：${a.name}`)
      invalidate()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const deleteMutation = useMutation({
    mutationFn: (a: ModelApi) => modelApisApi.remove(a.id),
    onSuccess: (_r, a) => {
      toast.success(`Model API 已删除：${a.name}`)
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
        title="Model API"
        desc="对外模型 API 入口：协议 + BasePath + 公开模型映射，支持多供应商加权路由与 Fallback 兜底"
        actions={!yamlMode && (
          <Button onClick={() => onEdit('new')}>
            <Plus className="w-3.5 h-3.5" /> 创建 Model API
          </Button>
        )}
      />

      {yamlMode && <YamlNotice />}
      {!yamlMode && (
        <InfoNotice>
          选型建议：同一业务的多个模型互备，在<b>单个 Model API</b> 内配置多个模型即可（客户端按模型名调用，免改造）；
          仅当需要独立的路径或鉴权时才拆分多个 Model API。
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
          <div className="text-center py-10 text-[12px] text-slate-400">Model API 管理需要数据库模式</div>
        ) : !pageItems.length ? (
          items.length ? (
            <div className="text-center py-10 text-[12px] text-slate-400">当前筛选条件下没有 Model API</div>
          ) : (
            <EmptyState
              icon={Network}
              title="暂无 Model API"
              hint="创建 Model API 后，业务系统即可按入口地址调用模型"
              action={<EmptyAction icon={Plus} label="创建 Model API" onClick={() => onEdit('new')} />}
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
                        {a.description && <div className="text-[10px] text-slate-400 mt-0.5">{a.description}</div>}
                      </TD>
                      <TD><ProtocolBadge protocol={a.protocol} /></TD>
                      <TD>
                        <span className="text-slate-600 font-mono text-[10px] inline-flex items-center gap-0.5">
                          {a.basePath || '（根路径）'}
                          <CopyButton text={(a.basePath || '') + (PROTOCOL_ENDPOINTS[a.protocol]?.[0] ?? '')}
                            title="复制首个端点路径" />
                        </span>
                      </TD>
                      <TD>
                        <div className="text-slate-600">
                          {a.models.length} 个
                          {a.models.length > 0 && (
                            <span className="text-slate-400 font-mono text-[10px] ml-1.5">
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
                          ? <span className="text-[#047857] bg-[#ECFDF5] border border-[#D1FAE5] rounded-full px-2 py-0.5 text-[10px] font-medium">需 API Key</span>
                          : <span className="text-slate-500 bg-slate-50 border border-[#E8EDF5] rounded-full px-2 py-0.5 text-[10px] font-medium">免鉴权</span>}
                      </TD>
                      <TD><StatusBadge status={a.status} /></TD>
                      <TD>
                        <div className="flex justify-end gap-1">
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
            <AlertDialogTitle>确认删除 Model API</AlertDialogTitle>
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
    </div>
  )
}

// ---------------------------------------------------------------------------
// Model API 编辑器（整页）
// ---------------------------------------------------------------------------

interface EditableRoute {
  providerId: string
  modelId: string  // '' = 透传（沿用请求模型名）
  weight: string
}

interface EditableModel {
  publicName: string
  description: string
  routes: EditableRoute[]
}

interface EditableFallback {
  providerId: string
  modelId: string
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
    authEnabled: source != null ? String(source.authEnabled) : 'true',
    description: source?.description ?? '',
  }
  const initialModels: EditableModel[] = source
    ? source.models.map(m => ({
      publicName: m.publicName,
      description: m.description ?? '',
      routes: m.routes.map(r => ({
        providerId: String(r.providerId),
        modelId: r.modelId != null ? String(r.modelId) : '',
        weight: String(r.weight),
      })),
    }))
    : [{ publicName: '', description: '', routes: [{ providerId: '', modelId: '', weight: '100' }] }]
  const initialFallbacks: EditableFallback[] = source
    ? source.fallbacks.map(f => ({
      providerId: String(f.providerId),
      modelId: f.modelId != null ? String(f.modelId) : '',
    }))
    : []
  const initialSnapshot = JSON.stringify({ initialBase, initialModels, initialFallbacks })

  const [base, setBase] = useState(initialBase)
  const [models, setModels] = useState<EditableModel[]>(initialModels)
  const [fallbacks, setFallbacks] = useState<EditableFallback[]>(initialFallbacks)
  const [submitErrors, setSubmitErrors] = useState<string[]>([])
  const [baseErrors, setBaseErrors] = useState<Partial<Record<string, string>>>({})
  const [confirmLeave, setConfirmLeave] = useState(false)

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

  const modelOptionsFor = (providerId: string) => {
    const providerModels = allModels.filter(m => String(m.providerId) === providerId)
    return providerModels.map(m => ({
      value: String(m.id),
      label: m.status === 'active' ? m.name : `${m.name}（已停用）`,
    }))
  }

  // 对外端点预览：与 RouterTable 同口径（basePath + 端点字面拼接）
  const normalizedBasePath = normalizeBasePath(base.basePath)
  const endpoints = (PROTOCOL_ENDPOINTS[base.protocol] ?? []).map(ep => normalizedBasePath + ep)

  const mutation = useMutation({
    mutationFn: (body: ModelApiInput) =>
      isEdit && source ? modelApisApi.update(source.id, body) : modelApisApi.create(body),
    onSuccess: () => {
      toast.success(isEdit ? `Model API 已更新：${base.name.trim()}` : `Model API 创建成功：${base.name.trim()}`)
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
      i === mi ? { ...m, routes: [...m.routes, { providerId: '', modelId: '', weight: '100' }] } : m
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
        errors.push(`路径「${basePath || '/'}」已被 Model API「${conflict.name}」占用（同一入口路径只能归属一个 Model API）`)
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
      authEnabled: base.authEnabled === 'true',
      description: base.description.trim() || null,
      models: models.map(m => ({
        publicName: m.publicName.trim(),
        description: m.description.trim() || null,
        routes: m.routes.map(r => ({
          providerId: Number(r.providerId),
          modelId: r.modelId ? Number(r.modelId) : null,
          weight: Number(r.weight) || 100,
        })),
      })),
      fallbacks: fallbacks.map(f => ({
        providerId: Number(f.providerId),
        modelId: f.modelId ? Number(f.modelId) : null,
      })),
    })
  }

  const serverError = mutation.error instanceof RequestError ? mutation.error.serverMessage : null

  return (
    <div className="space-y-4">
      <div className="flex items-start justify-between gap-4">
        <div className="flex items-start gap-3">
          <Button variant="outline" size="sm" onClick={requestClose} className="mt-0.5">
            <ArrowLeft className="w-3.5 h-3.5" /> 返回列表
          </Button>
          <div>
            <h1 className="text-[22px] font-bold text-slate-800 m-0">{isEdit ? '编辑 Model API' : '创建 Model API'}</h1>
            <p className="text-[13px] text-slate-500 mt-0.5">
              整体提交：保存时按当前表单完整替换该 API 的模型映射、路由与兜底链
            </p>
          </div>
        </div>
        <div className="flex gap-2 shrink-0">
          <Button variant="outline" onClick={requestClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>
            {isEdit ? '保存' : '创建'}
          </Button>
        </div>
      </div>

      {(serverError || submitErrors.length > 0) && (
        <div className="text-[11px] text-red-600 bg-red-50 border border-red-100 rounded-xl px-4 py-3 leading-relaxed">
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
        <h2 className="text-[13px] font-semibold text-slate-700 mb-4">基本信息</h2>
        <div className="grid grid-cols-2 gap-x-4 gap-y-3.5">
          <Input label="API 名称（全局唯一）" placeholder="如：chat" value={base.name}
            onChange={e => setBase(b => ({ ...b, name: e.target.value }))} error={baseErrors.name}
            hint="英文、数字、下划线、中划线" />
          <Select label="对外协议" value={base.protocol}
            onChange={v => setBase(b => ({ ...b, protocol: v }))}
            options={[
              { value: 'openai', label: 'OpenAI 兼容（chat / completions / embeddings）' },
              { value: 'anthropic', label: 'Anthropic Messages（/v1/messages）' },
            ]} />
          <Input label="Base Path" placeholder="留空 = 根路径（如 /chat）" value={base.basePath}
            onChange={e => setBase(b => ({ ...b, basePath: e.target.value }))} error={baseErrors.basePath}
            hint="必须以 / 开头或留空；结尾斜杠保存时自动去除" />
          <Select label="消费者鉴权" value={base.authEnabled}
            onChange={v => setBase(b => ({ ...b, authEnabled: v }))}
            options={[
              { value: 'true', label: '开启（调用需 API Key）' },
              { value: 'false', label: '关闭（免鉴权）' },
            ]} />
          {base.authEnabled === 'true' && (
            <div className="col-span-2 -mt-1.5 text-[11px] text-[#9a3412] bg-[#FFF7ED] border border-[#FED7AA] rounded-lg px-3 py-2 leading-relaxed">
              开启鉴权后，请求必须携带 <b>Authorization: Bearer &lt;key&gt;</b>；密钥在「API Keys」页创建并关联本 API。
              开启但未配置任何密钥时，<b>所有请求都会被拒绝</b>（fail-closed）。
            </div>
          )}
          <div className="col-span-2">
            <Textarea label="描述" rows={2} placeholder="这个 Model API 服务什么业务？"
              value={base.description}
              onChange={e => setBase(b => ({ ...b, description: e.target.value }))} />
          </div>
        </div>
        {/* 默认路由预览（与后端 RouterTable 端点注册一致） */}
        <div className="mt-4 rounded-lg bg-slate-50 border border-slate-100 px-3.5 py-2.5">
          <div className="text-[10px] text-slate-400 mb-1.5">该 API 将暴露的端点</div>
          <div className="flex flex-wrap gap-1.5">
            {endpoints.map(ep => (
              <span key={ep} className="font-mono text-[10px] text-slate-600 bg-white border border-slate-200 rounded px-1.5 py-0.5">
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
            <h2 className="text-[13px] font-semibold text-slate-700">公开模型与路由</h2>
            <p className="text-[11px] text-slate-400 mt-0.5">
              请求体 model 与公开模型名精确匹配；路由选择具体上游模型 = <b className="text-slate-500">改写</b> model 字段，
              选择透传 = <b className="text-slate-500">原样转发</b>；同池多路由按权重分流、失败自动切换
            </p>
          </div>
          <Button size="sm" variant="outline"
            onClick={() => setModels(list => [...list, { publicName: '', description: '', routes: [{ providerId: '', modelId: '', weight: '100' }] }])}>
            <Plus className="w-3 h-3" /> 添加公开模型
          </Button>
        </div>

        {models.length === 0 && (
          <div className="text-center py-6 text-[12px] text-slate-400 border border-dashed border-slate-200 rounded-lg">
            还没有公开模型——至少添加一个
          </div>
        )}

        {models.map((m, mi) => {
          const totalWeight = m.routes.reduce((sum, r) => sum + (Number(r.weight) || 0), 0)
          return (
            <div key={mi} className="rounded-lg border border-slate-200 bg-slate-50/50 p-3.5 space-y-3">
              <div className="flex items-start gap-2">
                <div className="w-[240px]">
                  <Input placeholder="公开模型名，如 gpt-4o" value={m.publicName}
                    onChange={e => setModel(mi, { publicName: e.target.value })} />
                </div>
                <div className="flex-1">
                  <Input placeholder="描述（可选）" value={m.description}
                    onChange={e => setModel(mi, { description: e.target.value })} />
                </div>
                <div className="flex gap-0.5 pt-0.5">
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

              <div className="space-y-2 pl-1">
                {m.routes.map((r, ri) => (
                  <div key={ri} className="flex items-start gap-2">
                    <div className="w-[190px]">
                      <Select placeholder="供应商" value={r.providerId}
                        onChange={v => setRoute(mi, ri, { providerId: v, modelId: '' })}
                        options={providerOptions} />
                    </div>
                    <div className="flex-1">
                      <Select placeholder="上游模型" value={r.modelId}
                        onChange={v => setRoute(mi, ri, { modelId: v })}
                        disabled={!r.providerId}
                        options={[
                          { value: '', label: '（透传：沿用请求模型名）' },
                          ...modelOptionsFor(r.providerId),
                        ]} />
                    </div>
                    <div className="w-[100px]">
                      <Input type="number" placeholder="权重" value={r.weight}
                        onChange={e => setRoute(mi, ri, { weight: e.target.value })} />
                    </div>
                    <div className="w-[38px] pt-2 text-[10px] text-slate-400 tabular-nums text-right">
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
          )
        })}
      </section>

      {/* Fallback 兜底链 */}
      <section className="bg-white rounded-xl border border-[#E8EDF5] shadow-sm p-5 space-y-3.5">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="text-[13px] font-semibold text-slate-700">Fallback 兜底链</h2>
            <p className="text-[11px] text-slate-400 mt-0.5">
              主路由全部失败时，按顺序逐个尝试的兜底上游（可复用主路由中的供应商）
            </p>
          </div>
          <Button size="sm" variant="outline"
            onClick={() => setFallbacks(list => [...list, { providerId: '', modelId: '' }])}>
            <Plus className="w-3 h-3" /> 添加 Fallback
          </Button>
        </div>

        {fallbacks.length === 0 && (
          <div className="text-center py-5 text-[12px] text-slate-400 border border-dashed border-slate-200 rounded-lg">
            未配置兜底链（可选）
          </div>
        )}

        {fallbacks.map((f, fi) => (
          <div key={fi} className="flex items-start gap-2">
            <div className="w-[190px]">
              <Select placeholder="供应商" value={f.providerId}
                onChange={v => setFallback(fi, { providerId: v, modelId: '' })}
                options={providerOptions} />
            </div>
            <div className="flex-1">
              <Select placeholder="上游模型" value={f.modelId}
                onChange={v => setFallback(fi, { modelId: v })}
                disabled={!f.providerId}
                options={[
                  { value: '', label: '（透传：沿用请求模型名）' },
                  ...modelOptionsFor(f.providerId),
                ]} />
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

      {/* 底部保存栏 */}
      <div className="flex justify-end gap-2 pb-2">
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
