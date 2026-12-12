import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Coins, Search, Plus, Pencil, Trash2, History, Clock, CircleDot } from 'lucide-react'
import { errorMessage, isYamlModeError, modelsApi, providersApi } from '../api'
import type { Model, ModelPrice } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'
import { Select } from '../components/ui/Select'
import { Table, THead, TBody, TR, TH, TD } from '../components/ui/Table'
import { TableSkeleton } from '../components/ui/Skeleton'
import { useToast } from '../components/ui/Toast'
import { PageHeader, ListCard, EmptyState, ErrorState, YamlNotice, InfoNotice } from '../components/list'
import { StatusBadge } from '../components/badges'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '../components/ui/Dialog'
import {
  AlertDialog, AlertDialogContent, AlertDialogHeader, AlertDialogTitle,
  AlertDialogDescription, AlertDialogFooter, AlertDialogCancel, AlertDialogAction,
} from '../components/ui/AlertDialog'

/** 区间状态（按当前时刻判定） */
function priceState(p: ModelPrice): 'current' | 'future' | 'past' {
  const now = Date.now()
  const from = new Date(p.effectiveFrom).getTime()
  const to = p.effectiveTo ? new Date(p.effectiveTo).getTime() : Infinity
  if (now < from) return 'future'
  if (now >= to) return 'past'
  return 'current'
}

/** 本地时间 → ISO-8601 带本地时区（datetime-local 输入的提交口径） */
function toIsoWithZone(local: string): string {
  return local ? new Date(local).toISOString() : ''
}

/** ISO → datetime-local 控件初值 */
function toLocalInput(iso: string | null): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/**
 * 模型单价维护（版本化定价）：对 models 目录（供应商 × 上游模型）维护
 * 带生效时间区间的单价版本——输入/输出/缓存写入/缓存读取（每百万 token）+ 币种。
 * 成本估算按请求发生时刻落在的区间取价：历史按当时价记账，
 * 预录入的未来调价到点自动生效。缓存单价未配置时缓存 token 按输入单价估算。
 */
