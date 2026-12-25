import { useEffect, useRef } from 'react'
import { NavLink, Navigate, Outlet, useLocation, useNavigate } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Home, Cpu, Network, KeyRound, Coins, Settings, LogOut, FlaskConical, Activity, Server, X, ArrowLeft } from 'lucide-react'
import { adminApi, gatewayInstancesApi, loginApi, rememberLoginTarget, setManagedScope } from './api'

interface NavItem { to: string; name: string; icon: typeof Home; demo?: boolean }

/**
 * 侧栏导航按是否处于网关上下文整体切换：
 * <ul>
 *   <li>控制台态（gw=null）：首页 / 网关实例（入口枢纽）+ 系统区</li>
 *   <li>网关管理态（gw≠null）：只有该网关的业务菜单 + 返回实例列表——专注单网关维护，
 *       控制台级菜单（首页/试调用/系统设置）收起，经「返回」或顶栏 × 退出后恢复</li>
 * </ul>
 * URL 形态 /gw/:gw/...（gw = 'self' | 实例 id）是作用域的权威来源。
 */
const CONSOLE_NAV: { section: string | null; items: NavItem[] }[] = [
  { section: null, items: [
    { to: '/',            name: '首页',      icon: Home },
    { to: '/gateways',    name: '网关实例',  icon: Server },
  ]},
  { section: '系统', items: [
    { to: '/playground',  name: '试调用',     icon: FlaskConical, demo: true },
    { to: '/troubleshoot', name: '值班排障',  icon: Activity, demo: true },
    { to: '/settings',    name: '系统设置',   icon: Settings },
  ]},
]

const gatewayNav = (gw: string): { section: string | null; items: NavItem[] }[] => [
  { section: null, items: [
    { to: '/gateways',    name: '返回实例列表', icon: ArrowLeft },
  ]},
  { section: '网关管理', items: [
    { to: `/gw/${gw}/routing`,  name: '模型 API',  icon: Network },
    { to: `/gw/${gw}/services`, name: '供应商',    icon: Cpu },
    { to: `/gw/${gw}/keys`,     name: '消费者',    icon: KeyRound },
    { to: `/gw/${gw}/pricing`,  name: '模型单价',  icon: Coins },
  ]},
]

/** 当前 URL 的网关上下文：null = 未进入；'self' = 本网关；数字串 = 被纳管实例 id */
function currentGateway(pathname: string): string | null {
  const m = pathname.match(/^\/gw\/([^/]+)/)
  return m ? m[1] : null
}

