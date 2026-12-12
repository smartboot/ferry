/**
 * 剪贴板复制，带回退：管理台经 http 非 localhost 访问（非安全上下文）时
 * navigator.clipboard 不存在，降级 document.execCommand（textarea + select）。
 * 返回是否复制成功，调用方据此决定提示（失败不静默，提示手动复制）。
 */
export async function copyText(text: string): Promise<boolean> {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 权限拒绝等，落到 execCommand 再试一次
    }
  }

  try {
    const ta = document.createElement('textarea')
    ta.value = text
    // 移出可视区但保持可聚焦；避免页面滚动跳动
    ta.style.position = 'fixed'
    ta.style.top = '-1000px'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.focus()
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}
