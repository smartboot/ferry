import { useState } from 'react'
import { NavLink, Outlet, useNavigate } from 'react-router-dom'
import { Home, Cpu, Network, KeyRound, Coins, Settings, Lock, LockOpen, FlaskConical, Activity } from 'lucide-react'
import { hasAdminKey } from './api'
import { AdminKeyDialog } from './components/AdminKeyDialog'

interface NavItem { to: string; name: string; icon: typeof Home; demo?: boolean }

const NAV: { section: string; items: NavItem[] }[] = [
  { section: '', items: [
    { to: '/',            name: '首页',      icon: Home },
  ]},
  { section: '业务', items: [
    { to: '/services',    name: '供应商',  icon: Cpu },
    { to: '/keys',        name: 'API Keys',  icon: KeyRound },
    { to: '/routing',     name: 'Model API',  icon: Network },
    { to: '/playground',  name: '试调用',     icon: FlaskConical, demo: true },
  ]},
  { section: '系统', items: [
    { to: '/pricing',     name: '模型单价',  icon: Coins },
    { to: '/troubleshoot', name: '值班排障',  icon: Activity, demo: true },
    { to: '/settings',    name: '系统设置',  icon: Settings },
  ]},
]

export function Shell() {
  const [keyDialogOpen, setKeyDialogOpen] = useState(false)
  const navigate = useNavigate()
  const keyReady = hasAdminKey()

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
              <path d="M16 3L7 13h9V3z" fill="#3478F6"/>
              <path d="M16 3l9 10h-9V3z" fill="#3478F6" opacity="0.7"/>
              <path d="M4 18c3 0 5 1 8 1s5-1 8-1 5 1 8 1v7c-3 0-5-1-8-1s-5 1-8 1-5-1-8-1v-7z" fill="#3478F6" opacity="0.85"/>
            </svg>
          </div>
          <div>
            <div className="font-bold text-[15px] text-[#18243b] tracking-tight">Ferry</div>
            <div className="text-[10px] text-[#9aa8bd] -mt-0.5">AI 网关管理台</div>
          </div>
        </div>

        <nav className="px-3 pt-2 flex-1 overflow-y-auto">
          {NAV.map((g, gi) => (
            <div key={gi} className="mb-2">
              {g.section && <div className="text-[10px] text-[#9aa8bd] px-3 mb-1 font-medium uppercase tracking-wider">{g.section}</div>}
              {g.items.map(i => (
                <NavLink
                  key={i.to}
                  to={i.to}
                  end={i.to === '/'}
                  className={({ isActive }) =>
                    `flex items-center gap-2.5 px-3 py-[9px] rounded-lg text-[14px] mb-0.5 transition-all ${
                      isActive
                        ? 'bg-[#3478F6] text-white font-medium'
                        : 'text-[#71809a] hover:bg-[#f6f8fc] hover:text-[#18243b]'
                    }`
                  }
                >
                  {({ isActive }) => (
                    <>
                      <i.icon className="w-[18px] h-[18px]" />
                      <span>{i.name}</span>
                      {i.demo && (
                        <span className={`ml-auto text-[9px] px-1.5 py-0.5 rounded ${
                          isActive ? 'bg-white/25 text-white' : 'bg-amber-50 text-amber-700 border border-amber-200'
                        }`}>演示</span>
                      )}
                    </>
                  )}
                </NavLink>
              ))}
            </div>
          ))}
        </nav>

        {/* 侧栏底部：管理密钥状态（真实状态，点击设置） */}
        <div className="px-3 py-3 border-t border-[#e8edf5]">
          <button
            onClick={() => setKeyDialogOpen(true)}
            className="w-full flex items-center gap-2.5 px-2 py-1.5 rounded-lg hover:bg-[#f6f8fc] transition-colors"
            title={keyReady ? '管理密钥已配置' : '未配置管理密钥——管理接口将被拒绝（404）'}
          >
            {keyReady ? (
              <Lock className="w-4 h-4 text-[#24B47E]" />
            ) : (
              <LockOpen className="w-4 h-4 text-[#F5A623]" />
            )}
            <span className="flex-1 min-w-0 text-left">
              <span className="block text-[12px] font-medium text-[#18243b]">
                {keyReady ? '管理密钥已配置' : '未配置管理密钥'}
              </span>
              <span className="block text-[10px] text-[#9aa8bd]">点击设置 · admin.api-keys</span>
            </span>
          </button>
        </div>
      </aside>

      {/* ---- 主区 ---- */}
      <div className="flex-1 flex flex-col min-w-0 relative z-10">
        <header className="h-[56px] shrink-0 bg-white/60 backdrop-blur-xl border-b border-[#e8edf5] flex items-center px-6 gap-4">
          <div className="flex-1" />
          {!keyReady && (
            <button
              onClick={() => setKeyDialogOpen(true)}
              className="flex items-center gap-2 px-3.5 py-1.5 rounded-lg bg-amber-50 border border-amber-200 text-[12px] text-amber-700 hover:bg-amber-100 transition-colors"
            >
              <LockOpen className="w-3.5 h-3.5" />
              配置管理密钥后即可管理
            </button>
          )}
          <button
            onClick={() => navigate('/settings')}
            className="flex items-center gap-2 px-3 py-1.5 rounded-lg hover:bg-[#f6f8fc] text-[12px] text-[#71809a] transition-colors"
          >
            <Settings className="w-4 h-4" />
            系统设置
          </button>
        </header>

        <main className="flex-1 overflow-y-auto px-8 py-6">
          <div className="w-full">
            <Outlet />
          </div>
        </main>
      </div>

      <AdminKeyDialog open={keyDialogOpen} onOpenChange={setKeyDialogOpen} />
    </div>
  )
}
