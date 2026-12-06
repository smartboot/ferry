import { NavLink, Outlet } from 'react-router-dom'
import {
  Home, Boxes, Cpu, Network, Receipt, Target,
  BarChart3, Users, Settings, Bell, Search, ChevronRight
} from 'lucide-react'

interface NavItem { to: string; name: string; icon: typeof Home }

const NAV: { section: string; items: NavItem[] }[] = [
  { section: '', items: [
    { to: '/',            name: '首页',      icon: Home },
  ]},
  { section: '业务', items: [
    { to: '/scenarios',   name: '场景管理',  icon: Boxes },
    { to: '/models',      name: '模型管理',  icon: Cpu },
    { to: '/api-gateway', name: 'API 网关',  icon: Network },
  ]},
  { section: '财务', items: [
    { to: '/cost',        name: '费用管理',  icon: Receipt },
    { to: '/budget',      name: '预算管理',  icon: Target },
    { to: '/analysis',    name: '数据分析',  icon: BarChart3 },
  ]},
  { section: '系统', items: [
    { to: '/team',        name: '团队与权限', icon: Users },
    { to: '/settings',    name: '系统设置',  icon: Settings },
  ]},
]

export function Shell() {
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
            <div className="font-bold text-[15px] text-[#18243b] tracking-tight">Ferry AI</div>
            <div className="text-[10px] text-[#9aa8bd] -mt-0.5">企业智能管理平台</div>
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
                  <i.icon className="w-[18px] h-[18px]" />
                  <span>{i.name}</span>
                </NavLink>
              ))}
            </div>
          ))}

          <div className="mt-4 mx-2 p-4 rounded-xl bg-gradient-to-br from-blue-50/60 to-purple-50/60 border border-blue-100/50">
            <div className="text-[13px] font-semibold text-slate-700 mb-1">让 AI 更有价值</div>
            <div className="text-[11px] text-slate-400 mb-2.5">从 Ferry 开始</div>
            <button className="text-[11px] text-[#3478F6] font-medium flex items-center gap-1 hover:gap-1.5 transition-all">
              了解更多 <ChevronRight className="w-3 h-3" />
            </button>
          </div>
        </nav>

        <div className="px-3 py-3 border-t border-[#e8edf5]">
          <div className="flex items-center gap-2.5 px-2 py-1.5 rounded-lg hover:bg-[#f6f8fc] cursor-pointer">
            <div className="w-8 h-8 rounded-full bg-gradient-to-br from-blue-400 to-purple-400 flex items-center justify-center text-white text-[11px] font-bold">张</div>
            <div className="flex-1 min-w-0">
              <div className="text-[12px] font-medium text-[#18243b] truncate">张三</div>
              <div className="text-[10px] text-[#9aa8bd]">企业管理员</div>
            </div>
            <ChevronRight className="w-3.5 h-3.5 text-slate-300" />
          </div>
        </div>
      </aside>

      {/* ---- 主区 ---- */}
      <div className="flex-1 flex flex-col min-w-0 relative z-10">
        <header className="h-[56px] shrink-0 bg-white/60 backdrop-blur-xl border-b border-[#e8edf5] flex items-center px-6 gap-4">
          <div className="flex-1 max-w-[420px] relative">
            <Search className="w-4 h-4 text-[#9aa8bd] absolute left-3.5 top-1/2 -translate-y-1/2" />
            <input
              type="text"
              placeholder="搜索功能、模型或场景..."
              className="w-full pl-10 pr-14 py-2 text-[13px] bg-white border border-[#e8edf5] rounded-lg focus:outline-none focus:border-[#3478F6] focus:ring-2 focus:ring-blue-100/50 placeholder:text-[#9aa8bd]"
            />
            <kbd className="absolute right-3.5 top-1/2 -translate-y-1/2 text-[10px] text-[#9aa8bd] bg-white border border-[#e8edf5] rounded px-1.5 py-0.5">⌘K</kbd>
          </div>
          <div className="flex-1" />
          <button className="relative w-9 h-9 rounded-lg hover:bg-[#f6f8fc] flex items-center justify-center transition-colors">
            <Bell className="w-[18px] h-[18px] text-[#71809a]" />
            <span className="absolute top-2 right-2 w-[7px] h-[7px] rounded-full bg-red-400 border-2 border-white" />
          </button>
          <div className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg hover:bg-[#f6f8fc] cursor-pointer transition-colors">
            <span className="text-[13px] font-medium text-[#71809a]">星辰科技</span>
            <svg className="w-3.5 h-3.5 text-[#9aa8bd]" fill="none" stroke="currentColor" strokeWidth="2" viewBox="0 0 24 24"><path d="M6 9l6 6 6-6"/></svg>
          </div>
        </header>

        <main className="flex-1 overflow-y-auto px-8 py-6">
          <div className="w-full">
            <Outlet />
          </div>
        </main>
      </div>
    </div>
  )
}