export function Shell() {
  const navigate = useNavigate()
  const location = useLocation()
  const queryClient = useQueryClient()
  const gw = currentGateway(location.pathname)

  // 会话门：探测一次 /admin/status（会话 Cookie 自动携带）。true = 已登录渲染控制台；
  // false（401 = 未登录/会话失效）→ 记录回跳地址并退出到登录页；探测中渲染空白页
  // （避免控制台闪现后跳走）。网关错误（后端不可达等）不触发重定向，由页面查询自行展示。
  const { data: sessionOk, isError: sessionDenied } = useQuery({
    queryKey: ['session'],
    queryFn: async () => {
      try {
        await adminApi.status()
        return true
      } catch (e) {
        if (e instanceof Error && 'status' in e && (e as { status: number }).status === 401) {
          return false
        }
        throw e
      }
    },
    retry: false,
    staleTime: Infinity,
    refetchOnWindowFocus: false,
  })

  // 当前登录账户（侧栏底部展示）；会话门通过后才请求
  const { data: me } = useQuery({
    queryKey: ['admin-me'],
    queryFn: () => adminApi.me(),
    enabled: sessionOk === true,
    staleTime: Infinity,
  })

  const logout = useMutation({
    mutationFn: loginApi.logout,
    onSuccess: () => {
      queryClient.clear()
      navigate('/login', { replace: true })
    },
  })

  // 实例名解析（业务区标题与顶栏 chip 显示用）；本网关不需要实例列表。
  // 仅在已确认登录后启用——未登录时实例列表的 401 会触发 request() 的登录页重定向，
  // 与会话门抢导航。
  const { data: instancesData } = useQuery({
    queryKey: ['gateway-instances'],
    queryFn: () => gatewayInstancesApi.list(),
    enabled: sessionOk === true && gw != null && gw !== 'self',
  })
  const currentInstance = gw != null && gw !== 'self'
    ? instancesData?.items.find(g => String(g.id) === gw) ?? null
    : null
  const gwName = gw == null ? null : gw === 'self' ? '本网关' : (currentInstance?.name ?? '实例')

  // URL 是作用域权威来源：驱动 api 层的 gatewayId 注入（选中实例后同一套资源接口
  // 带网关 ID 转发）；变化时清查询缓存（资源页 queryKey 不含作用域，清缓存保证
  // 换网关后立即拉新数据）
  const prevGw = useRef(gw)
  useEffect(() => {
    if (prevGw.current !== gw) {
      prevGw.current = gw
      queryClient.removeQueries()
    }
    setManagedScope(gw != null && gw !== 'self' ? Number(gw) : null)
  }, [gw])  // eslint-disable-line react-hooks/exhaustive-deps

  // 进入的实例已被解除纳管 → 回到实例列表（宁可不展示错源的数据）
  useEffect(() => {
    if (gw != null && gw !== 'self' && instancesData != null && !currentInstance) {
      navigate('/gateways', { replace: true })
    }
  }, [instancesData])  // eslint-disable-line react-hooks/exhaustive-deps

  if (sessionDenied || sessionOk === false) {
    rememberLoginTarget()
    return <Navigate to="/login" replace />
  }
  if (sessionOk == null) {
    return <div className="h-screen bg-[#f6f8fc]" />
  }

  return (
    <div className="flex h-screen relative overflow-hidden bg-[#f6f8fc]">
      {/* ---- 背景装饰：细弧形绸带（参考图效果） ---- */}
      <svg className="absolute inset-0 w-full h-full pointer-events-none" viewBox="0 0 1440 900" preserveAspectRatio="none" fill="none">
        <defs>
          <linearGradient id="wave-a" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0" stopColor="#e0e7ff" stopOpacity="0.6"/>
            <stop offset="0.5" stopColor="#ddd6fe" stopOpacity="0.3"/>
            <stop offset="1" stopColor="#e0e7ff" stopOpacity="0"/>
          </linearGradient>
          <linearGradient id="wave-b" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0" stopColor="#c7d2fe" stopOpacity="0.4"/>
            <stop offset="1" stopColor="#ddd6fe" stopOpacity="0"/>
          </linearGradient>
          <linearGradient id="wave-c" x1="0" y1="0" x2="1" y2="0">
            <stop offset="0" stopColor="#a5b4fc" stopOpacity="0.25"/>
            <stop offset="1" stopColor="#c7d2fe" stopOpacity="0"/>
          </linearGradient>
        </defs>
        <path d="M 1440 60 C 1200 40, 1000 80, 850 200 C 700 320, 500 350, 300 280" stroke="url(#wave-a)" strokeWidth="80" strokeLinecap="round" fill="none"/>
        <path d="M 1440 120 C 1150 90, 950 140, 800 260 C 650 380, 450 400, 250 330" stroke="url(#wave-b)" strokeWidth="50" strokeLinecap="round" fill="none"/>
        <path d="M 1440 180 C 1100 140, 900 200, 750 320 C 600 440, 400 450, 200 380" stroke="url(#wave-c)" strokeWidth="35" strokeLinecap="round" fill="none"/>
      </svg>

      {/* ---- 侧栏：230px，白色背景，极浅边框 ---- */}
      <aside className="w-[230px] shrink-0 relative z-10 bg-white border-r border-[#e8edf5] flex flex-col">
        <div className="h-[60px] px-5 flex items-center gap-2.5">
          <div className="w-8 h-8 flex items-center justify-center">
            <svg className="w-8 h-8" viewBox="0 0 32 32" fill="none">
              <path d="M16 3L7 13h9V3z" fill="#4F46E5"/>
              <path d="M16 3l9 10h-9V3z" fill="#4F46E5" opacity="0.7"/>
              <path d="M4 18c3 0 5 1 8 1s5-1 8-1 5 1 8 1v7c-3 0-5-1-8-1s-5 1-8 1-5-1-8-1v-7z" fill="#4F46E5" opacity="0.85"/>
            </svg>
          </div>
          <div>
            <div className="font-bold text-title text-[#18243b] tracking-tight">Ferry</div>
            <div className="text-caption text-[#9aa8bd] -mt-0.5">AI 网关管理台</div>
          </div>
        </div>

        <nav className="px-3 pt-2 flex-1 overflow-y-auto">
          {(gw == null ? CONSOLE_NAV : gatewayNav(gw)).map((g, gi) => {
            const section = g.section
            const items = g.items
            return (
              <div key={gi} className="mb-2">
                {section && (
                  <div className="text-caption text-[#9aa8bd] px-3 mb-1 font-medium uppercase tracking-wider truncate" title={gwName ?? section}>
                    {section === '网关管理' && gwName ? `${section} · ${gwName}` : section}
                  </div>
                )}
                {items.map(i => (
                  <NavLink
                    key={i.to}
                    to={i.to}
                    end={i.to === '/'}
                    className={({ isActive }) =>
                      `flex items-center gap-2.5 px-3 py-[9px] rounded-lg text-title mb-0.5 transition-all ${
                        isActive
                          ? 'bg-[#4F46E5] text-white font-medium'
                          : 'text-[#71809a] hover:bg-[#f6f8fc] hover:text-[#18243b]'
                      }`
                    }
                  >
                    {({ isActive }) => (
                      <>
                        <i.icon className="w-[18px] h-[18px]" />
                        <span>{i.name}</span>
                        {i.demo && (
                          <span className={`ml-auto text-caption px-1.5 py-0.5 rounded ${
                            isActive ? 'bg-white/25 text-white' : 'bg-amber-50 text-amber-700 border border-amber-200'
                          }`}>演示</span>
                        )}
                      </>
                    )}
                  </NavLink>
                ))}
              </div>
            )
          })}
        </nav>

        {/* 侧栏底部：登录会话（会话门已保证有效；点击退出到登录页） */}
        <div className="px-3 py-3 border-t border-[#e8edf5]">
          <button
            onClick={() => logout.mutate()}
            disabled={logout.isPending}
            className="w-full flex items-center gap-2.5 px-2 py-1.5 rounded-lg hover:bg-[#f6f8fc] transition-colors disabled:opacity-60"
            title="退出登录（使当前会话失效）"
          >
            <LogOut className="w-4 h-4 text-[#71809a]" />
            <span className="flex-1 min-w-0 text-left">
              <span className="block text-body font-medium text-[#18243b] truncate">{me?.displayName || me?.username || '已登录'}</span>
              <span className="block text-caption text-[#9aa8bd]">{me?.username ? `${me.username} · 点击退出` : '点击退出 · 会话随空闲超时'}</span>
            </span>
          </button>
        </div>
      </aside>

      {/* ---- 主区 ---- */}
      <div className="flex-1 flex flex-col min-w-0 relative z-10">
        <header className="h-[56px] shrink-0 bg-white/60 backdrop-blur-xl border-b border-[#e8edf5] flex items-center px-6 gap-4">
          <div className="flex-1" />
          {/* 网关上下文 chip：进入网关管理后显示，退出回实例列表 */}
          {gw != null && (
            <div className="flex items-center gap-2 px-3 py-1.5 rounded-lg border border-[#dbeafe] bg-[#EFF6FF] text-body"
              title="正在维护的网关（资源页的数据源）">
              <Server className="w-3.5 h-3.5 text-[#4F46E5]" />
              <span className="font-medium text-[#1e40af] max-w-[180px] truncate">{gwName}</span>
              {gw !== 'self' && (
                <span className={`w-1.5 h-1.5 rounded-full ${currentInstance?.online ? 'bg-[#24B47E]' : 'bg-[#EF4444]'}`} />
              )}
              <button
                onClick={() => navigate('/gateways')}
                className="ml-1 w-5 h-5 flex items-center justify-center rounded hover:bg-[#dbeafe] text-[#1e40af]/60 hover:text-[#1e40af] transition-colors"
                title="退出网关管理，返回实例列表"
              >
                <X className="w-3 h-3" />
              </button>
            </div>
          )}
          <button
            onClick={() => navigate('/settings')}
            className="flex items-center gap-2 px-3 py-1.5 rounded-lg hover:bg-[#f6f8fc] text-body text-[#71809a] transition-colors"
          >
            <Settings className="w-4 h-4" />
            系统设置
          </button>
        </header>

        <main className="flex-1 overflow-y-auto px-8 py-6 pb-10">
          <div className="w-full max-w-[1440px] mx-auto">
            <Outlet />
          </div>
        </main>
      </div>
    </div>
  )
}
