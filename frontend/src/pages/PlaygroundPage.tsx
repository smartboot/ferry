import { useState } from 'react'
import {
  FlaskConical, Info, AlertTriangle,
  ArrowRight, RotateCcw, Send, Loader2,
} from 'lucide-react'
import { Button } from '../components/ui/Button'
import { Select } from '../components/ui/Select'
import { Badge } from '../components/ui/Badge'
import { PageHeader, InfoNotice } from '../components/list'
import { CopyButton } from '../components/CopyButton'

/* =========================================================
   演示数据(与 docs/prototype/playground.html 同步,仅形态验证)
   ========================================================= */

const MODEL_CANDS: Record<string, { service: string; model: string; weight: number }[]> = {
  'gpt-4o': [
    { service: 'openai-main',       model: 'gpt-4o-2024-08-06', weight: 70 },
    { service: 'azure-openai-east', model: 'gpt4o',             weight: 30 },
  ],
  'deepseek-v3': [
    { service: 'deepseek-main',  model: 'deepseek-chat',    weight: 80 },
    { service: 'vllm-internal',  model: 'deepseek-v3-32b',  weight: 20 },
  ],
  'claude-sonnet': [
    { service: 'anthropic-main', model: 'claude-sonnet-4-5', weight: 100 },
  ],
  'qwen-max': [
    { service: 'qwen-main',   model: 'qwen-max-latest', weight: 60 },
    { service: 'qwen-backup', model: 'qwen2.5-72b',     weight: 40 },
  ],
}

type ScenarioStep = { label: string; ms: number; status?: number; fail?: string; firstByte?: number }
type Scenario = { steps: ScenarioStep[]; planMs: number; total: {
  durationMs: number; firstByteMs: number | null;
  prompt: number | null; completion: number | null;
  cacheRead: number; cost: number | null; currency: string | null;
}; note?: { type: 'info' | 'bad'; text: string } }

const SCENARIOS: Record<string, Scenario> = {
  'gpt-4o': {
    planMs: 1,
    steps: [
      { label: '尝试 #1 · openai-main', ms: 385, status: 401, fail: '上游 401:API Key 已失效' },
      { label: '尝试 #2 · azure-openai-east (fallback)', ms: 1240, status: 200, firstByte: 243 },
    ],
    total: { durationMs: 1631, firstByteMs: 636, prompt: 18, completion: 42, cacheRead: 0, cost: 0.00069, currency: 'USD' },
  },
  'deepseek-v3': {
    planMs: 1,
    steps: [
      { label: '尝试 #1 · deepseek-main', ms: 1580, status: 200, firstByte: 298 },
    ],
    total: { durationMs: 1585, firstByteMs: 301, prompt: 18, completion: 88, cacheRead: 0, cost: 0.00013, currency: 'CNY' },
  },
  'claude-sonnet': {
    planMs: 1,
    steps: [
      { label: '尝试 #1 · anthropic-main', ms: 990, status: 200, firstByte: 187 },
    ],
    total: { durationMs: 995, firstByteMs: 190, prompt: 0, completion: 40, cacheRead: 1024, cost: 0.00071, currency: 'USD' },
    note: { type: 'info', text: '命中上游缓存 1,024 tokens,按缓存读取价计费(约为基础价的 10%)。' },
  },
  'qwen-max': {
    planMs: 1,
    steps: [
      { label: '尝试 #1 · qwen-main', ms: 508, status: 503, fail: '上游 503:服务过载' },
      { label: '尝试 #2 · qwen-backup (fallback)', ms: 462, status: 500, fail: '上游 500:内部错误' },
    ],
    total: { durationMs: 974, firstByteMs: null, prompt: 18, completion: 0, cacheRead: 0, cost: null, currency: null },
    note: { type: 'bad', text: '全部候选失败。错误体为 OpenAI 规范形状,SDK 可直接解析。' },
  },
}

