import { useMemo, useState, useEffect } from 'react'
import {
  Zap, CheckCircle2, Clock, TriangleAlert,
  Search, RefreshCw, X,
} from 'lucide-react'
import { Badge } from '../components/ui/Badge'
import { Select } from '../components/ui/Select'
import { Input } from '../components/ui/Input'
import { PageHeader, InfoNotice } from '../components/list'
import { CopyButton } from '../components/CopyButton'

/* =========================================================
   演示数据(与 docs/prototype/troubleshoot.html 同步,仅形态验证)
   ========================================================= */

const MODEL_CANDS: Record<string, string[]> = {
  'gpt-4o':        ['openai-main', 'azure-openai-east'],
  'claude-sonnet': ['anthropic-main'],
  'deepseek-v3':   ['deepseek-main', 'vllm-internal'],
  'qwen-max':      ['qwen-main', 'qwen-backup'],
}
const KEYS = ['crm-prod', 'risk-engine', 'search-rag', '内部联调']
const PRICES: Record<string, number> = {
  'gpt-4o': 0.011, 'claude-sonnet': 0.012, 'deepseek-v3': 0.002, 'qwen-max': 0.006,
}

const CLASSES: { id: ErrClass; name: string; color: string; soft: string; ink: string; desc: string }[] = [
  { id: 'client',   name: '客户端 / 鉴权', color: '#F5A623', soft: '#FDF6E7', ink: '#8A5A00', desc: '400 / 404 / 网关 401' },
  { id: 'key',      name: '上游 key 失效', color: '#E86FA8', soft: '#FCE7F1', ink: '#A3317A', desc: '上游 401 / 403' },
  { id: 'upstream', name: '上游 5xx',      color: '#EF5350', soft: '#FDECEC', ink: '#B3261E', desc: '500 / 502 / 503' },
  { id: 'network',  name: '网络 / 超时',   color: '#7C8CA6', soft: '#EEF1F6', ink: '#4F5D73', desc: '连接失败 / 408 / 504' },
]
type ErrClass = 'client' | 'key' | 'upstream' | 'network'

interface Attempt {
  service: string
  model: string
  status: number  // 0 = 网络故障
  ms: number
  reason?: string
  firstByte?: number
}

interface ReqRow {
  id: number
  ts: number
  model: string
  key: string
  attempts: Attempt[]
  status: number
  ok: boolean
  durationMs: number
  firstByteMs: number | null
  retries: number
  prompt: number | null
  completion: number | null
  cacheRead: number
  cost: number | null
  cls: ErrClass | null
  fresh?: boolean
}

function pick<T>(arr: T[]): T { return arr[Math.floor(Math.random() * arr.length)] }

function upstreamModelName(service: string) {
  const map: Record<string, string> = {
    'openai-main': 'gpt-4o-2024-08-06', 'azure-openai-east': 'gpt4o',
    'anthropic-main': 'claude-sonnet-4-5', 'deepseek-main': 'deepseek-chat',
    'vllm-internal': 'deepseek-v3-32b', 'qwen-main': 'qwen-max-latest', 'qwen-backup': 'qwen2.5-72b',
  }
  return map[service] ?? service
}

function okAttempt(services: string[]): Attempt {
  const svc = pick(services)
  const ms = 300 + Math.floor(Math.random() * 1400)
  return { service: svc, model: upstreamModelName(svc), status: 200, ms, firstByte: 150 + Math.floor(Math.random() * 250) }
}

function failAttempt(service: string): Attempt {
  const roll = Math.random()
  let status: number, reason: string
  if (roll < 0.3)      { status = 401; reason = '上游 401:API Key 失效' }
  else if (roll < 0.55) { status = 500; reason = '上游 500:内部错误' }
  else if (roll < 0.8)  { status = 503; reason = '上游 503:服务过载' }
  else                  { status = 0;   reason = '连接超时(2,000 ms)' }
  return { service, model: upstreamModelName(service), status, ms: 200 + Math.floor(Math.random() * 800), reason }
}