export function PricingPage() {
  const [providerFilter, setProviderFilter] = useState('')
  const [search, setSearch] = useState('')
  const [managing, setManaging] = useState<Model | null>(null)

  const { data, isLoading, error } = useQuery({
    queryKey: ['models'],
    queryFn: () => modelsApi.list(),
  })
  const { data: providersData } = useQuery({
    queryKey: ['providers'],
    queryFn: () => providersApi.list(),
    retry: false,
  })

  const yamlMode = isYamlModeError(error)
  const items = (data?.items ?? [])
    .filter(m => !providerFilter || String(m.providerId) === providerFilter)
    .filter(m => {
      if (!search.trim()) return true
      const q = search.trim().toLowerCase()
      return m.name.toLowerCase().includes(q)
        || (m.providerName ?? '').toLowerCase().includes(q)
    })
  const priced = (data?.items ?? []).filter(m => m.inputPrice != null && m.outputPrice != null)

  return (
    <div className="space-y-4">
      <PageHeader
        title="模型单价"
        desc="维护上游模型的每百万 token 单价与生效时间区间，驱动成本估算（首页总消费与最近请求成本列）"
      />

      {yamlMode && <YamlNotice />}
      {!yamlMode && (
        <InfoNotice>
          单价口径：<b>每百万 tokens</b>，含四档——输入（非缓存）、输出、<b>缓存写入</b>（Anthropic cache creation）、
          <b>缓存读取</b>（OpenAI cached / Anthropic cache read）；缓存单价未配置时缓存 token 按输入单价估算。
          价格<b>带生效区间</b>：历史请求按发生时刻的价格记账，未来调价可提前录入、到点自动生效。
          成本估算按终态上游模型归因，未定价模型不参与；进程内累计，重启归零。
        </InfoNotice>
      )}

      {!yamlMode && (
        <ListCard
          toolbar={
            <>
              <div className="w-[180px]">
                <Select
                  placeholder="全部供应商"
                  value={providerFilter}
                  onChange={setProviderFilter}
                  options={(providersData?.items ?? [])
                    .filter(p => p.id != null)
                    .map(p => ({ value: String(p.id), label: p.name }))}
                />
              </div>
              <div className="w-[240px] relative">
                <Search className="w-4 h-4 text-slate-400 absolute left-3 top-1/2 -translate-y-1/2" />
                <Input placeholder="搜索模型 / 供应商…" value={search}
                  onChange={e => setSearch(e.target.value)} className="pl-9" />
              </div>
              <div className="flex-1" />
              <span className="text-[11px] text-slate-400">
                当前已定价 {priced.length} / {data?.items.length ?? 0} 个模型
              </span>
            </>
          }
        >
          {isLoading ? (
            <TableSkeleton rows={6} cols={6} />
          ) : error ? (
            <ErrorState message={errorMessage(error)} />
          ) : !items.length ? (
            <EmptyState
              icon={Coins}
              title="目录暂无模型"
              hint="在「Model API」的路由里填写上游模型名后，目录条目会自动创建，即可在此定价"
            />
          ) : (
            <Table>
              <THead>
                <TR className="hover:bg-transparent">
                  <TH>供应商</TH>
                  <TH>上游模型</TH>
                  <TH className="text-right">输入 / 输出（百万）</TH>
                  <TH className="text-right">缓存写 / 读（百万）</TH>
                  <TH>币种</TH>
                  <TH className="text-right">版本</TH>
                  <TH>状态</TH>
                  <TH className="text-right">操作</TH>
                </TR>
              </THead>
              <TBody>
                {items.map(m => (
                  <TR key={m.id}>
                    <TD><span className="text-slate-700">{m.providerName ?? m.providerId}</span></TD>
                    <TD><span className="font-medium text-slate-800">{m.name}</span></TD>
                    <TD className="text-right tabular-nums">
                      {m.inputPrice != null && m.outputPrice != null
                        ? <span className="text-slate-700">{formatPrice(m.inputPrice)} / {formatPrice(m.outputPrice)}</span>
                        : <span className="text-slate-300">未定价</span>}
                    </TD>
                    <TD className="text-right tabular-nums">
                      {m.inputPrice != null && (m.cacheWritePrice != null || m.cacheReadPrice != null)
                        ? <span className="text-slate-700">{m.cacheWritePrice != null ? formatPrice(m.cacheWritePrice) : '同输入'} / {m.cacheReadPrice != null ? formatPrice(m.cacheReadPrice) : '同输入'}</span>
                        : <span className="text-slate-300">—</span>}
                    </TD>
                    <TD>{m.inputPrice != null ? (m.currency ?? 'CNY') : '—'}</TD>
                    <TD className="text-right tabular-nums">
                      {m.priceVersions ? <span className="text-slate-500">{m.priceVersions} 个区间</span> : '—'}
                    </TD>
                    <TD><StatusBadge status={m.status} /></TD>
                    <TD className="text-right">
                      <Button size="sm" variant="outline" onClick={() => setManaging(m)}>
                        {m.inputPrice != null || m.priceVersions ? '价格管理' : '定价'}
                      </Button>
                    </TD>
                  </TR>
                ))}
              </TBody>
            </Table>
          )}
        </ListCard>
      )}

      {managing && <PriceVersionsDialog model={managing} onClose={() => setManaging(null)} />}
    </div>
  )
}

// ---------------------------------------------------------------------------
// 区间列表（一个模型的全部价格版本：当前 / 未来 / 历史）
// ---------------------------------------------------------------------------

