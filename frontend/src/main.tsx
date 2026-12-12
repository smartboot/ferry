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
import { PlaygroundPage } from './pages/PlaygroundPage'
import { TroubleshootPage } from './pages/TroubleshootPage'
import { ToastProvider } from './components/ui/Toast'
import './index.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <ToastProvider>
        <HashRouter>
          <Routes>
            <Route element={<Shell />}>
              <Route index element={<DashboardRoute />} />
              <Route path="services" element={<ProviderPage />} />
              <Route path="keys" element={<ApiKeyPage />} />
              <Route path="routing" element={<ModelApiPage />} />
              <Route path="pricing" element={<PricingPage />} />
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
