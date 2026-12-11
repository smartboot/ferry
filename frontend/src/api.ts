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

// ---------------------------------------------------------------------------
// CRUD 操作：写路径 + 错误规范化
// ---------------------------------------------------------------------------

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

  const text = await r.text()
  let json: any = null
  try { json = text ? JSON.parse(text) : null } catch { /* 非 JSON 响应（如空 body） */ }

  if (!r.ok) {
    let serverMsg = json?.error?.message ?? json?.message
    if (serverMsg == null && text.startsWith('<')) {
      // Feat HttpException 渲染 HTML 错误页：<center><h1>409 Conflict</h1>消息<hr/>…，提取纯文本消息
      serverMsg = text.replace(/^[\s\S]*?<\/h1>/, '').replace(/<hr\/>[\s\S]*$/, '').trim()
    }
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

/** 提取用户可读的错误消息（优先服务端 message） */
export function errorMessage(e: unknown): string {
  if (e instanceof RequestError) return e.serverMessage ?? e.message
  if (e instanceof Error) return e.message
  return String(e)
}

/** 判断查询错误是否为 YAML 模式降级（后端统一返回 409 + “YAML 模式”提示） */
export function isYamlModeError(e: unknown): boolean {
  return e instanceof RequestError && e.status === 409 && /YAML/.test(e.serverMessage ?? e.message)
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
  /** 品牌归属（管理元数据，便于按供应商统计） */
  vendor?: string | null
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
  /** 被授权访问的 Model API 名称集合（api_id 主授权 ∪ 多选授权，去重） */
  grantedApis?: string[]
  status: string
  lastUsedAt?: string | null
  createdAt?: string
  expiresAt?: string | null
}

export interface CreateApiKeyResponse extends ApiKey {
  key: string  // 完整密钥，仅创建时返回
  message: string
}

/** 单条授权关系（GET /api-keys/{id}/grants） */
export interface ApiKeyGrant {
  id: number
  apiId: number
  apiName?: string
  basePath?: string
  createdAt?: string
}

// ---------------------------------------------------------------------------
// 资源 API 封装（与后端 /api/v1/* Controller 一一对应）
// ---------------------------------------------------------------------------

export interface ListResponse<T> {
  total: number
  items: T[]
}

export interface ProviderListResponse extends ListResponse<Provider> {
  mode: 'db' | 'yaml'
}

function withParams(path: string, params?: Record<string, string | number | undefined>): string {
  const qs = Object.entries(params ?? {})
    .filter(([, v]) => v !== undefined && v !== '')
    .map(([k, v]) => `${k}=${encodeURIComponent(String(v))}`)
    .join('&')
  return qs ? `${path}?${qs}` : path
}

export interface ProviderBody {
  name: string
  protocol: string
  baseUrl: string
  apiKey: string | null
  timeoutMs: number
  maxConcurrency: number
  description: string | null
  /** 品牌归属（可选，空串按 null 处理） */
  vendor?: string | null
}

export const providersApi = {
  list: (params?: { name?: string; status?: string }) =>
    api.get<ProviderListResponse>(withParams('/api/v1/providers', params)),
  create: (body: ProviderBody) => api.post<Provider & { message: string }>('/api/v1/providers', body),
  update: (id: number, body: Partial<ProviderBody>) =>
    api.put<Provider & { message: string }>(`/api/v1/providers/${id}`, body),
  remove: (id: number) => api.del<{ message: string }>(`/api/v1/providers/${id}`),
  enable: (id: number) => api.post<{ message: string }>(`/api/v1/providers/${id}/enable`),
  disable: (id: number) => api.post<{ message: string }>(`/api/v1/providers/${id}/disable`),
}

export interface ModelBody {
  providerId?: number
  name?: string
  displayName?: string | null
  modelType?: string | null
  contextLength?: number | null
  status?: string
}

export const modelsApi = {
  list: (params?: { providerId?: number; status?: string }) =>
    api.get<ListResponse<Model>>(withParams('/api/v1/models', params)),
  create: (body: ModelBody) => api.post<Model & { message: string }>('/api/v1/models', body),
  update: (id: number, body: ModelBody) =>
    api.put<Model & { message: string }>(`/api/v1/models/${id}`, body),
  remove: (id: number) => api.del<{ message: string }>(`/api/v1/models/${id}`),
}

export interface ApiKeyBody {
  name: string
  /** 授权访问的 Model API id 集合（至少一个） */
  apiIds: number[]
  /** ISO-8601 含时区偏移（如 2027-01-01T00:00:00.000Z），null 为永不过期 */
  expiresAt: string | null
}

export const apiKeysApi = {
  list: (params?: { apiId?: number; status?: string }) =>
    api.get<ListResponse<ApiKey>>(withParams('/api/v1/api-keys', params)),
  create: (body: ApiKeyBody) => api.post<CreateApiKeyResponse>('/api/v1/api-keys', body),
  enable: (id: number) => api.post<{ message: string }>(`/api/v1/api-keys/${id}/enable`),
  disable: (id: number) => api.post<{ message: string }>(`/api/v1/api-keys/${id}/disable`),
  revoke: (id: number) => api.post<{ message: string }>(`/api/v1/api-keys/${id}/revoke`),
  remove: (id: number) => api.del<{ message: string }>(`/api/v1/api-keys/${id}`),
  /** 某把 key 的授权关系列表 */
  listGrants: (id: number) => api.get<ListResponse<ApiKeyGrant>>(`/api/v1/api-keys/${id}/grants`),
  /** 整体替换授权关系（授权面板的"已选集合"语义，即时生效） */
  replaceGrants: (id: number, apiIds: number[]) =>
    api.put<{ total: number; message: string }>(`/api/v1/api-keys/${id}/grants`, { apiIds }),
  /** 解除单条授权（即时生效） */
  revokeGrant: (id: number, apiId: number) =>
    api.del<{ message: string }>(`/api/v1/api-keys/${id}/grants/${apiId}`),
}

/** 入口路由条目（route_strategies）提交体 */
export interface RouteStrategyInput {
  providerId: number
  /** null = 沿用请求中的模型名原样转发 */
  modelId: number | null
  weight: number
}

/** 公开模型（api_models）提交体 */
export interface ApiModelInput {
  publicName: string
  description: string | null
  routes: RouteStrategyInput[]
}

/** fallback 链条目（fallback_routes）提交体 */
export interface FallbackRouteInput {
  providerId: number
  modelId: number | null
}

/** 入口（model_apis）提交体：整体提交，PUT 为整体替换 */
export interface ModelApiInput {
  name: string
  protocol: string
  basePath: string
  authEnabled: boolean
  description: string | null
  models: ApiModelInput[]
  fallbacks: FallbackRouteInput[]
}

export const modelApisApi = {
  list: () => api.get<ListResponse<ModelApi>>('/api/v1/model-apis'),
  detail: (id: number) => api.get<ModelApi>(`/api/v1/model-apis/${id}`),
  create: (body: ModelApiInput) => api.post<ModelApi & { message: string }>('/api/v1/model-apis', body),
  update: (id: number, body: ModelApiInput) =>
    api.put<ModelApi & { message: string }>(`/api/v1/model-apis/${id}`, body),
  remove: (id: number) => api.del<{ message: string }>(`/api/v1/model-apis/${id}`),
  enable: (id: number) => api.post<{ message: string }>(`/api/v1/model-apis/${id}/enable`),
  disable: (id: number) => api.post<{ message: string }>(`/api/v1/model-apis/${id}/disable`),
}