function PriceVersionsDialog({ model, onClose }: { model: Model; onClose: () => void }) {
  const queryClient = useQueryClient()
  const [editing, setEditing] = useState<ModelPrice | 'new' | null>(null)
  const [deleting, setDeleting] = useState<ModelPrice | null>(null)

  const { data, isLoading } = useQuery({
    queryKey: ['model-prices', model.id],
    queryFn: () => modelsApi.prices(model.id),
  })

  const invalidate = () => {
    queryClient.invalidateQueries({ queryKey: ['model-prices', model.id] })
    queryClient.invalidateQueries({ queryKey: ['models'] })
  }

  const deleteMutation = useMutation({
    mutationFn: (p: ModelPrice) => modelsApi.removePrice(p.id),
    onSuccess: () => {
      invalidate()
      setDeleting(null)
    },
    onError: () => {
      // 删除失败（区间已不存在等）在确认弹窗内联展示
    },
  })

  const prices = data?.items ?? []

  return (
    <Dialog open onOpenChange={v => { if (!v && !editing && !deleting) onClose() }}>
      <DialogContent className="max-w-3xl">
        <DialogHeader>
          <DialogTitle>价格管理：{model.providerName ?? ''} / {model.name}</DialogTitle>
        </DialogHeader>
        <div className="px-6 py-4">
          {isLoading ? (
            <div className="py-8 text-center text-[12px] text-slate-400">加载中…</div>
          ) : !prices.length ? (
            <div className="text-center py-8">
              <div className="text-[13px] text-slate-400 mb-3">尚无价格版本</div>
              <Button size="sm" onClick={() => setEditing('new')}>
                <Plus className="w-3.5 h-3.5" /> 创建首个单价区间
              </Button>
            </div>
          ) : (
            <>
              <div className="flex justify-end mb-2">
                <Button size="sm" onClick={() => setEditing('new')}>
                  <Plus className="w-3.5 h-3.5" /> 新增区间
                </Button>
              </div>
              <Table>
                <THead>
                  <TR className="hover:bg-transparent">
                    <TH>生效区间</TH>
                    <TH>状态</TH>
                    <TH className="text-right">输入 / 输出</TH>
                    <TH className="text-right">缓存写 / 读</TH>
                    <TH>币种</TH>
                    <TH className="text-right">操作</TH>
                  </TR>
                </THead>
                <TBody>
                  {prices.map(p => {
                    const state = priceState(p)
                    return (
                      <TR key={p.id} className={state === 'past' ? 'opacity-50' : ''}>
                        <TD>
                          <div className="tabular-nums text-[11px] leading-snug">
                            <div>{fmtRange(p.effectiveFrom)} 起</div>
                            <div className="text-slate-400">{p.effectiveTo ? `至 ${fmtRange(p.effectiveTo)}` : '（开放，直到被新区间顶替）'}</div>
                          </div>
                        </TD>
                        <TD>
                          <span className={`inline-flex items-center gap-1 text-[11px] font-medium ${state === 'current' ? 'text-[#24B47E]' : state === 'future' ? 'text-[#F5A623]' : 'text-slate-400'}`}>
                            {state === 'current' && <CircleDot className="w-3 h-3" />}
                            {state === 'future' && <Clock className="w-3 h-3" />}
                            {state === 'past' && <History className="w-3 h-3" />}
                            {state === 'current' ? '生效中' : state === 'future' ? '待生效' : '历史'}
                          </span>
                        </TD>
                        <TD className="text-right tabular-nums">
                          {p.inputPrice != null && p.outputPrice != null
                            ? `${formatPrice(p.inputPrice)} / ${formatPrice(p.outputPrice)}`
                            : <span className="text-slate-300">未定价</span>}
                        </TD>
                        <TD className="text-right tabular-nums text-slate-500">
                          {p.cacheWritePrice != null ? formatPrice(p.cacheWritePrice) : '同输入'} / {p.cacheReadPrice != null ? formatPrice(p.cacheReadPrice) : '同输入'}
                        </TD>
                        <TD>{p.currency}</TD>
                        <TD className="text-right">
                          <div className="flex justify-end gap-1">
                            <Button size="icon" variant="ghost" className="h-7 w-7" onClick={() => setEditing(p)} title="编辑">
                              <Pencil className="w-3.5 h-3.5" />
                            </Button>
                            <Button size="icon" variant="ghost" className="h-7 w-7 text-red-400 hover:text-red-500" onClick={() => setDeleting(p)} title="删除">
                              <Trash2 className="w-3.5 h-3.5" />
                            </Button>
                          </div>
                        </TD>
                      </TR>
                    )
                  })}
                </TBody>
              </Table>
              <p className="text-[10px] text-slate-400 mt-3 leading-relaxed">
                估算用<b>请求发生时刻</b>落在的区间取价——历史请求不受后续调价影响；未来区间到点自动生效。
              </p>
            </>
          )}
        </div>

        {editing && (
          <PriceEditDialog
            model={model}
            source={editing === 'new' ? null : editing}
            onDone={invalidate}
            onClose={() => setEditing(null)}
          />
        )}

        <AlertDialog open={deleting != null} onOpenChange={v => { if (!v) setDeleting(null) }}>
          <AlertDialogContent>
            <AlertDialogHeader>
              <AlertDialogTitle>删除该单价区间？</AlertDialogTitle>
              <AlertDialogDescription>
                删除后该时段的估算立即停止（已记账的历史金额不变）。{deleting && (
                  <span className="block mt-1">{fmtRange(deleting.effectiveFrom)} 起{deleting.effectiveTo ? ` 至 ${fmtRange(deleting.effectiveTo)}` : '（开放）'}</span>
                )}
              </AlertDialogDescription>
            </AlertDialogHeader>
            <AlertDialogFooter>
              <AlertDialogCancel disabled={deleteMutation.isPending}>取消</AlertDialogCancel>
              <AlertDialogAction disabled={deleteMutation.isPending}
                onClick={e => { e.preventDefault(); if (deleting) deleteMutation.mutate(deleting) }}>
                {deleteMutation.isPending ? '删除中…' : '删除'}
              </AlertDialogAction>
            </AlertDialogFooter>
          </AlertDialogContent>
        </AlertDialog>
      </DialogContent>
    </Dialog>
  )
}

