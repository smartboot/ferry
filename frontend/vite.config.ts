import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'
import tailwindcss from '@tailwindcss/vite'

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    port: 5173,
    // 同时监听 IPv4/IPv6：默认只绑 localhost(::1)，127.0.0.1 打开会拒绝连接
    host: true,
    proxy: {
      '/admin': 'http://127.0.0.1:8080',
      '/api': 'http://127.0.0.1:8080',
      // 登录会话端点（同源代理转发，Cookie 正常回传浏览器）
      '/login': 'http://127.0.0.1:8080',
      '/logout': 'http://127.0.0.1:8080',
    },
  },
})
