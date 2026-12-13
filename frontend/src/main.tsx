import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClientProvider } from '@tanstack/react-query'
import { HashRouter, Routes, Route, Navigate } from 'react-router-dom'
import { queryClient } from './api'
import { Shell } from './Shell'
import { DashboardRoute } from './pages/Dashboard'
import { ProviderPage } from './pages/ProviderPage'
import { ApiKeyPage } from './pages/ApiKeyPage'
import { ModelApiPage } from './pages/ModelApiPage'
import { SettingsPage } from './pages/SettingsPage'
import { PricingPage } from './pages/PricingPage'
import { GatewayInstancePage } from './pages/GatewayInstancePage'
import { PlaygroundPage } from './pages/PlaygroundPage'
import { TroubleshootPage } from './pages/TroubleshootPage'
import { LoginPage } from './pages/LoginPage'
import { ToastProvider } from './components/ui/Toast'
import './index.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <ToastProvider>
        <HashRouter>
          <Routes>
            {/* 登录页：独立于 Shell（未登录也可见）；会话失效时所有请求 401 → 回到这里 */}
            <Route path="login" element={<LoginPage />} />
            <Route element={<Shell />}>
              <Route index element={<DashboardRoute />} />
              {/* 网关管理界面：/gw/:gw/...（gw = 'self' | 被纳管实例 id）。
                  业务资源页只在网关上下文内存在，从「网关实例」页的「进入管理」进入 */}
              <Route path="gw/:gw" element={<Navigate to="routing" replace />} />
              <Route path="gw/:gw/routing" element={<ModelApiPage />} />
              <Route path="gw/:gw/services" element={<ProviderPage />} />
              <Route path="gw/:gw/keys" element={<ApiKeyPage />} />
              <Route path="gw/:gw/pricing" element={<PricingPage />} />
              <Route path="gateways" element={<GatewayInstancePage />} />
              {/* 旧扁平路径（历史书签）→ 本网关上下文 */}
              <Route path="routing" element={<Navigate to="/gw/self/routing" replace />} />
              <Route path="services" element={<Navigate to="/gw/self/services" replace />} />
              <Route path="keys" element={<Navigate to="/gw/self/keys" replace />} />
              <Route path="pricing" element={<Navigate to="/gw/self/pricing" replace />} />
              <Route path="playground" element={<PlaygroundPage />} />
              <Route path="troubleshoot" element={<TroubleshootPage />} />
              <Route path="settings" element={<SettingsPage />} />
              {/* 未知路径回首页（而非渲染空 Shell） */}
              <Route path="*" element={<Navigate to="/" replace />} />
            </Route>
          </Routes>
        </HashRouter>
      </ToastProvider>
    </QueryClientProvider>
  </StrictMode>,
)