type ResponseShape = { content: string; model: string; service: string; prompt: number; completion: number; cacheRead?: number }
const RESPONSES: Record<string, ResponseShape> = {
  'gpt-4o':        { content: 'Ferry(智渡)是面向 Java 中台的 AI 网关:统一收口各业务系统的模型调用,负责模型路由、上游切换与失败降级。', model: 'gpt-4o-2024-08-06', service: 'azure-openai-east', prompt: 18, completion: 42 },
  'deepseek-v3':   { content: 'Ferry 是一个用 Java 写的 AI 网关,专注模型调用收口这一层:业务把 base_url 指向它,路由、fallback、用量统计都交给中台。', model: 'deepseek-chat', service: 'deepseek-main', prompt: 18, completion: 88 },
  'claude-sonnet': { content: 'Ferry · 智渡——把请求,渡到对的模型。它是企业中台的模型调用收口层,以单 JAR 形态交付。', model: 'claude-sonnet-4-5', service: 'anthropic-main', prompt: 0, completion: 40, cacheRead: 1024 },
}

const HEADERS: Record<string, string> = {
  'gpt-4o':        'x-ferry-api: openai-completions\nx-ferry-model: gpt-4o\nx-ferry-service: azure-openai-east\nx-ferry-upstream-model: gpt4o\nx-ferry-attempts: 2\nx-request-id: req_8f2ab41c\ncontent-type: application/json',
  'deepseek-v3':   'x-ferry-api: openai-completions\nx-ferry-model: deepseek-v3\nx-ferry-service: deepseek-main\nx-ferry-attempts: 1\nx-request-id: req_3c19d07e\ncontent-type: application/json',
  'claude-sonnet': 'x-ferry-api: anthropic-messages\nx-ferry-model: claude-sonnet\nx-ferry-service: anthropic-main\nx-ferry-attempts: 1\nx-request-id: req_71bb93f4\nanthropic-version: 2023-06-01\ncontent-type: application/json',
  'qwen-max':      'x-ferry-api: openai-completions\nx-ferry-model: qwen-max\nx-ferry-attempts: 2\nx-request-id: req_a4472b0d\ncontent-type: application/json',
}

const MODELS: { value: string; label: string; api: string }[] = [
  { value: 'gpt-4o',        label: 'gpt-4o',        api: 'openai' },
  { value: 'deepseek-v3',   label: 'deepseek-v3',   api: 'openai' },
  { value: 'claude-sonnet', label: 'claude-sonnet', api: 'anthropic' },
  { value: 'qwen-max',      label: 'qwen-max',      api: 'openai' },
]
const KEYS: { value: string; label: string }[] = [
  { value: 'crm-prod',   label: 'crm-prod · a3f…c21' },
  { value: 'risk-engine',label: 'risk-engine · 7b9…4de' },
  { value: '',           label: '(不带 Key · 预期 401)' },
]

/* ========================================================= */

type StageState = 'idle' | 'doing' | 'done' | 'fail'
type ViewKind = 'content' | 'raw' | 'sse' | 'headers'

interface Stage { label: string; state: StageState; ms?: number }

