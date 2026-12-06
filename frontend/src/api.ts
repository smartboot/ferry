import { QueryClient } from '@tanstack/react-query'

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchInterval: 15000,
      retry: 1,
    },
  },
})

// 开发期硬编码 admin key（生产环境改为登录态注入）
const ADMIN_KEY = 'sk-ferry-admin-0001'

export async function fetchJson<T>(path: string): Promise<T> {
  const r = await fetch(path, {
    headers: { 'Authorization': 'Bearer ' + ADMIN_KEY },
  })
  if (!r.ok) throw new Error(`${r.status} ${r.statusText}`)
  return r.json() as Promise<T>
}
