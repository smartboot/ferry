import { useState } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { Coins, Search } from 'lucide-react'
import { errorMessage, isYamlModeError, modelsApi, providersApi } from '../api'
import type { Model } from '../api'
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

/**
 * 模型单价维护：对 models 目录（供应商 × 上游模型）配置每百万 token 的
 * 输入/输出单价与币种。单价是成本估算的输入——终态请求按
 * （终态供应商 × 终态上游模型 × usage tokens × 单价）估算金额，
 * 在首页「总消费金额」与最近请求的成本列展示。
 * 未定价的模型不参与估算（估算口径天然诚实：覆盖多少显示多少）。
 */
export function PricingPage() {
  const [providerFilter, setProviderFilter] = useState('')
  const [search, setSearch] = useState('')
  const [editing, setEditing] = useState<Model | null>(null)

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
        desc="维护上游模型的每百万 token 单价（输入 / 输出），驱动成本估算——首页总消费与最近请求的成本列"
      />

      {yamlMode && <YamlNotice />}
      {!yamlMode && (
        <InfoNotice>
          单价口径：<b>每百万 tokens</b>（与云厂商计费页一致）。成本估算按<b>终态上游模型</b>归因：
          请求实际落到的供应商 × 模型 × usage tokens × 单价；未定价模型不参与估算，
          上游未返回 usage 的请求同样不计。单价保存后<b>立即生效</b>（估算走最新快照，不影响数据面）。
          进程内累计，重启归零。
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
                已定价 {priced.length} / {data?.items.length ?? 0} 个模型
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
                  <TH className="text-right">输入单价 / 百万</TH>
                  <TH className="text-right">输出单价 / 百万</TH>
                  <TH>币种</TH>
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
                      {m.inputPrice != null ? <span className="text-slate-700">{formatPrice(m.inputPrice)}</span> : <span className="text-slate-300">未定价</span>}
                    </TD>
                    <TD className="text-right tabular-nums">
                      {m.outputPrice != null ? <span className="text-slate-700">{formatPrice(m.outputPrice)}</span> : <span className="text-slate-300">未定价</span>}
                    </TD>
                    <TD>{m.inputPrice != null ? (m.currency ?? 'CNY') : '—'}</TD>
                    <TD><StatusBadge status={m.status} /></TD>
                    <TD className="text-right">
                      <Button size="sm" variant="outline" onClick={() => setEditing(m)}>
                        {m.inputPrice != null ? '调整单价' : '定价'}
                      </Button>
                    </TD>
                  </TR>
                ))}
              </TBody>
            </Table>
          )}
        </ListCard>
      )}

      {editing && <PricingDialog model={editing} onClose={() => setEditing(null)} />}
    </div>
  )
}

/** 定价弹窗：input/output（每百万）+ 币种。清空输入 = 清除定价（退出估算）。 */
function PricingDialog({ model, onClose }: { model: Model; onClose: () => void }) {
  const toast = useToast()
  const queryClient = useQueryClient()
  const [input, setInput] = useState(model.inputPrice != null ? String(model.inputPrice) : '')
  const [output, setOutput] = useState(model.outputPrice != null ? String(model.outputPrice) : '')
  const [currency, setCurrency] = useState(model.currency ?? 'CNY')
  const [errors, setErrors] = useState<Partial<Record<'input' | 'output', string>>>({})

  const mutation = useMutation({
    mutationFn: () => modelsApi.update(model.id, {
      // 显式 null = 清除定价；字符串解析失败按 400 提示
      inputPrice: input.trim() === '' ? null : Number(input),
      outputPrice: output.trim() === '' ? null : Number(output),
      currency,
    }),
    onSuccess: () => {
      toast.success(input.trim() === ''
        ? `已清除定价：${model.providerName ?? ''} / ${model.name}`
        : `单价已保存：${model.providerName ?? ''} / ${model.name}（成本估算立即生效）`)
      queryClient.invalidateQueries({ queryKey: ['models'] })
      onClose()
    },
    onError: e => toast.error(errorMessage(e)),
  })

  const submit = () => {
    const errs: typeof errors = {}
    const parse = (v: string, label: string) => {
      if (v.trim() === '') return null
      const n = Number(v)
      if (!Number.isFinite(n) || n < 0) {
        errs[label as 'input' | 'output'] = '必须是非负数字'
        return undefined
      }
      return n
    }
    const inVal = parse(input, 'input')
    const outVal = parse(output, 'output')
    if (inVal === undefined && input.trim() !== '') { setErrors(errs); return }
    if (outVal === undefined && output.trim() !== '') { setErrors(errs); return }
    if (inVal != null && outVal == null || inVal == null && outVal != null) {
      // 允许只配一个？后端逐列存 null——但估算要求两者都有。提示对齐口径。
      setErrors({
        input: '输入与输出单价需同时配置（估算公式两者都用）',
      })
      return
    }
    setErrors({})
    mutation.mutate()
  }

  return (
    <Dialog open onOpenChange={v => { if (!v && !mutation.isPending) onClose() }}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>定价：{model.providerName ?? ''} / {model.name}</DialogTitle>
        </DialogHeader>
        <div className="px-6 py-4 space-y-3">
          <Input
            label={`输入单价（每百万 tokens，${currency}）`}
            placeholder="如 2.5"
            value={input}
            error={errors.input}
            hint="prompt tokens 的单价"
            onChange={e => setInput(e.target.value)}
            inputMode="decimal"
          />
          <Input
            label={`输出单价（每百万 tokens，${currency}）`}
            placeholder="如 10"
            value={output}
            error={errors.output}
            hint="completion tokens 的单价"
            onChange={e => setOutput(e.target.value)}
            inputMode="decimal"
          />
          <div className="w-[140px]">
            <Select
              label="币种"
              value={currency}
              onChange={setCurrency}
              options={[
                { value: 'CNY', label: 'CNY 人民币' },
                { value: 'USD', label: 'USD 美元' },
              ]}
            />
          </div>
          <p className="text-[11px] leading-relaxed text-slate-400">
            两个输入都留空 = 清除定价，该模型退出成本估算。单价保存后即时生效（估算旁路，
            不影响数据面转发）。
          </p>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={mutation.isPending}>取消</Button>
          <Button onClick={submit} loading={mutation.isPending}>
            {input.trim() === '' ? '清除定价' : '保存单价'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function formatPrice(v: number): string {
  // 去掉多余尾零：2.5、10、0.8
  return String(Number(v.toFixed(6)))
}
