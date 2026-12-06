import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClientProvider } from '@tanstack/react-query'
import { BrowserRouter, Routes, Route } from 'react-router-dom'
import { queryClient } from './api'
import { Shell } from './Shell'
import { DashboardRoute } from './pages/Dashboard'
import { ProviderPage } from './pages/ProviderPage'
import { ModelPage } from './pages/ModelPage'
import { ApiKeyPage } from './pages/ApiKeyPage'
import { ModelApiPage } from './pages/ModelApiPage'
import { Stub } from './pages/Stub'
import { ToastProvider } from './components/ui/Toast'
import './index.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <ToastProvider>
        <BrowserRouter>
          <Routes>
            <Route element={<Shell />}>
              <Route index element={<DashboardRoute />} />
              <Route path="services" element={<ProviderPage />} />
              <Route path="models" element={<ModelPage />} />
              <Route path="keys" element={<ApiKeyPage />} />
              <Route path="routing" element={<ModelApiPage />} />
              <Route path="logs" element={<Stub name="请求日志" note="需要后端请求日志持久化" />} />
              <Route path="usage" element={<Stub name="用量分析" note="需要时间窗口统计" />} />
              <Route path="finance" element={<Stub name="成本预算" note="需要计费引擎" />} />
              <Route path="settings" element={<Stub name="系统设置" note="需要后端支持" />} />
            </Route>
          </Routes>
        </BrowserRouter>
      </ToastProvider>
    </QueryClientProvider>
  </StrictMode>,
)
