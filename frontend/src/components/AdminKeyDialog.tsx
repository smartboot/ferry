import { useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { getAdminKey, setAdminKey, hasAdminKey } from '../api'
import { Button } from './ui/Button'
import { Input } from './ui/Input'
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from './ui/Dialog'
import { useToast } from './ui/Toast'

/** 管理密钥弹窗：录入 / 校验 / 清除。校验通过后刷新所有查询。 */
export function AdminKeyDialog({ open, onOpenChange }: { open: boolean; onOpenChange: (v: boolean) => void }) {
  const [value, setValue] = useState(getAdminKey())
  const [verifying, setVerifying] = useState(false)
  const [error, setError] = useState<string | undefined>()
  const toast = useToast()
  const queryClient = useQueryClient()

  const save = async () => {
    const key = value.trim()
    if (!key) {
      setError('请输入管理密钥')
      return
    }
    setVerifying(true)
    setError(undefined)
    try {
      // 用候选密钥直接探活（不落 localStorage 先）：通过才能保存
      const r = await fetch('/admin/status', { headers: { Authorization: 'Bearer ' + key } })
      if (!r.ok) throw new Error('verify failed')
      setAdminKey(key)
      toast.success('管理密钥已保存')
      onOpenChange(false)
      queryClient.invalidateQueries()
    } catch {
      setError('密钥校验失败：管理面未启用或密钥错误（后端统一返回 404，不暴露管理面存在性）')
    } finally {
      setVerifying(false)
    }
  }

  const clear = () => {
    setAdminKey('')
    setValue('')
    toast.success('已清除管理密钥')
    onOpenChange(false)
    queryClient.invalidateQueries()
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>管理密钥</DialogTitle>
        </DialogHeader>
        <div className="px-6 py-4 space-y-3">
          <Input
            type="password"
            label="管理密钥（admin.api-keys）"
            placeholder="sk-…"
            value={value}
            error={error}
            onChange={e => setValue(e.target.value)}
            onKeyDown={e => { if (e.key === 'Enter') save() }}
          />
          <p className="text-[11px] leading-relaxed text-slate-400">
            密钥来自 ferry.yaml 的 <code className="text-slate-500">admin.api-keys</code>，
            保存在浏览器 localStorage，仅用于本管理台的接口鉴权。
          </p>
        </div>
        <DialogFooter>
          {hasAdminKey() && (
            <Button variant="outline" onClick={clear}>清除</Button>
          )}
          <Button onClick={save} loading={verifying}>保存并校验</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
