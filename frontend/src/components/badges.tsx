import { Badge } from './ui/Badge'
import { expiryInfo } from '../lib/format'

/** 资源状态徽章（带 7px 状态点，文案与原型一致） */
export function StatusBadge({ status }: { status: string }) {
  if (status === 'active') return <Badge variant="success"><span className="dot dot-green" />启用中</Badge>
  if (status === 'disabled') return <Badge variant="warning"><span className="dot dot-gray" />已停用</Badge>
  if (status === 'revoked') return <Badge variant="destructive"><span className="dot dot-red" />已吊销</Badge>
  return <Badge variant="default">{status}</Badge>
}

/** 协议徽章（文案与原型一致） */
export function ProtocolBadge({ protocol }: { protocol: string }) {
  if (protocol === 'openai') return <Badge variant="info">OpenAI / v1</Badge>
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
