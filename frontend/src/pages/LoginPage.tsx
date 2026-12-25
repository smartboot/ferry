import { useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useQueryClient } from '@tanstack/react-query'
import { AlertCircle, Eye, EyeOff, KeyRound, LogIn, UserRound } from 'lucide-react'
import { loginApi, takeLoginRedirect, errorMessage, RequestError } from '../api'
import { Button } from '../components/ui/Button'

/** Ferry 品牌标识 */
function BrandMark({ className = 'w-10 h-10' }: { className?: string }) {
  return (
    <svg className={className} viewBox="0 0 32 32" fill="none" aria-hidden="true">
      <path d="M16 3L7 13h9V3z" fill="currentColor" />
      <path d="M16 3l9 10h-9V3z" fill="currentColor" opacity="0.72" />
      <path d="M4 18c3 0 5 1 8 1s5-1 8-1 5 1 8 1v7c-3 0-5-1-8-1s-5 1-8 1-5-1-8-1v-7z" fill="currentColor" opacity="0.88" />
    </svg>
  )
}

/**
 * 登录页（Shell 之外的独立路由）：管理员账户（用户名 + 密码）换取服务端会话 Cookie。
 * 会话失效（任意接口 401）会被重定向回这里，登录成功后回跳原页面。
 */
export function LoginPage() {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [visible, setVisible] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState<string | undefined>()
  const navigate = useNavigate()
  const queryClient = useQueryClient()

  const submit = async () => {
    if (submitting) return
    const name = username.trim()
    if (!name) {
      setError('请输入用户名')
      return
    }
    if (!password) {
      setError('请输入密码')
      return
    }
    setSubmitting(true)
    setError(undefined)
    try {
      await loginApi.login(name, password)
      // 登录身份可能变化：清掉旧会话遗留的全部缓存数据
      queryClient.clear()
      navigate(takeLoginRedirect(), { replace: true })
    } catch (e) {
      const msg = e instanceof RequestError && e.status === 401
        ? '用户名或密码错误'
        : errorMessage(e)
      setError(msg)
    } finally {
      setSubmitting(false)
    }
  }

  const inputClass = (invalid: boolean) =>
    'h-9 w-full rounded-lg border bg-white pl-9 text-body text-[#18243b] outline-none transition-all placeholder:text-[#a8b3c4] ' +
    (invalid
      ? 'border-[#fca5a5] focus:border-[#ef4444] focus:shadow-[0_0_0_3px_rgba(239,68,68,0.1)]'
      : 'border-[#dfe5ef] hover:border-[#cbd5e1] focus:border-[#a5b4fc] focus:shadow-[0_0_0_3px_rgba(79,70,229,0.1)]')

  return (
    <div className="relative flex min-h-screen items-center justify-center overflow-hidden bg-[#f6f8fc] px-5 py-10">
      {/* 背景装饰：与控制台同源的弧形绸带 */}
      <svg className="pointer-events-none absolute inset-0 h-full w-full" viewBox="0 0 1440 900" preserveAspectRatio="none" fill="none" aria-hidden="true">
        <defs>
          <linearGradient id="login-wave" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0" stopColor="#e0e7ff" stopOpacity="0.6" />
            <stop offset="1" stopColor="#e0e7ff" stopOpacity="0" />
          </linearGradient>
        </defs>
        <path d="M 1440 60 C 1200 40, 1000 80, 850 200 C 700 320, 500 350, 300 280" stroke="url(#login-wave)" strokeWidth="80" strokeLinecap="round" />
      </svg>

      <div className="relative z-10 w-full max-w-[380px]">
        <div className="mb-6 flex items-center gap-3">
          <BrandMark className="h-10 w-10 text-[#4F46E5]" />
          <div>
            <div className="text-[20px] font-bold leading-tight tracking-[-0.02em] text-[#18243b]">Ferry</div>
            <div className="text-caption text-[#9aa8bd]">AI 网关管理台</div>
          </div>
        </div>

        <div className="rounded-[14px] border border-[#e8edf5] bg-white p-7 shadow-[0_8px_30px_rgba(16,24,40,0.06)]">
          <h1 className="text-[16px] font-semibold text-[#18243b]">登录</h1>
          <p className="mb-5 mt-1 text-caption text-[#9aa8bd]">使用管理员账户进入管理台</p>

          <form
            noValidate
            onSubmit={e => {
              e.preventDefault()
              submit()
            }}
          >
            <label htmlFor="login-username" className="mb-1.5 block text-body font-medium text-[#334155]">
              用户名
            </label>
            <div className="relative">
              <UserRound className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-[#9aa8bd]" strokeWidth={1.9} />
              <input
                id="login-username"
                type="text"
                className={inputClass(!!error) + ' pr-3'}
                placeholder="admin"
                value={username}
                autoFocus
                autoComplete="username"
                aria-invalid={error ? true : undefined}
                aria-describedby={error ? 'login-error' : undefined}
                onChange={e => {
                  setUsername(e.target.value)
                  if (error) setError(undefined)
                }}
              />
            </div>

            <label htmlFor="login-password" className="mb-1.5 mt-3.5 block text-body font-medium text-[#334155]">
              密码
            </label>
            <div className="relative">
              <KeyRound className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-[#9aa8bd]" strokeWidth={1.9} />
              <input
                id="login-password"
                type={visible ? 'text' : 'password'}
                className={inputClass(!!error) + ' pr-10'}
                placeholder="请输入密码"
                value={password}
                autoComplete="current-password"
                aria-invalid={error ? true : undefined}
                aria-describedby={error ? 'login-error' : undefined}
                onChange={e => {
                  setPassword(e.target.value)
                  if (error) setError(undefined)
                }}
              />
              <button
                type="button"
                onClick={() => setVisible(v => !v)}
                aria-label={visible ? '隐藏密码' : '显示密码'}
                className="absolute right-2 top-1/2 -translate-y-1/2 rounded-md p-1.5 text-[#9aa8bd] transition-colors hover:bg-[#f6f8fc] hover:text-[#43506b]"
              >
                {visible ? <EyeOff className="h-4 w-4" strokeWidth={1.9} /> : <Eye className="h-4 w-4" strokeWidth={1.9} />}
              </button>
            </div>
            {error && (
              <p id="login-error" className="mt-1.5 flex items-start gap-1.5 text-caption text-[#dc2626]">
                <AlertCircle className="mt-[1px] h-3.5 w-3.5 shrink-0" strokeWidth={2} />
                <span>{error}</span>
              </p>
            )}

            <p className="mb-[18px] mt-3 text-caption leading-[1.7] text-[#9aa8bd]">
              首次启动自动创建 <code className="rounded bg-black/5 px-[5px] py-px font-mono text-[11.5px] text-[#71809a]">admin</code> 账户，初始密码见服务启动日志；登录后可在「系统设置」中修改密码。
            </p>

            <Button type="submit" className="w-full" loading={submitting}>
              {!submitting && <LogIn className="h-[15px] w-[15px]" strokeWidth={1.9} />}
              登录
            </Button>
          </form>
        </div>
      </div>
    </div>
  )
}
