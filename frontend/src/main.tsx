import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClientProvider } from '@tanstack/react-query'
import { BrowserRouter, Routes, Route } from 'react-router-dom'
import { queryClient } from './api'
import { Shell } from './Shell'
import { DashboardRoute } from './pages/Dashboard'
import { Stub } from './pages/Stub'
import './index.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <BrowserRouter>
        <Routes>
          <Route element={<Shell />}>
            <Route index element={<DashboardRoute />} />
            <Route path="services" element={<Stub name="供应商" note="需要后端 CRUD API" />} />
            <Route path="models" element={<Stub name="模型" note="需要后端 CRUD API" />} />
            <Route path="routing" element={<Stub name="路由策略" note="需要后端 CRUD API" />} />
            <Route path="keys" element={<Stub name="API Keys" note="需要后端 CRUD API" />} />
            <Route path="logs" element={<Stub name="请求日志" note="需要后端请求日志持久化" />} />
            <Route path="usage" element={<Stub name="用量分析" note="需要时间窗口统计" />} />
            <Route path="finance" element={<Stub name="成本预算" note="需要计费引擎" />} />
            <Route path="settings" element={<Stub name="系统设置" note="需要后端支持" />} />
          </Route>
        </Routes>
      </BrowserRouter>
    </QueryClientProvider>
  </StrictMode>,
)