function finishRow(row: ReqRow) {
  const last = row.attempts[row.attempts.length - 1]
  row.status = last.status
  row.ok = last.status === 200
  row.durationMs = row.attempts.reduce((s, a) => s + a.ms, 0)
  row.firstByteMs = row.ok ? (last.firstByte ?? null) : null
  row.retries = row.attempts.length - 1
  if (row.ok) {
    row.prompt = 100 + Math.floor(Math.random() * 1400)
    row.completion = 40 + Math.floor(Math.random() * 500)
    row.cacheRead = Math.random() < 0.25 ? 1024 : 0
    row.cost = +(((row.prompt + row.completion) / 1000 * PRICES[row.model]).toFixed(5))
  } else {
    row.prompt = null; row.completion = null; row.cacheRead = 0; row.cost = null
    const first = row.attempts.find(a => a.status !== 200)!
    if (first.status === 401 || first.status === 403) row.cls = 'key'
    else if (first.status >= 500 && first.status < 600) row.cls = 'upstream'
    else if (first.status === 0 || first.status === 408 || first.status === 504) row.cls = 'network'
    else row.cls = 'client'
  }
}

function makeRow(id: number, ts: number): ReqRow {
  const model = pick(Object.keys(MODEL_CANDS))
  const services = MODEL_CANDS[model]
  const roll = Math.random()
  const attempts: Attempt[] = []
  if (roll < 0.92) attempts.push(okAttempt(services))
  else if (roll < 0.97) { attempts.push(failAttempt(services[0])); attempts.push(okAttempt(services)) }
  else {
    attempts.push(failAttempt(services[0]))
    if (services.length > 1) attempts.push(failAttempt(services[1]))
    else attempts.push(failAttempt(services[0]))
  }
  const row: ReqRow = { id, ts, model, key: pick(KEYS), attempts, status: 0, ok: false, durationMs: 0, firstByteMs: null, retries: 0, prompt: null, completion: null, cacheRead: 0, cost: null, cls: null }
  finishRow(row)
  return row
}

/** 种子数据:24h 内 ~320 条 + 最近 2 分钟 qwen-main 首跳 5xx 突发(前 4 降级兜住,后 2 候选耗尽) */
function seed(): ReqRow[] {
  const now = Date.now()
  const rows: ReqRow[] = []
  let id = 0
  for (let i = 0; i < 320; i++) {
    const r = Math.random()
    const age = r < 0.15 ? Math.random() * 5 * 60e3
              : r < 0.5  ? Math.random() * 3600e3
              :            Math.random() * 24 * 3600e3
    rows.push(makeRow(id++, now - age))
  }
  for (let i = 0; i < 6; i++) {
    const row = makeRow(id++, now - 90e3 + i * 12e3)
    row.model = 'qwen-max'
    row.key = pick(KEYS)
    if (i < 4) {
      row.attempts = [
        { service: 'qwen-main',   model: 'qwen-max-latest', status: 503, ms: 480 + Math.floor(Math.random() * 200), reason: '上游 503:服务过载' },
        { service: 'qwen-backup', model: 'qwen2.5-72b',     status: 200, ms: 900 + Math.floor(Math.random() * 400), firstByte: 300 },
      ]
    } else {
      row.attempts = [
        { service: 'qwen-main',   model: 'qwen-max-latest', status: 503, ms: 480 + Math.floor(Math.random() * 200), reason: '上游 503:服务过载' },
        { service: 'qwen-backup', model: 'qwen2.5-72b',     status: 500, ms: 300 + Math.floor(Math.random() * 150), reason: '上游 500:内部错误' },
      ]
    }
    finishRow(row)
    rows.push(row)
  }
  return rows.sort((a, b) => a.ts - b.ts)
}

/* ========================================================= */

type Win = '5m' | '1h' | '24h' | 'all'
const WIN_MS: Record<Win, number> = { '5m': 300e3, '1h': 3600e3, '24h': 86400e3, 'all': Infinity }

