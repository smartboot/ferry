import { QueryClient, QueryClientProvider } from '@tanstack/react-query'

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

// ---------------------------------------------------------------------------
// CRUD 操作：写路径 + 错误规范化
// ---------------------------------------------------------------------------

interface ApiError {
  code: number
  message: string
}

export class RequestError extends Error {
  status: number
  serverMessage?: string
  constructor(status: number, message: string, serverMessage?: string) {
    super(message)
    this.status = status
    this.serverMessage = serverMessage
  }
}

async function request<T>(path: string, method: string, body?: unknown): Promise<T> {
  const r = await fetch(path, {
    method,
    headers: {
      'Authorization': 'Bearer ' + ADMIN_KEY,
      ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
  })

  let json: any = null
  try { json = await r.json() } catch { /* 非 JSON 响应（如空 body） */ }

  if (!r.ok) {
    const serverMsg = json?.error?.message ?? json?.message
    throw new RequestError(r.status, serverMsg ?? `${r.status} ${r.statusText}`, serverMsg)
  }
  return json as T
}

export const api = {
  get: <T>(path: string) => request<T>(path, 'GET'),
  post: <T>(path: string, body?: unknown) => request<T>(path, 'POST', body),
  put: <T>(path: string, body?: unknown) => request<T>(path, 'PUT', body),
  del: <T>(path: string) => request<T>(path, 'DELETE'),
}

// ---------------------------------------------------------------------------
// 资源类型（与后端 JSON 响应对齐）
// ---------------------------------------------------------------------------

export interface Provider {
  id: number | null
  name: string
  protocol: 'openai' | 'anthropic' | string
  baseUrl: string
  apiKey: string  // 脱敏 sk-x****
  timeoutMs: number
  maxConcurrency?: number
  status: string
  description?: string
  createdAt?: string
  updatedAt?: string
}

export interface Model {
  id: number
  providerId: number
  providerName?: string
  name: string
  displayName?: string
  modelType?: string
  contextLength?: number
  status: string
}

export interface RouteStrategy {
  id: number
  providerId: number
  providerName?: string
  modelId?: number | null
  modelName?: string | null
  weight: number
  position: number
}

export interface ApiModel {
  id: number
  publicName: string
  description?: string
  position: number
  routes: RouteStrategy[]
}

export interface FallbackRoute {
  id: number
  providerId: number
  providerName?: string
  modelId?: number | null
  modelName?: string | null
  position: number
}

export interface ModelApi {
  id: number
  name: string
  protocol: string
  basePath: string
  authEnabled: boolean
  description?: string
  status: string
  models: ApiModel[]
  fallbacks: FallbackRoute[]
}

export interface ApiKey {
  id: number
  name: string
  keyPrefix: string
  apiId: number
  status: string
  lastUsedAt?: string | null
  createdAt?: string
  expiresAt?: string | null
}

export interface CreateApiKeyResponse extends ApiKey {
  key: string  // 完整密钥，仅创建时返回
  message: string
}
