import { Badge } from './ui/Badge'
import { expiryInfo } from '../lib/format'

/** 资源状态徽章（active / disabled / revoked 及兜底展示原始值） */
export function StatusBadge({ status }: { status: string }) {
  if (status === 'active') return <Badge variant="success">启用</Badge>
  if (status === 'disabled') return <Badge variant="warning">停用</Badge>
  if (status === 'revoked') return <Badge variant="destructive">已吊销</Badge>
  return <Badge variant="secondary">{status}</Badge>
}

/** 协议徽章 */
export function ProtocolBadge({ protocol }: { protocol: string }) {
  if (protocol === 'openai') return <Badge variant="info">OpenAI 兼容</Badge>
  if (protocol === 'anthropic') return <Badge variant="secondary">Anthropic</Badge>
  return <Badge variant="default">{protocol}</Badge>
}

/** 到期徽章：永久 / 日期 / 临期（橙）/ 已过期（红） */
export function ExpiryBadge({ expiresAt }: { expiresAt?: string | null }) {
  const info = expiryInfo(expiresAt)
  if (info.state === 'none') return <span className="text-slate-400">永久</span>
  if (info.state === 'expired') return <Badge variant="destructive" title={info.full}>{info.label}</Badge>
  if (info.state === 'soon') return <Badge variant="warning" title={info.full}>{info.label}</Badge>
  return <span className="text-slate-500 tabular-nums" title={info.full}>{info.label}</span>
}
