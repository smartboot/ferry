/** 时间与到期展示工具 */

/** ISO 时间 → "2026-12-06 14:30"；空值返回 "—" */
export function formatDateTime(iso?: string | null): string {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '—'
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** ISO 时间 → 仅日期 "2026-12-06" */
export function formatDate(iso?: string | null): string {
  if (!iso) return '—'
  return formatDateTime(iso).slice(0, 10)
}

export type ExpiryState = 'none' | 'ok' | 'soon' | 'expired'

export interface ExpiryInfo {
  state: ExpiryState
  /** 徽章文案 */
  label: string
  /** 徽章下方/工具提示的完整时间 */
  full: string
}

/** 到期时间解析：expired=已过期，soon=7 天内到期 */
export function expiryInfo(iso?: string | null): ExpiryInfo {
  if (!iso) return { state: 'none', label: '永久', full: '永不过期' }
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return { state: 'none', label: '永久', full: '永不过期' }
  const now = Date.now()
  const days = (d.getTime() - now) / 86_400_000
  const full = formatDateTime(iso)
  if (days < 0) return { state: 'expired', label: '已过期', full }
  if (days < 7) {
    const dayText = days < 1 ? '今天内' : `${Math.ceil(days)} 天后`
    return { state: 'soon', label: `${dayText}到期`, full }
  }
  return { state: 'ok', label: formatDate(iso), full }
}
