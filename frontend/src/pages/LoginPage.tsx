import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useQueryClient } from '@tanstack/react-query'
import { loginApi, takeLoginRedirect, errorMessage, RequestError } from '../api'
import { Button } from '../components/ui/Button'
import { Input } from '../components/ui/Input'

/**
 * 登录页（Shell 之外的独立路由）：管理密钥换取服务端会话 Cookie。
 * 会话失效（任意接口 401）会被重定向回这里，登录成功后回跳原页面。
 */
export function LoginPage() {
  const [value, setValue] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState<string | undefined>()
  const navigate = useNavigate()
  const queryClient = useQueryClient()

  const submit = async () => {
    const key = value.trim()
    if (!key) {
      setError('请输入管理密钥')
      return
    }
    setSubmitting(true)
    setError(undefined)
    try {
      await loginApi.login(key)
      // 登录身份可能变化：清掉旧会话遗留的全部缓存数据
      queryClient.clear()
      navigate(takeLoginRedirect(), { replace: true })
    } catch (e) {
      const msg = e instanceof RequestError && e.status === 401
        ? '密钥校验失败：管理面未启用或密钥错误'
        : errorMessage(e)
      setError(msg)
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="min-h-screen flex items-center justify-center bg-[#f6f8fc] px-4">
      {/* 背景装饰：与控制台同款弧形绸带（弱化版） */}
      <svg className="fixed inset-0 w-full h-full pointer-events-none" viewBox="0 0 1440 900" preserveAspectRatio="none" fill="none">
        <defs>
          <linearGradient id="login-wave" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0" stopColor="#e0e7ff" stopOpacity="0.6"/>
            <stop offset="1" stopColor="#e0e7ff" stopOpacity="0"/>
          </linearGradient>
        </defs>
        <path d="M 1440 60 C 1200 40, 1000 80, 850 200 C 700 320, 500 350, 300 280" stroke="url(#login-wave)" strokeWidth="80" strokeLinecap="round" fill="none"/>
      </svg>

      <div className="relative z-10 w-full max-w-sm">
        <div className="flex items-center gap-2.5 mb-6">
          <div className="w-10 h-10 flex items-center justify-center">
            <svg className="w-10 h-10" viewBox="0 0 32 32" fill="none">
              <path d="M16 3L7 13h9V3z" fill="#4F46E5"/>
              <path d="M16 3l9 10h-9V3z" fill="#4F46E5" opacity="0.7"/>
              <path d="M4 18c3 0 5 1 8 1s5-1 8-1 5 1 8 1v7c-3 0-5-1-8-1s-5 1-8 1-5-1-8-1v-7z" fill="#4F46E5" opacity="0.85"/>
            </svg>
          </div>
          <div>
            <div className="font-bold text-[20px] text-[#18243b] tracking-tight">Ferry</div>
            <div className="text-caption text-[#9aa8bd]">AI 网关管理台</div>
          </div>
        </div>

        <div className="bg-white rounded-xl border border-[#e8edf5] shadow-sm p-8 space-y-4">
          <div>
            <h1 className="text-title font-semibold text-[#18243b]">登录</h1>
            <p className="text-caption text-[#9aa8bd] mt-1">输入管理密钥进入管理台</p>
          </div>
          <Input
            type="password"
            label="管理密钥（admin.api-keys）"
            placeholder="sk-…"
            value={value}
            error={error}
            autoFocus
            onChange={e => setValue(e.target.value)}
            onKeyDown={e => { if (e.key === 'Enter') submit() }}
          />
          <p className="text-caption leading-relaxed text-slate-400">
            密钥来自 ferry.yaml 的 <code className="text-slate-500">admin.api-keys</code>，
            登录后仅保留服务端会话，浏览器不再存储密钥。
          </p>
          <Button className="w-full" onClick={submit} loading={submitting}>登录</Button>
        </div>
      </div>
    </div>
  )
}