export function PlaygroundPage() {
  const [model, setModel] = useState('gpt-4o')
  const [key, setKey] = useState('crm-prod')
  const [stream, setStream] = useState(false)
  const [sending, setSending] = useState(false)
  const [result, setResult] = useState<Scenario | null>(null)
  const [respView, setRespView] = useState<ViewKind>('content')
  const [snippetKind, setSnippetKind] = useState<'curl' | 'java' | 'python'>('curl')

  const modelInfo = MODELS.find(m => m.value === model) ?? MODELS[0]
  const pathHint = modelInfo.api === 'openai' ? 'POST /v1/chat/completions' : 'POST /v1/messages'
  const cands = MODEL_CANDS[model] ?? []
  const totalWeight = cands.reduce((s, c) => s + c.weight, 0)

  const handleSend = () => {
    if (sending) return
    setSending(true)
    setResult(null)
    // 演示:分阶段动画,再一次性渲染结果
    const scenario = key === ''
      ? { steps: [{ label: '网关鉴权失败 · Authorization 缺失', ms: 2, status: 401 }],
          planMs: 0,
          total: { durationMs: 2, firstByteMs: null, prompt: null, completion: null, cacheRead: 0, cost: null, currency: null },
          note: { type: 'bad' as const, text: '未携带消费 Key。数据面 401 错误体同样遵循 OpenAI 规范形状:{"error":{"message":"Missing Authorization","type":"invalid_request_error"}}' },
        }
      : (SCENARIOS[model] ?? SCENARIOS['gpt-4o'])
    setTimeout(() => { setResult(scenario); setSending(false) }, 1100)
  }

  const snippetText = buildSnippet(snippetKind, model, key)

  const finalStatus = result ? (result.steps[result.steps.length - 1].status ?? 401) : null
  const failHops = result?.steps.filter(s => s.status != null && s.status >= 400).length ?? 0

  return (
    <div className="space-y-4">
      <PageHeader
        title="试调用"
        desc="通过 Ferry 发送一条测试请求,验证路由、上游与响应。业务接入方也可凭消费 Key 在此自助联调。"
        actions={
          <div className="flex items-center gap-2">
            <Badge variant="warning">演示数据</Badge>
          </div>
        }
      />
      <InfoNotice>
        本页面数据与交互均为演示,不请求后端接口;用于验证「试调用」旅程的完整交互形态。
        数据面接入后可把 <code className="mono bg-slate-100 px-1 rounded">send</code> 阶段替换为真实 <code className="mono bg-slate-100 px-1 rounded">fetch</code>,瀑布由 <code className="mono bg-slate-100 px-1 rounded">x-ferry-attempts</code> / <code className="mono bg-slate-100 px-1 rounded">x-ferry-service</code> 等响应头还原。
      </InfoNotice>

      <div className="grid grid-cols-1 lg:grid-cols-[400px_minmax(0,1fr)] gap-4">
        {/* ---- 左列 ---- */}
        <div className="space-y-4">
          <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm p-5 space-y-4">
            <h3 className="text-[15px] font-semibold m-0">请求</h3>

            <Select
              label="入口 · Model API"
              options={[
                { value: 'openai',    label: 'openai-completions · OpenAI 协议' },
                { value: 'anthropic', label: 'anthropic-messages · Anthropic 协议' },
              ]}
              value={modelInfo.api}
              onChange={(v) => {
                const m = MODELS.find(x => x.api === v)
                if (m) setModel(m.value)
              }}
            />
            <div className="text-[11px] text-slate-400 mono -mt-3">{pathHint}</div>

            <Select
              label="模型(公开名)"
              options={MODELS.map(m => ({ value: m.value, label: m.label }))}
              value={model}
              onChange={setModel}
            />
            <div className="text-[11px] text-slate-400 -mt-3">
              {cands.length} 个候选:{cands.map(c => c.service).join(' → ')}
            </div>

            <Select
              label="消费 Key"
              options={KEYS}
              value={key}
              onChange={setKey}
            />

            <div>
              <label className="block text-[12px] font-medium text-slate-700 mb-1.5">消息</label>
              <textarea
                className="w-full h-24 rounded-lg border border-[#E8EDF5] px-3 py-2 text-[13px] focus:outline-none focus:ring-2 focus:ring-[#3478F6]/20 focus:border-[#3478F6] resize-y"
                defaultValue="用一句话介绍 Ferry 是什么。"
              />
            </div>

            <div className="grid grid-cols-2 gap-3">
              <div>
                <label className="block text-[12px] font-medium text-slate-700 mb-1.5">max_tokens</label>
                <input type="number" defaultValue={512}
                  className="w-full h-8 rounded-lg border border-[#E8EDF5] px-3 text-[12px] focus:outline-none focus:ring-2 focus:ring-[#3478F6]/20 focus:border-[#3478F6]"/>
              </div>
              <div>
                <label className="block text-[12px] font-medium text-slate-700 mb-1.5">temperature</label>
                <input type="number" defaultValue={0.7} step={0.1}
                  className="w-full h-8 rounded-lg border border-[#E8EDF5] px-3 text-[12px] focus:outline-none focus:ring-2 focus:ring-[#3478F6]/20 focus:border-[#3478F6]"/>
              </div>
            </div>

            <label className="flex items-center gap-3 cursor-pointer">
              <div className="relative w-9 h-5">
                <input type="checkbox" className="sr-only peer" checked={stream} onChange={e => setStream(e.target.checked)} />
                <div className="absolute inset-0 rounded-full bg-slate-300 transition-colors peer-checked:bg-[#3478F6]" />
                <div className="absolute top-0.5 left-0.5 w-4 h-4 rounded-full bg-white shadow transition-transform peer-checked:translate-x-4" />
              </div>
              <span className="text-[13px]">流式返回 (stream)</span>
              <span className="text-[11px] text-slate-400 ml-auto">{stream ? 'SSE 模式' : 'JSON 模式'}</span>
            </label>

            <div className="flex gap-2">
              <Button className="flex-1" onClick={handleSend} disabled={sending}>
                {sending ? <><Loader2 className="w-3.5 h-3.5 animate-spin" /> 发送中…</> : <><Send className="w-3.5 h-3.5" /> 发送请求</>}
              </Button>
              <Button variant="outline" onClick={() => { setResult(null) }}>
                <RotateCcw className="w-3.5 h-3.5" />
              </Button>
            </div>
          </div>

          {/* 路由预览 */}
          <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm p-5">
            <h3 className="text-[15px] font-semibold m-0 mb-1">路由预览</h3>
            <p className="text-[12px] text-slate-500 mb-3">RoutePlanner 将该请求解析为有序候选链(与真实转发一致)</p>
            <div className="space-y-2">
              {cands.map((c, i) => (
                <div key={c.service}>
                  {i > 0 && (
                    <div className="flex items-center gap-2 text-[11px] text-slate-400 py-1">
                      <ArrowRight className="w-3 h-3" rotate={90} /> 失败降级
                    </div>
                  )}
                  <div className="flex items-center gap-3 rounded-lg border border-[#E8EDF5] bg-slate-50 px-3 py-2.5">
                    <div className="w-6 h-6 rounded-full bg-[#3478F6] text-white text-[11px] font-semibold flex items-center justify-center shrink-0">
                      {i + 1}
                    </div>
                    <div className="flex-1 min-w-0">
                      <div className="text-[13px] font-semibold mono">{c.service}</div>
                      <div className="text-[11px] text-slate-400 mono">上游模型 {c.model}</div>
                    </div>
                    <div className="text-[11px] text-slate-500">权重 {Math.round(c.weight / totalWeight * 100)}%</div>
                  </div>
                </div>
              ))}
              <div className="text-center text-[11px] text-slate-400 pt-1">✓ 任一候选成功即回写</div>
            </div>
          </div>

          {/* 接入示例 */}
          <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm overflow-hidden">
            <div className="flex items-center justify-between px-5 pt-4">
              <div>
                <h3 className="text-[15px] font-semibold m-0">接入示例</h3>
                <p className="text-[12px] text-slate-500">业务方只需把 base_url 指向 Ferry</p>
              </div>
              <CopyButton text={snippetText} title="复制接入示例" />
            </div>
            <div className="px-5 pt-2">
              <div className="flex gap-0.5 border-b border-[#E8EDF5]">
                {(['curl', 'java', 'python'] as const).map(k => (
                  <button key={k} onClick={() => setSnippetKind(k)}
                    className={`px-3.5 py-1.5 text-[12px] border-b-2 -mb-px transition-colors ${
                      snippetKind === k
                        ? 'border-[#3478F6] text-[#3478F6] font-medium'
                        : 'border-transparent text-slate-500 hover:text-slate-800'
                    }`}>
                    {k === 'curl' ? 'curl' : k === 'java' ? 'Java' : 'Python'}
                  </button>
                ))}
              </div>
            </div>
            <pre className="bg-slate-900 text-slate-200 rounded-b-lg px-4 py-3 text-[11.5px] leading-relaxed overflow-x-auto mono">
              {snippetText}
            </pre>
          </div>
        </div>

        {/* ---- 右列 ---- */}
        <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm flex flex-col min-h-[560px]">
          <div className="px-5 pt-5 pb-0 flex items-center justify-between">
            <div>
              <h3 className="text-[15px] font-semibold m-0">响应与链路</h3>
              <p className="text-[12px] text-slate-500">
                {sending ? '请求进行中…'
                 : result ? `POST ${pathHint.split(' ')[1]} · model=${model}${stream ? ' · stream' : ''}`
                 : '发送后这里展示候选链瀑布、指标与原始响应'}
              </p>
            </div>
            {result && (
              <Badge variant={
                finalStatus === 401 ? 'destructive'
                : finalStatus === 200 ? 'success'
                : 'destructive'
              }>
                {finalStatus === 401 ? '401 · 网关拒绝'
                 : finalStatus === 200 ? (failHops ? `200 · ${failHops} 次降级后成功` : '200')
                 : '502 · 候选耗尽'}
              </Badge>
            )}
          </div>

          {!result && !sending && (
            <div className="text-center py-16">
              <FlaskConical className="w-10 h-10 mx-auto text-slate-200 mb-3" />
              <div className="text-[13px] text-slate-400">尚未发送请求</div>
              <div className="text-[11px] text-slate-300 mt-1">左侧填好请求后点「发送请求」,观察路由决策与每一跳</div>
            </div>
          )}

          {sending && <ProgressStages />}

          {result && (
            <div className="flex-1 flex flex-col min-h-0">
              <div className="px-5 pt-4 pb-4">
                <Waterfall scenario={result} />
                <KpiRow total={result.total} />
                {result.note && (
                  <div className={`mt-3 rounded-lg px-3 py-2.5 text-[12px] flex items-start gap-2 ${
                    result.note.type === 'bad'
                      ? 'bg-red-50 text-red-800 border border-red-100'
                      : 'bg-sky-50 text-sky-800 border border-sky-100'
                  }`}>
                    {result.note.type === 'bad' ? <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-px" /> : <Info className="w-3.5 h-3.5 shrink-0 mt-px" />}
                    <span>{result.note.text}</span>
                  </div>
                )}
              </div>

              <div className="flex gap-0.5 border-t border-b border-[#E8EDF5] px-4">
                {(['content', 'raw', 'sse', 'headers'] as ViewKind[]).map(v => (
                  <button key={v} onClick={() => setRespView(v)}
                    className={`px-3.5 py-2 text-[12px] border-b-2 -mb-px transition-colors ${
                      respView === v
                        ? 'border-[#3478F6] text-[#3478F6] font-medium'
                        : 'border-transparent text-slate-500 hover:text-slate-800'
                    } ${v === 'sse' && !stream ? 'hidden' : ''}`}>
                    {v === 'content' ? '内容' : v === 'raw' ? '原始报文' : v === 'sse' ? 'SSE 事件' : '响应头'}
                  </button>
                ))}
              </div>
              <div className="px-4 py-3 flex-1 overflow-auto">
                <RespBody view={respView} model={model} stream={stream} scenario={result} />
              </div>
            </div>
          )}
        </div>
      </div>
    </div>
  )
}

/* ============================ 瀑布 ============================ */
function Waterfall({ scenario }: { scenario: Scenario }) {
  const rows: { label: string; detail?: string; ms: number; status?: number }[] = [
    { label: '路由规划', detail: 'RoutePlanner 候选链', ms: scenario.planMs },
    ...scenario.steps.filter(s => !s.label.startsWith('网关')),
  ]
  const max = Math.max(...rows.map(r => r.ms))
  return (
    <div className="space-y-2">
      {rows.map((r, i) => {
        const pct = Math.max(2, r.ms / max * 100)
        const color = i === 0 ? '#C9D6E8' : (r.status && r.status < 400 ? '#24B47E' : '#EF5350')
        return (
          <div key={i} className="flex items-center gap-2.5">
            <div className="w-[180px] shrink-0">
              <div className="flex items-center gap-2">
                <span className="text-[12px] font-medium">{r.label}</span>
                {r.status != null && (
                  <Badge variant={r.status < 400 ? 'success' : 'destructive'}>{r.status}</Badge>
                )}
              </div>
              {r.detail && <div className="text-[10.5px] text-slate-400 mt-0.5">{r.detail}</div>}
            </div>
            <div className="flex-1 h-5 bg-slate-100 rounded relative overflow-hidden">
              <div className="absolute top-0.5 bottom-0.5 rounded" style={{ left: 0, width: `${pct}%`, background: color }} />
            </div>
            <div className="w-[70px] text-right text-[12px] text-slate-500 tabular-nums">{r.ms} ms</div>
          </div>
        )
      })}
    </div>
  )
}

/* ============================ KPI 行 ============================ */
function KpiRow({ total }: { total: Scenario['total'] }) {
  const items = [
    { k: '总耗时',      v: `${total.durationMs}`, unit: 'ms' },
    { k: '首字延迟',    v: total.firstByteMs != null ? String(total.firstByteMs) : '—', unit: total.firstByteMs != null ? 'ms' : '' },
    { k: 'Prompt',      v: total.prompt != null ? String(total.prompt) : '—' },
    { k: 'Completion',  v: total.completion != null ? String(total.completion) : '—' },
    { k: '估算成本',    v: total.cost != null ? `${total.currency} ${total.cost.toFixed(5)}` : '—' },
  ]
  return (
    <div className="grid grid-cols-5 gap-0 mt-3 -mx-2">
      {items.map((it, i) => (
        <div key={i} className={`px-3 py-2.5 rounded-lg bg-slate-50 ${i > 0 ? 'ml-2' : ''}`}>
          <div className="text-[11px] text-slate-500">{it.k}</div>
          <div className="text-[17px] font-semibold mt-0.5 tabular-nums tracking-tight">
            {it.v}{it.unit && <span className="text-[11px] text-slate-400 font-normal ml-0.5">{it.unit}</span>}
          </div>
        </div>
      ))}
    </div>
  )
}

/* ============================ 进度(发送中) ============================ */
function ProgressStages() {
  const stages: Stage[] = [
    { label: '解析请求 · 校验消费 Key', state: 'done', ms: 2 },
    { label: 'RoutePlanner 解析候选链', state: 'doing' },
    { label: '尝试 #1 · 规划上游服务', state: 'idle' },
    { label: '回写响应 · 归集 usage', state: 'idle' },
  ]
  return (
    <div className="px-5 py-6 space-y-2.5">
      {stages.map((s, i) => (
        <div key={i} className="flex items-center gap-2.5 text-[12px]">
          <div className={`w-[18px] h-[18px] rounded-full border-2 flex items-center justify-center shrink-0 ${
            s.state === 'done'  ? 'border-[#24B47E] bg-[#24B47E]' :
            s.state === 'doing' ? 'border-[#3478F6]' :
            'border-slate-200'
          }`}>
            {s.state === 'done' && <span className="text-white text-[9px] font-bold">✓</span>}
            {s.state === 'doing' && <span className="w-2 h-2 rounded-full bg-[#3478F6] animate-pulse" />}
          </div>
          <span className={s.state === 'done' ? 'text-slate-500' : s.state === 'doing' ? 'text-slate-700' : 'text-slate-300'}>
            {s.label}
          </span>
          {s.ms && <span className="ml-auto text-[11px] text-slate-400 tabular-nums">{s.ms} ms</span>}
        </div>
      ))}
    </div>
  )
}

/* ============================ 响应视图 ============================ */
function RespBody({ view, model, stream, scenario }: {
  view: ViewKind; model: string; stream: boolean; scenario: Scenario
}) {
  const resp = RESPONSES[model]
  const headers = HEADERS[model] ?? HEADERS['qwen-max']!

  if (view === 'headers') {
    return <pre className="mono text-[11.5px] text-slate-500 whitespace-pre-wrap leading-relaxed">{headers}</pre>
  }
  if (view === 'raw') {
    if (scenario.total.durationMs <= 5) {
      return (
        <pre className="mono text-[11.5px] text-slate-500 whitespace-pre-wrap leading-relaxed">{`HTTP/1.1 401 Unauthorized
content-type: application/json

{"error":{"message":"Missing Authorization header","type":"invalid_request_error","code":"missing_api_key"}}`}</pre>
      )
    }
    if (!resp) {
      return (
        <pre className="mono text-[11.5px] text-slate-500 whitespace-pre-wrap leading-relaxed">{`HTTP/1.1 502 Bad Gateway
content-type: application/json

{"error":{"message":"All 2 candidates failed for model '${model}'","type":"upstream_error","code":"candidates_exhausted"}}`}</pre>
      )
    }
    const body = prettyContent(resp, model)
    return (
      <pre className="mono text-[11.5px] text-slate-500 whitespace-pre-wrap leading-relaxed">{`HTTP/1.1 200 OK
content-type: application/json
x-ferry-service: ${resp.service}
x-ferry-attempts: ${scenario.steps.length}

${body}`}</pre>
    )
  }
  if (view === 'sse' && stream) {
    return <SseDemo model={model} />
  }
  if (view === 'sse' && !stream) {
    return <div className="text-[12px] text-slate-400 text-center py-8">stream 模式开启后,此处展示 SSE 事件流</div>
  }
  // content
  if (!resp) {
    return <JsonView text={JSON.stringify({ error: { message: `All 2 candidates failed for model '${model}'`, type: 'upstream_error', code: 'candidates_exhausted' } }, null, 2)} />
  }
  return <JsonView text={prettyContent(resp, model)} />
}

function prettyContent(resp: ResponseShape, model: string) {
  const api = MODELS.find(m => m.value === model)?.api
  if (api === 'anthropic') {
    return JSON.stringify({
      id: 'msg_01XyZ9pQrStUvWx', type: 'message', role: 'assistant', model: resp.model,
      content: [{ type: 'text', text: resp.content }],
      stop_reason: 'end_turn',
      usage: { input_tokens: resp.prompt, output_tokens: resp.completion, cache_read_input_tokens: resp.cacheRead ?? 0 },
    }, null, 2)
  }
  return JSON.stringify({
    id: 'chatcmpl-' + model, object: 'chat.completion', created: 1734000000, model: resp.model,
    choices: [{ index: 0, message: { role: 'assistant', content: resp.content }, finish_reason: 'stop' }],
    usage: { prompt_tokens: resp.prompt, completion_tokens: resp.completion, total_tokens: resp.prompt + resp.completion },
  }, null, 2)
}

function JsonView({ text }: { text: string }) {
  const html = text
    .replace(/&/g, '&amp;').replace(/</g, '&lt;')
    .replace(/("(?:[^"\\]|\\.)*")(\s*:)/g, '<span class="text-slate-400">$1</span>$2')
    .replace(/: ("(?:[^"\\]|\\.)*")/g, ': <span class="text-emerald-700">$1</span>')
    .replace(/: (-?\d+(?:\.\d+)?)/g, ': <span class="text-blue-600">$1</span>')
  return <pre className="mono text-[11.5px] leading-relaxed whitespace-pre-wrap break-all" dangerouslySetInnerHTML={{ __html: html }} />
}

function SseDemo({ model }: { model: string }) {
  const resp = RESPONSES[model]
  if (!resp) {
    return <div className="mono text-[11.5px] text-red-600">{`data: {"error":{"message":"All candidates failed","code":"candidates_exhausted"}}`}</div>
  }
  const api = MODELS.find(m => m.value === model)?.api
  const isAnthropic = api === 'anthropic'
  const chunks = split(resp.content, 5)
  return (
    <div className="mono text-[11.5px] leading-relaxed space-y-0.5">
      {isAnthropic && (
        <>
          <div className="text-slate-400">event: message_start</div>
          <div className="text-slate-800">data: {`{"type":"message_start","message":{"model":"${resp.model}"}}`}</div>
          <div className="text-slate-400">event: content_block_start</div>
        </>
      )}
      {chunks.map((c, i) => (
        <div key={i}>
          {isAnthropic ? (
            <>
              <div className="text-slate-400">event: content_block_delta</div>
              <div className="text-slate-800">data: {`{"type":"content_block_delta","delta":{"type":"text_delta","text":"${c}"}}`}</div>
            </>
          ) : (
            <div className="text-slate-800">data: {`{"choices":[{"delta":{"content":"${c}"}}]}`}</div>
          )}
        </div>
      ))}
      {isAnthropic ? (
        <>
          <div className="text-slate-400">event: message_delta</div>
          <div className="text-slate-800">data: {`{"type":"message_delta","usage":{"output_tokens":${resp.completion}}}`}</div>
          <div className="text-slate-400">event: message_stop</div>
        </>
      ) : (
        <>
          <div className="text-slate-800">data: {`{"choices":[{"delta":{},"finish_reason":"stop"}]}`}</div>
          <div className="text-slate-800">data: {`{"usage":{"prompt_tokens":${resp.prompt},"completion_tokens":${resp.completion}}}`}</div>
        </>
      )}
      <div className="text-slate-800 font-medium mt-1">data: [DONE]</div>
    </div>
  )
}

function split(text: string, n: number) {
  const r: string[] = []
  for (let i = 0; i < text.length; i += n) r.push(text.slice(i, i + n))
  return r
}

function buildSnippet(kind: 'curl' | 'java' | 'python', model: string, key: string) {
  const keyVar = key === '' ? '<YOUR_KEY>' : 'sk-ferry-xxxx'
  const base = 'http://ferry.example.com'
  if (kind === 'curl') {
    return `# base_url 指向 Ferry,其余与 OpenAI SDK 完全一致
curl ${base}/v1/chat/completions \\
  -H "Authorization: Bearer ${keyVar}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${model}",
    "messages": [{"role": "user", "content": "用一句话介绍 Ferry 是什么。"}]
  }'`
  }
  if (kind === 'java') {
    return `// OpenAI 官方 Java SDK,只改 baseUrl
OpenAIClient client = OpenAIOkHttpClient.builder()
    .baseUrl("${base}/v1")          // ← 指向 Ferry
    .apiKey("${keyVar}")
    .build();

ChatCompletion req = ChatCompletion.builder()
    .model("${model}")
    .addUserMessage("用一句话介绍 Ferry 是什么。")
    .build();
ChatCompletion rsp = client.chat().completions().create(req);`
  }
  return `# OpenAI 官方 Python SDK,只改 base_url
from openai import OpenAI

client = OpenAI(
    base_url="${base}/v1",   # ← 指向 Ferry
    api_key="${keyVar}",
)

resp = client.chat.completions.create(
    model="${model}",
    messages=[{"role": "user", "content": "用一句话介绍 Ferry 是什么。"}],
)`
}
