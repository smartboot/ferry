export function Stub({ name, note }: { name: string; note: string }) {
  return (
    <div className="flex flex-col items-center justify-center py-24">
      <div className="w-14 h-14 rounded-xl bg-[var(--color-accent-soft)] text-[var(--color-accent)] flex items-center justify-center mb-4">
        <svg className="w-7 h-7" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
          <circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16.5h.01"/>
        </svg>
      </div>
      <h1 className="text-[17px] font-semibold mb-1">{name}</h1>
      <p className="text-[13px] text-[var(--color-sub)] max-w-[420px] text-center">
        这一页需要后端能力支撑，当前产品范围暂缓。
      </p>
      <span className="mt-3 text-[11px] text-[var(--color-muted)] bg-[var(--color-line-soft)] rounded px-3 py-1">
        前置条件：{note}
      </span>
    </div>
  )
}