// ---------------------------------------------------------------------------
// 区间编辑 / 新建
// ---------------------------------------------------------------------------

function PriceEditDialog({ model, source, onDone, onClose }: {
  model: Model
  source: ModelPrice | null
  onDone: () => void
  onClose: () => void
}) {
  const toast = useToast()
  const isEdit = source != null
  const now = toLocalInput(new Date().toISOString())

  const [input, setInput] = useState(source?.inputPrice != null ? String(source.inputPrice) : '')
  const [output, setOutput] = useState(source?.outputPrice != null ? String(source.outputPrice) : '')
  const [cacheWrite, setCacheWrite] = useState(source?.cacheWritePrice != null ? String(source.cacheWritePrice) : '')
  const [cacheRead, setCacheRead] = useState(source?.cacheReadPrice != null ? String(source.cacheReadPrice) : '')
  const [currency, setCurrency] = useState(source?.currency ?? 'CNY')
  const [from, setFrom] = useState(source ? toLocalInput(source.effectiveFrom) : now)
  const [to, setTo] = useState(source ? toLocalInput(source.effectiveTo) : '')
  const [errors, setErrors] = useState<Partial<Record<'input' | 'output' | 'from' | 'to' | 'server', string>>>({})

  const mutation = useMutation({
    mutationFn: (body: Parameters<typeof modelsApi.createPrice>[1]) =>
      isEdit && source ? modelsApi.updatePrice(source.id, body) : modelsApi.createPrice(model.id, body),
    onSuccess: () => {
      toast.success(isEdit ? '单价区间已更新，估算立即生效' : '单价区间已创建，估算立即生效')
      onDone()
      onClose()
    },
    onError: e => setErrors({ server: errorMessage(e) }),
  })

  const submit = () => {
    const errs: typeof errors = {}
    const num = (v: string, label: 'input' | 'output'): number | null | undefined => {
      if (v.trim() === '') return null
      const n = Number(v)
      if (!Number.isFinite(n) || n < 0) {
        errs[label] = '必须是非负数字'
        return undefined
      }
      return n
    }
    const inVal = num(input, 'input')
    const outVal = num(output, 'output')
    const writeVal = num(cacheWrite, 'input')
    const readVal = num(cacheRead, 'input')
    if (inVal === undefined || outVal === undefined) { setErrors(errs); return }
    if (inVal == null && outVal == null) {
      errs.input = '输入与输出单价需同时配置（未定价区间无意义）'
      setErrors(errs)
      return
    }
    if (writeVal === undefined || readVal === undefined) { setErrors(errs); return }
    if (!from) {
      errs.from = '生效起点必填'
      setErrors(errs)
      return
    }
    if (to && new Date(to) <= new Date(from)) {
      errs.to = '终点必须晚于起点'
      setErrors(errs)
      return
    }
    setErrors({})
    mutation.mutate({
      inputPrice: inVal,
      outputPrice: outVal,
      cacheWritePrice: writeVal ?? null,
      cacheReadPrice: readVal ?? null,
      currency,
      effectiveFrom: toIsoWithZone(from),
      effectiveTo: to.trim() === '' ? null : toIsoWithZone(to),
    })
  }

  return (
    <Dialog open onOpenChange={v => { if (!v && !mutation.isPending) onClose() }}>
      <DialogContent className="max-w-lg">
        <DialogHeader>
          <DialogTitle>{isEdit ? '编辑单价区间' : '新增单价区间'} · {model.name}</DialogTitle>
        </DialogHeader>
        <div className="px-6 py-4 space-y-3">
          <div className="grid grid-cols-2 gap-3">
            <Input label={`输入单价 / 百万（${currency}）`} placeholder="如 2.5" value={input}
              error={errors.input} onChange={e => setInput(e.target.value)} inputMode="decimal" />
            <Input label={`输出单价 / 百万（${currency}）`} placeholder="如 10" value={output}
              error={errors.output} onChange={e => setOutput(e.target.value)} inputMode="decimal" />
            <Input label="缓存写入单价（可选）" placeholder="留空 = 按输入价估算" value={cacheWrite}
              onChange={e => setCacheWrite(e.target.value)} inputMode="decimal" />
            <Input label="缓存读取单价（可选）" placeholder="留空 = 按输入价估算" value={cacheRead}
              onChange={e => setCacheRead(e.target.value)} inputMode="decimal" />
          </div>
          <div className="grid grid-cols-3 gap-3">
            <Input label="生效起点" type="datetime-local" value={from} error={errors.from}
              onChange={e => setFrom(e.target.value)} />
            <Input label="生效终点（可选）" type="datetime-local" value={to} error={errors.to}
              hint="留空 = 开放区间" onChange={e => setTo(e.target.value)} />
            <div>
              <Select label="币种" value={currency} onChange={setCurrency}
                options={[{ value: 'CNY', label: 'CNY 人民币' }, { value: 'USD', label: 'USD 美元' }]} />
            </div>
          </div>
          <p className="text-[11px] leading-relaxed text-slate-400">
            未来的调价把起点设为生效日即可——到点自动切换，历史请求仍按当时价格记账。
            同一模型的区间不可重叠。缓存单价留空时，缓存 token 按输入单价估算。
          </p>
          {errors.server && (
            <div className="text-[11px] text-red-600 bg-red-50 border border-red-100 rounded-lg px-3 py-2">
              {errors.server}
            </div>
          )}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>{isEdit ? '保存' : '创建'}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function formatPrice(v: number): string {
  return String(Number(v.toFixed(6)))
}

function fmtRange(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}