function fmtNum(n: number | null | undefined): string {
  if (n == null) return '—'
  if (n >= 1e6) return (n / 1e6).toFixed(1) + 'M'
  if (n >= 1e3) return (n / 1e3).toFixed(1) + 'K'
  return String(n)
}
function fmtClock(ts: number): string {
  const d = new Date(ts)
  const p = (x: number) => String(x).padStart(2, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}
function fmtDur(ms: number): string {
  if (ms >= 3600e3) return (ms / 3600e3).toFixed(0) + 'h'
  if (ms >= 60e3) return Math.round(ms / 60e3) + 'm'
  if (ms >= 1e3) return (ms / 1e3).toFixed(0) + 's'
  return Math.round(ms) + 'ms'
}

export function TroubleshootPage() {
  const [buffer] = useState<ReqRow[]>(() => seed())
  const [win, setWin] = useState<Win>('5m')
  const [fModel, setFModel] = useState('')
  const [fKey, setFKey] = useState('')
  const [fStatus, setFStatus] = useState('')
  const [fSearch, setFSearch] = useState('')
  const [fClass, setFClass] = useState<ErrClass | ''>('')
  const [expanded, setExpanded] = useState<number | null>(null)
  const [bannerDismissed, setBannerDismissed] = useState(false)
  const [, force] = useState(0)
  const ALL = '__all__'

  // 演示:每 3 秒注入一条新请求(原型不需要真实定时,挂载后即静态;交互验证用一次 tick)
  useEffect(() => {
    const t = setInterval(() => {
      const id = Math.max(...buffer.map(r => r.id)) + 1
      const row = makeRow(id, Date.now())
      row.fresh = true
      buffer.push(row)
      if (buffer.length > 500) buffer.shift()
      force(x => x + 1)
      setTimeout(() => { row.fresh = false; force(x => x + 1) }, 2300)
    }, 3000)
    return () => clearInterval(t)
  }, [buffer])

  const windowRows = useMemo(() => {
    const since = win === 'all' ? 0 : Date.now() - WIN_MS[win]
    return buffer.filter(r => r.ts >= since)
    // window is driven by `buffer` ref changes on each tick; `win` selects window size.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [buffer, win])

  const filtered = useMemo(() => windowRows.filter(r => {
    if (fModel && fModel !== ALL && r.model !== fModel) return false
    if (fKey && fKey !== ALL && r.key !== fKey) return false
    if (fStatus && fStatus !== ALL && fStatus === 'ok' && !r.ok) return false
    if (fStatus && fStatus !== ALL && fStatus === 'fail' && r.ok) return false
    if (fClass && r.cls !== fClass) return false
    if (fSearch) {
      const q = fSearch.toLowerCase()
      const hay = (r.model + ' ' + r.attempts.map(a => a.service).join(' ') + ' ' + r.key).toLowerCase()
      if (!hay.includes(q)) return false
    }
    return true
  }), [windowRows, fModel, fKey, fStatus, fSearch, fClass, ALL])

  const tailRows = useMemo(() =>
    [...filtered].sort((a, b) => b.ts - a.ts).slice(0, 60),
  [filtered])

  // 突发检测:最近 2 分钟首跳 5xx(降级兜住也提示)
  const burstRows = windowRows.filter(r =>
    Date.now() - r.ts < 120e3 && r.attempts[0].status >= 500 && r.attempts[0].status < 600)
  const burstService = burstRows.length ? burstRows[burstRows.length - 1].attempts[0].service : null
  const burstRecovered = burstRows.filter(r => r.ok).length
  const showBanner = burstRows.length >= 4 && !bannerDismissed

  const stats = computeStats(windowRows)

  return (
    <div className="space-y-4">
      <PageHeader
        title="值班排障"
        desc="回答「最近几分钟怎么样、坏请求坏在哪一跳」。数据来自进程内环形缓冲,重启归零。"
        actions={<Badge variant="warning">演示数据</Badge>}
      />
      <InfoNotice>
        本页统计与请求尾迹均为<b>演示数据</b>,不请求后端接口;用于验证「值班排障」旅程的完整交互形态。
        接真数据时:窗口统计来自 <code className="mono bg-slate-100 px-1 rounded">/admin/usage</code>(带时间窗),请求尾迹来自 <code className="mono bg-slate-100 px-1 rounded">/admin/logs</code>(内存环形缓冲)。
      </InfoNotice>

      {/* 事件横幅 */}
      {showBanner && burstService && (
        <div className="flex items-center gap-3 rounded-xl border border-[#FED7AA] bg-[#FFF7ED] px-4 py-3 text-[12.5px] text-[#9a3412]">
          <TriangleAlert className="w-4 h-4 shrink-0 text-[#f59e0b]" />
          <span>
            <b>{burstService}</b> 最近 2 分钟有 <b>{burstRows.length}</b> 个请求首跳上游 5xx,其中 {burstRecovered} 个已由降级兜住 — 展开对应请求查看候选链
          </span>
          <button className="ml-3 font-semibold underline underline-offset-2 text-[#B26B00]"
            onClick={() => setFSearch(burstService)}>
            查看受影响请求 →
          </button>
          <button className="ml-auto opacity-60 hover:opacity-100" onClick={() => setBannerDismissed(true)} title="关闭">
            <X className="w-4 h-4" />
          </button>
        </div>
      )}

      {/* 控制行 */}
      <div className="flex items-center gap-3 flex-wrap rounded-xl border border-[#E8EDF5] bg-white shadow-sm px-4 py-2.5">
        <span className="text-[13px] text-slate-400">时间窗</span>
        <div className="flex bg-slate-100 rounded-lg p-0.5 gap-0.5">
          {(['5m', '1h', '24h', 'all'] as Win[]).map(w => (
            <button key={w} onClick={() => setWin(w)}
              className={`px-3 py-1 rounded-md text-[13px] transition-colors ${
                win === w ? 'bg-white shadow-sm text-slate-800 font-medium' : 'text-slate-500 hover:text-slate-800'
              }`}>
              {w === '5m' ? '5 分钟' : w === '1h' ? '1 小时' : w === '24h' ? '24 小时' : '自启动'}
            </button>
          ))}
        </div>
        <Select className="w-[130px]" placeholder="全部模型" options={Object.keys(MODEL_CANDS).map(m => ({ value: m, label: m }))}
          value={fModel} onChange={setFModel} />
        <Select className="w-[130px]" placeholder="全部 Key" options={KEYS.map(k => ({ value: k, label: k }))}
          value={fKey} onChange={setFKey} />
        <Select className="w-[110px]" placeholder="全部状态" options={[
          { value: 'ok', label: '成功' },
          { value: 'fail', label: '失败' },
        ]} value={fStatus} onChange={setFStatus} />
        <Input className="w-[170px] h-8 text-[13px]" placeholder="搜索模型 / 上游 / Key…"
          value={fSearch} onChange={e => setFSearch(e.target.value)} />
        <div className="ml-auto flex items-center gap-2 text-[12px] text-slate-400">
          <RefreshCw className="w-3.5 h-3.5 animate-spin [animation-duration:3s] text-slate-300" />
          每 3 秒注入演示数据 · 演示无真实轮询
        </div>
      </div>

      {/* KPI 行 */}
      <div className="grid grid-cols-4 gap-4">
        <KpiCard icon={Zap} bg="#EFF6FF" color="#3478F6" label="窗口内请求" value={fmtNum(stats.total)}
          sub={`${stats.fail} 失败 · ${stats.okRate}% 成功`} />
        <KpiCard icon={CheckCircle2} bg="#ECFDF5" color="#24B47E" label="成功率" value={`${stats.okRate}%`}
          sub={stats.fail ? `失败 ${stats.fail} 条(${stats.errRate}%)` : '窗口内无失败'} />
        <KpiCard icon={Clock} bg="#F5F3FF" color="#9875F5" label="平均耗时 / 首字"
          value={`${fmtNum(stats.avg)} ms`}
          sub={stats.fb != null ? `首字平均 ${fmtNum(stats.fb)} ms` : ''} />
        <KpiCard icon={TriangleAlert} bg="#FDF6E7" color="#F5A623" label="错误(按分类)" value={fmtNum(stats.fail)}
          sub={stats.worst ? `最常见:${CLASSES.find(c => c.id === stats.worst)?.name}` : '窗口内无失败'} />
      </div>

      {/* 错误分类 + 流量趋势 */}
      <div className="grid grid-cols-5 gap-4">
        <div className="col-span-2 rounded-xl border border-[#E8EDF5] bg-white shadow-sm p-5">
          <h3 className="text-[16px] font-semibold m-0">失败分类</h3>
          <p className="text-[13px] text-slate-500 mb-4">点击图例可过滤尾迹表</p>
          {stats.fail === 0 ? (
            <div className="py-10 text-center">
              <CheckCircle2 className="w-10 h-10 mx-auto text-green-200 mb-3" />
              <div className="text-[14px] text-slate-400">窗口内无失败请求</div>
            </div>
          ) : (
            <>
              <div className="flex h-6 rounded-lg overflow-hidden bg-slate-100 gap-0.5">
                {CLASSES.filter(c => stats.byClass[c.id]).map(c => {
                  const v = stats.byClass[c.id] ?? 0
                  const pct = Math.max(v / stats.fail * 100, 4)
                  return (
                    <button key={c.id} style={{ width: `${pct}%`, background: c.color }}
                      className="transition-[filter] hover:brightness-90 rounded-sm"
                      title={`${c.name} ${v}`}
                      onClick={() => setFClass(fClass === c.id ? '' : c.id)} />
                  )
                })}
              </div>
              <div className="mt-3.5 space-y-1.5">
                {CLASSES.map(c => {
                  const v = stats.byClass[c.id] ?? 0
                  return (
                    <button key={c.id} onClick={() => setFClass(fClass === c.id ? '' : c.id)}
                      className={`w-full flex items-center gap-2.5 rounded-lg px-2 py-1.5 text-left transition-colors ${
                        fClass === c.id ? 'bg-[#EFF6FF]' : 'hover:bg-slate-50'
                      }`}>
                      <span className="w-2.5 h-2.5 rounded-[3px] shrink-0" style={{ background: c.color }} />
                      <span className="text-[12.5px] text-slate-700 flex-1">
                        {c.name}
                        <span className="text-[10.5px] text-slate-400 ml-1.5">{c.desc}</span>
                      </span>
                      <span className="text-[12.5px] font-semibold tabular-nums">{v}</span>
                      <span className="text-[12px] text-slate-400 tabular-nums w-[52px] text-right">
                        {v ? `${Math.round(v / stats.fail * 100)}% 失败` : '—'}
                      </span>
                    </button>
                  )
                })}
              </div>
              <div className="mt-3 text-[12px] text-slate-400">
                整体错误率 {stats.errRate}%({stats.fail}/{stats.total}) · 再次点击分类取消过滤
              </div>
            </>
          )}
        </div>

        <div className="col-span-3 rounded-xl border border-[#E8EDF5] bg-white shadow-sm p-5">
          <h3 className="text-[16px] font-semibold m-0">流量趋势</h3>
          <p className="text-[13px] text-slate-500">
            {fmtDur(WIN_MS[win] === Infinity ? 86400e3 : WIN_MS[win])} 窗口 · 每桶 {fmtDur((WIN_MS[win] === Infinity ? 86400e3 : WIN_MS[win]) / 24)}
          </p>
          <TrendChart rows={windowRows} win={win} />
        </div>
      </div>

      {/* 请求尾迹 */}
      <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm">
        <div className="px-5 pt-4 pb-3 flex items-center gap-3">
          <div>
            <h3 className="text-[16px] font-semibold m-0">请求尾迹</h3>
            <p className="text-[13px] text-slate-500">点击任意行展开该请求的候选链与失败根因</p>
          </div>
          <div className="ml-auto flex items-center gap-3">
            <span className="text-[12px] text-slate-400">显示最近 {tailRows.length} 条 / 窗口内 {filtered.length} 条</span>
            <CopyButton text={snapshotText(windowRows, win)} title="复制窗口排障快照" />
          </div>
        </div>
        <div className="px-2 pb-2 overflow-x-auto">
          <table className="w-full text-[13px]">
            <thead>
              <tr className="text-left text-slate-400">
                <th className="font-medium py-2 px-2">时间</th>
                <th className="font-medium py-2 px-2">模型</th>
                <th className="font-medium py-2 px-2">上游</th>
                <th className="font-medium py-2 px-2">Key</th>
                <th className="font-medium py-2 px-2 text-right">状态</th>
                <th className="font-medium py-2 px-2">失败分类</th>
                <th className="font-medium py-2 px-2 text-right">耗时</th>
                <th className="font-medium py-2 px-2 text-right">首字</th>
                <th className="font-medium py-2 px-2 text-right">Tokens</th>
                <th className="font-medium py-2 px-2 text-right">成本</th>
              </tr>
            </thead>
            <tbody className="tabular-nums">
              {tailRows.map(r => (
                <>
                  <tr key={r.id} onClick={() => setExpanded(expanded === r.id ? null : r.id)}
                    className={`border-t border-[#F1F5F9] cursor-pointer hover:bg-[#F7FAFF] transition-colors ${r.fresh ? 'row-fresh' : ''}`}>
                    <td className="py-1.5 px-2 text-slate-500">{fmtClock(r.ts)}</td>
                    <td className="py-1.5 px-2">{r.model}</td>
                    <td className="py-1.5 px-2 text-slate-500">
                      {r.attempts[r.attempts.length - 1].service}
                      {r.retries ? <span className="text-amber-500 ml-1">+{r.retries}</span> : null}
                    </td>
                    <td className="py-1.5 px-2 text-slate-500">{r.key}</td>
                    <td className="py-1.5 px-2 text-right">
                      <span className={`font-semibold text-[12px] px-1.5 py-0.5 rounded ${
                        r.status === 200 ? 'text-emerald-700 bg-emerald-50'
                        : r.status === 0 ? 'text-slate-600 bg-slate-100'
                        : r.status < 500 ? 'text-amber-700 bg-amber-50'
                        : 'text-red-700 bg-red-50'
                      }`}>{r.status === 0 ? '网络' : r.status}</span>
                    </td>
                    <td className="py-1.5 px-2">
                      {r.cls ? (
                        <span className="text-[10.5px] font-medium px-1.5 py-0.5 rounded-full"
                          style={{ background: CLASSES.find(c => c.id === r.cls)!.soft, color: CLASSES.find(c => c.id === r.cls)!.ink }}>
                          {CLASSES.find(c => c.id === r.cls)!.name}
                        </span>
                      ) : <span className="text-slate-300">—</span>}
                    </td>
                    <td className="py-1.5 px-2 text-right text-slate-500">{fmtNum(r.durationMs)} ms</td>
                    <td className="py-1.5 px-2 text-right text-slate-500">
                      {r.firstByteMs != null ? `${fmtNum(r.firstByteMs)} ms` : '—'}
                    </td>
                    <td className="py-1.5 px-2 text-right text-slate-500">
                      {r.prompt != null ? `${r.prompt}/${r.completion}${r.cacheRead ? ' ⚡' : ''}` : '—'}
                    </td>
                    <td className="py-1.5 px-2 text-right text-slate-500">
                      {r.cost != null ? '$' + r.cost.toFixed(4) : '—'}
                    </td>
                  </tr>
                  {expanded === r.id && (
                    <tr key={`d-${r.id}`} className="border-t border-[#E8EDF5]">
                      <td colSpan={10} className="p-0">
                        <RowDetail row={r} />
                      </td>
                    </tr>
                  )}
                </>
              ))}
            </tbody>
          </table>
          {tailRows.length === 0 && (
            <div className="text-center py-10">
              <Search className="w-10 h-10 mx-auto text-slate-200 mb-3" />
              <div className="text-[14px] text-slate-400">当前过滤条件下没有请求</div>
              <div className="text-[12px] text-slate-300 mt-1">试试放宽时间窗或清除过滤</div>
            </div>
          )}
        </div>
      </div>
    </div>
  )
}

/* ============================ KPI ============================ */
function KpiCard({ icon: Icon, bg, color, label, value, sub }: {
  icon: React.ComponentType<{ className?: string; style?: React.CSSProperties }>
  bg: string; color: string; label: string; value: string; sub?: string
}) {
  return (
    <div className="rounded-xl border border-[#E8EDF5] bg-white shadow-sm p-4">
      <div className="w-9 h-9 rounded-full flex items-center justify-center mb-2.5" style={{ background: bg }}>
        <Icon className="w-4 h-4" style={{ color }} />
      </div>
      <div className="text-[13px] text-slate-500">{label}</div>
      <div className="text-[24px] font-semibold mt-0.5 tracking-tight tabular-nums" style={{ color }}>{value}</div>
      {sub && <div className="text-[12px] text-slate-500 mt-1 h-4">{sub}</div>}
    </div>
  )
}

function computeStats(rows: ReqRow[]) {
  const total = rows.length
  const ok = rows.filter(r => r.ok).length
  const fail = total - ok
  const avg = total ? Math.round(rows.reduce((s, r) => s + r.durationMs, 0) / total) : null
  const fbRows = rows.filter(r => r.firstByteMs != null)
  const fb = fbRows.length ? Math.round(fbRows.reduce((s, r) => s + (r.firstByteMs ?? 0), 0) / fbRows.length) : null
  const byClass: Record<string, number> = {}
  rows.filter(r => !r.ok).forEach(r => { byClass[r.cls!] = (byClass[r.cls!] ?? 0) + 1 })
  const worst = Object.entries(byClass).sort((a, b) => b[1] - a[1])[0]?.[0] ?? null
  return {
    total, ok, fail, avg, fb, byClass, worst,
    okRate: total ? (ok / total * 100).toFixed(1) : '—',
    errRate: total ? (fail / total * 100).toFixed(2) : '—',
  }
}

/* ============================ 趋势图(堆叠柱:成功+失败) ============================ */
function TrendChart({ rows, win }: { rows: ReqRow[]; win: Win }) {
  const buckets = 24
  const winMs = WIN_MS[win] === Infinity ? 86400e3 : WIN_MS[win]
  const now = Date.now()
  const per = winMs / buckets
  const data = Array.from({ length: buckets }, () => ({ ok: 0, fail: 0 }))
  for (const r of rows) {
    const idx = Math.min(buckets - 1, Math.floor((now - r.ts) / per))
    if (idx >= 0) r.ok ? data[idx].ok++ : data[idx].fail++
  }
  const max = Math.max(1, ...data.map(b => b.ok + b.fail))

  return (
    <div className="mt-4">
      <svg width="100%" height="170" viewBox="0 0 640 170" preserveAspectRatio="none">
        {[0.25, 0.5, 0.75, 1].map(f => (
          <line key={f} x1="4" x2="636" y1={8 + 140 * (1 - f)} y2={8 + 140 * (1 - f)} stroke="#EDF1F8" strokeWidth="1" />
        ))}
        {data.map((b, i) => {
          const x = 4 + i * (632 / buckets) + (632 / buckets) * 0.14
          const w = (632 / buckets) * 0.72
          const okH = b.ok / max * 140
          const failH = b.fail / max * 140
          return (
            <g key={i}>
              {b.ok > 0 && <rect x={x} y={148 - okH} width={w} height={okH} rx="3" fill="#B9CFF6" />}
              {b.fail > 0 && (
                <rect x={x} y={Math.max(148 - okH - failH - (b.ok ? 2 : 0), 8)} width={w} height={failH} rx="3" fill="#EF5350" />
              )}
            </g>
          )
        })}
      </svg>
      <div className="flex gap-4 mt-2 text-[12px] text-slate-500">
        <span className="flex items-center gap-1.5"><span className="w-2.5 h-2.5 rounded-[3px] bg-[#B9CFF6]" />成功</span>
        <span className="flex items-center gap-1.5"><span className="w-2.5 h-2.5 rounded-[3px] bg-[#EF5350]" />失败</span>
        <span className="ml-auto text-slate-300">演示数据 · 不含悬停 tooltip</span>
      </div>
    </div>
  )
}

/* ============================ 行展开详情 ============================ */
function RowDetail({ row }: { row: ReqRow }) {
  const maxMs = Math.max(...row.attempts.map(a => a.ms))
  const errBody = !row.ok ? JSON.stringify({
    error: {
      message: `All ${row.attempts.length} candidates failed for model '${row.model}'`,
      type: 'upstream_error', code: 'candidates_exhausted',
    },
  }, null, 2) : null

  return (
    <div className="bg-[#FAFCFF] px-5 py-4 grid grid-cols-[1.6fr_1fr] gap-5">
      <div>
        <div className="text-[14px] font-semibold mb-2.5">候选链({row.attempts.length} 次尝试)</div>
        <div className="space-y-1.5">
          {row.attempts.map((a, i) => {
            const pct = Math.max(2, a.ms / maxMs * 100)
            return (
              <div key={i}>
                <div className="flex items-center gap-2.5">
                  <div className="w-[200px] shrink-0">
                    <div className="text-[13px] font-medium">尝试 #{i + 1} · <span className="mono">{a.service}</span></div>
                    <div className="text-[11px] text-slate-400 mono">{a.model}{a.firstByte ? ` · 首字 ${a.firstByte} ms` : ''}</div>
                  </div>
                  <div className="flex-1 h-4 bg-[#EDF1F8] rounded relative">
                    <div className="absolute top-0.5 bottom-0.5 rounded"
                      style={{ left: 0, width: `${pct}%`, background: a.status === 200 ? '#24B47E' : '#EF5350' }} />
                  </div>
                  <div className="w-[60px] text-right text-[13px] text-slate-500 tabular-nums">{a.ms} ms</div>
                  <span className={`text-[12px] font-semibold px-1.5 py-0.5 rounded ${
                    a.status === 200 ? 'text-emerald-700 bg-emerald-50'
                    : a.status === 0 ? 'text-slate-600 bg-slate-100'
                    : 'text-red-700 bg-red-50'}`}>
                    {a.status === 0 ? '网络' : a.status}
                  </span>
                </div>
                {a.reason && <div className="text-[12px] text-red-500 ml-[210px] mb-1">{a.reason}</div>}
              </div>
            )
          })}
        </div>
        {errBody && <pre className="mt-3 bg-slate-900 text-slate-200 rounded-lg px-3 py-2.5 mono text-[12px] whitespace-pre-wrap">{errBody}</pre>}
      </div>
      <div>
        <div className="text-[14px] font-semibold">归因</div>
        <div className="grid grid-cols-[92px_1fr] gap-x-3 gap-y-1 text-[13px] mt-2.5">
          <span className="text-slate-400">请求 ID</span><span className="mono">req_{row.id.toString(16).padStart(8, '0')}</span>
          <span className="text-slate-400">Key</span><span className="mono">{row.key}</span>
          <span className="text-slate-400">重试次数</span><span className="mono">{row.retries}</span>
          <span className="text-slate-400">耗时 / 首字</span>
          <span className="mono">{row.durationMs} ms / {row.firstByteMs != null ? row.firstByteMs + ' ms' : '—'}</span>
          <span className="text-slate-400">Tokens</span>
          <span className="mono">{row.prompt != null ? `${row.prompt} / ${row.completion}${row.cacheRead ? `(缓存读 ${row.cacheRead})` : ''}` : '—'}</span>
          <span className="text-slate-400">估算成本</span>
          <span className="mono">{row.cost != null ? '$' + row.cost.toFixed(5) : '—'}</span>
        </div>
        <div className="mt-4">
          <CopyButton text={rowSnapshot(row)} title="复制单请求排障快照" />
        </div>
      </div>
    </div>
  )
}

function rowSnapshot(r: ReqRow): string {
  const lines = [
    `# Ferry 排障快照 · 单请求`,
    `时间: ${new Date(r.ts).toISOString()}`,
    `模型: ${r.model} · Key: ${r.key}`,
    `终态: ${r.status === 0 ? '网络故障' : r.status} · 总耗时 ${r.durationMs} ms`,
    ...r.attempts.map((a, i) =>
      `尝试#${i + 1}: ${a.service}(${a.model}) → ${a.status === 0 ? '网络' : a.status} · ${a.ms} ms${a.reason ? ' · ' + a.reason : ''}`),
  ]
  if (r.prompt != null) lines.push(`Tokens: ${r.prompt}/${r.completion} · 成本 $${r.cost!.toFixed(5)}`)
  return lines.join('\n')
}

function snapshotText(rows: ReqRow[], win: Win): string {
  const s = computeStats(rows)
  const lines = [
    `# Ferry 排障快照 · 窗口 ${win}`,
    `生成时间: ${new Date().toISOString()}`,
    `请求 ${s.total} · 失败 ${s.fail}(${s.errRate}%)`,
    ...CLASSES.filter(c => s.byClass[c.id]).map(c => `- ${c.name}: ${s.byClass[c.id]}`),
  ]
  const fails = rows.filter(r => !r.ok).slice(-10).reverse()
  if (fails.length) {
    lines.push('', '## 最近 10 条失败请求')
    fails.forEach(r => lines.push(
      `${fmtClock(r.ts)} · ${r.model} · ${r.key} · ${r.attempts.map(a => `${a.service}→${a.status === 0 ? '网络' : a.status}`).join(' → ')}`))
  }
  return lines.join('\n')
}
