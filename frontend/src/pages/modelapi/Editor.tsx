import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Plus, ChevronUp, ChevronDown, ChevronRight, Trash2, X } from 'lucide-react'
import { cn } from '../../lib/utils'
import { RequestError, modelApisApi, providersApi, modelsApi } from '../../api'
import type { ModelApi, ModelApiInput } from '../../api'
import { Button } from '../../components/ui/Button'
import { Input } from '../../components/ui/Input'
import { Select } from '../../components/ui/Select'
import { Textarea } from '../../components/ui/Textarea'
import { useToast } from '../../components/ui/Toast'
import { UpstreamModelInput } from '../../components/UpstreamModelInput'
import { ToggleGroup } from '../../components/ui/ToggleGroup'
import { Switch } from '../../components/ui/Switch'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../../components/ui/AlertDialog'

/** 协议对应的默认路由（与后端 RouterTable 的端点注册一致） */
export const PROTOCOL_ENDPOINTS: Record<string, string[]> = {
  openai: ['/v1/chat/completions', '/v1/completions', '/v1/embeddings', '/v1/models'],
  anthropic: ['/v1/messages', '/v1/models'],
}

/** 与后端 ModelApiConfig.normalize 同一口径："/" 归一为根路径空串，去尾斜杠 */
export function normalizeBasePath(value: string): string {
  const t = value.trim()
  if (!t || t === '/') return ''
  return t.replace(/\/+$/, '')
}

// ---------------------------------------------------------------------------
// 模型 API 编辑器（右侧工作区原地编辑的整页表单）：唯一编辑入口——保存语义是
// 整体提交（PUT 整体替换 models + fallbacks），所有校验集中在这里。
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

export function ModelApiEditor({ source, onClose, onCreated }: {
  source: ModelApi | null
  onClose: () => void
  /** 创建成功后回传新条目（宿主据此选中并落到详情工作区）；编辑成功仍走 onClose */
  onCreated?: (created: ModelApi) => void
}) {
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
    onSuccess: (result) => {
      toast.success(isEdit ? `模型 API 已更新：${base.name.trim()}` : `模型 API 创建成功：${base.name.trim()}`)
      queryClient.invalidateQueries({ queryKey: ['model-apis'] })
      if (isEdit || !onCreated) onClose()
      else onCreated(result)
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
      {/* 标题行：X 关闭同样走 requestClose（dirty 守卫生效） */}
      <div className="shrink-0 flex items-center justify-between gap-4 px-5 py-4 border-b border-[#E8EDF5]">
        <h2 className="text-title font-semibold text-slate-800">
          {isEdit && source ? `编辑模型 API · ${source.name}` : '创建模型 API'}
        </h2>
        <button type="button"
          className="shrink-0 rounded-md p-1 text-slate-400 hover:text-slate-600 hover:bg-slate-100 focus:outline-none focus:ring-2 focus:ring-[#4F46E5]/40 transition-colors"
          onClick={requestClose} title="关闭" disabled={mutation.isPending}>
          <X className="h-4 w-4" />
        </button>
      </div>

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
            onChange={isEdit ? undefined : e => setBase(b => ({ ...b, name: e.target.value }))}
            disabled={isEdit} error={baseErrors.name}
            hint={isEdit ? '创建后不可更改' : '英文、数字、下划线、中划线'} />
          <ToggleGroup label="对外协议" value={base.protocol}
            onChange={isEdit ? undefined : v => setBase(b => ({ ...b, protocol: v }))}
            disabled={isEdit}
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

      {/* 吸底操作栏：工作区滚动区下方固定 */}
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
