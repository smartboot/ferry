import { QueryClient } from '@tanstack/react-query'

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchInterval: 15000,
      retry: 1,
    },
  },
})

// ---------------------------------------------------------------------------
// 登录会话：登录换服务端会话 Cookie（FEAT_SESSION，HttpOnly），此后请求自动携带。
// 管理密钥只在登录时提交一次，不再落 localStorage。无会话（401）→ 退出到登录页。
// ---------------------------------------------------------------------------

/** 登录成功后的回跳地址（sessionStorage；由 401 重定向写入，登录页消费后清除） */
const LOGIN_REDIRECT_KEY = 'ferry-login-redirect'

/** 401 重定向去重：一次失效只切一次登录页，避免并发查询重复触发 */
let redirectingToLogin = false

// 离开登录页（登录成功后的回跳或手动导航）即解除去重，之后的会话失效仍可再次重定向
window.addEventListener('hashchange', () => {
  if (window.location.hash !== '#/login') redirectingToLogin = false
})

function redirectToLogin(): void {
  if (redirectingToLogin) return
  redirectingToLogin = true
  rememberLoginTarget()
  window.location.hash = '#/login'
}

/** 记录当前位置供登录后回跳（当前已在登录页则不覆盖） */
export function rememberLoginTarget(): void {
  try {
    const hash = window.location.hash
    if (hash && hash !== '#/login') sessionStorage.setItem(LOGIN_REDIRECT_KEY, hash)
  } catch { /* sessionStorage 不可用时直接回首页 */ }
}

/** 登录页消费回跳地址（无记录回落首页） */
export function takeLoginRedirect(): string {
  try {
    const target = sessionStorage.getItem(LOGIN_REDIRECT_KEY)
    if (target) {
      sessionStorage.removeItem(LOGIN_REDIRECT_KEY)
      return target.startsWith('#') ? target.slice(1) : target
    }
  } catch { /* ignore */ }
  return '/'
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
  // 网关作用域：选中被纳管实例时，同一套资源接口在查询串额外携带 gatewayId，由后端
  // 路由级拦截器整请求转发到该网关的同名 API（浏览器不直连远端——admin key 不能进前端）。
  // 对 GET/POST/PUT/DELETE 一视同仁：都拼查询串（转发在路由层，body 不承载转发标记）。
  let target = path
  if (managedScope != null && isRelayable(path)) {
    target = path + (path.includes('?') ? '&' : '?') + 'gatewayId=' + managedScope
  }
  // 会话 Cookie 同源自动携带；登录/登出之外收到 401 = 会话失效，统一退出到登录页
  const r = await fetch(target, {
    method,
    headers: {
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
    if (r.status === 401 && !path.startsWith('/login') && !path.startsWith('/logout')) {
      redirectToLogin()
    }
    throw new RequestError(r.status, serverMsg ?? `${r.status} ${r.statusText}`, serverMsg)
  }
  return json as T
}

// ---------------------------------------------------------------------------
// 网关作用域（多网关资源维护）：
//   null    = 本网关（默认，资源请求直接操作本管理台）
//   number  = 被纳管实例 id（同一套资源接口额外带 gatewayId，由后端转发到它的 OpenAPI）
// 作用域只影响资源白名单路径（与后端声明 gatewayId 参数的资源 Controller 同口径）；
// 首页/用量/设置等管理台自身数据永远读本网关。localStorage 不参与（由 Shell 持久化
// 并驱动这里）。
// ---------------------------------------------------------------------------

let managedScope: number | null = null

export function getManagedScope(): number | null {
  return managedScope
}

export function setManagedScope(id: number | null): void {
  managedScope = id
}

/** 可转发路径（后端在这些 Controller 的方法上声明了 gatewayId 转发分支） */
const RELAYABLE_PREFIXES = [
  '/api/v1/providers',
  '/api/v1/models',
  '/api/v1/model-apis',
  '/api/v1/api-keys',
  '/api/v1/model-prices',
]

function isRelayable(path: string): boolean {
  const clean = path.split('?')[0]
  return RELAYABLE_PREFIXES.some(p => clean === p || clean.startsWith(p + '/'))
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
// 登录会话端点（后端 AuthController；守卫分包声明：/admin 与 /api/v1 均
// “Authorization 服务令牌优先，未传回落登录会话”=AdminInterceptor / ApiInterceptor）
// ---------------------------------------------------------------------------

export const loginApi = {
  /** 管理员账户（用户名 + 密码）换取会话 Cookie；凭证错误 401 */
  login: (username: string, password: string) =>
    api.post<{ success: boolean; username?: string; displayName?: string | null }>('/login', { username, password }),
  /** 使当前会话失效（幂等） */
  logout: () => api.post<{ success: boolean }>('/logout'),
}

// ---------------------------------------------------------------------------
// 管理面只读端点（/admin/*，与 CRUD 层同一把管理密钥）
// ---------------------------------------------------------------------------

export interface AdminStatus {
  ready: boolean
  inFlight: number
  uptimeSeconds: number
  services: number
  modelApis: number
  adminEnabled: boolean
}

/** 当前登录账户（GET /admin/me） */
export interface AdminMe {
  username: string
  displayName?: string | null
}

export interface AdminUsage {
  since: number
  uptimeSeconds: number
  inFlight: number
  routes: AdminUsageRoute[]
  keys: { api: string; keyHash: string; requests: number; failed: number }[]
  /** 时间窗口（进程级，分钟桶）：事故时回答"最近几分钟怎么样" */
  windows?: { last5m?: AdminUsageWindow; last1h?: AdminUsageWindow }
}

/** 一个时间窗口的进程级聚合 */
export interface AdminUsageWindow {
  requests: number
  success: number
  failed: number
  avgDurationMs?: number
  /** 失败的状态码分布（降序，如 {"500": 3, "429": 2}） */
  failedByStatus?: Record<string, number>
}

export interface AdminUsageRoute {
  api: string
  model: string
  service: string
  requests: number
  success: number
  failed: number
  retries: number
  upstreamFailures: number
  avgDurationMs?: number
  maxDurationMs?: number
  avgFirstByteMs?: number
  bytesOut: number
  withUsage?: number
  promptTokens?: number
  completionTokens?: number
}

/** 最近请求明细（进程内 ring buffer，重启即失） */
export interface AdminRequestLog {
  total: number
  items: AdminRequestEntry[]
}

export interface AdminRequestEntry {
  timestamp: number
  api: string
  model: string
  keyHash: string
  service: string
  upstreamModel?: string
  status: number
  durationMs: number
  promptTokens?: number
  completionTokens?: number
  cacheWriteTokens?: number
  cacheReadTokens?: number
}

export interface AdminConfigView {
  services: {
    name: string
    protocol: string
    baseUrl: string
    apiKey: string
    timeoutMs: number
    maxConcurrency: number
  }[]
  modelApis: {
    name: string
    protocol: string
    basePath: string
    authEnabled: boolean
    models: {
      name: string
      providers: { service: string; model?: string; weight: number }[]
    }[]
  }[]
}

export const adminApi = {
  status: () => api.get<AdminStatus>('/admin/status'),
  usage: () => api.get<AdminUsage>('/admin/usage'),
  logs: (limit = 50) => api.get<AdminRequestLog>(`/admin/logs?limit=${limit}`),
  config: () => api.get<AdminConfigView>('/admin/config'),
  me: () => api.get<AdminMe>('/admin/me'),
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
  /** 当前生效区间的每百万 prompt tokens 单价；null = 未定价（成本估算跳过） */
  inputPrice?: number | null
  /** 当前生效区间的每百万 completion tokens 单价 */
  outputPrice?: number | null
  /** 当前生效区间的缓存写入单价（null = 按输入单价估算） */
  cacheWritePrice?: number | null
  /** 当前生效区间的缓存读取单价（null = 按输入单价估算） */
  cacheReadPrice?: number | null
  /** 币种口径（CNY/USD…，展示分组用） */
  currency?: string | null
  /** 该模型的价格版本数（区间数） */
  priceVersions?: number
  status: string
}

/** 一条单价区间（model_prices 表）。from 含、to 不含；to null = 开放 */
export interface ModelPrice {
  id: number
  modelId: number
  inputPrice: number | null
  outputPrice: number | null
  cacheWritePrice?: number | null
  cacheReadPrice?: number | null
  currency: string
  effectiveFrom: string
  effectiveTo: string | null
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
  createdAt?: string
  updatedAt?: string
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

/** 单价区间提交体：价格 null = 该区间未定价（退出估算）；
 * cache 两价 null = 按输入单价估算缓存 token */
export interface ModelPriceBody {
  inputPrice: number | null
  outputPrice: number | null
  cacheWritePrice?: number | null
  cacheReadPrice?: number | null
  currency: string
  /** ISO-8601 带时区（必填） */
  effectiveFrom: string
  /** null = 开放区间 */
  effectiveTo: string | null
}

export const modelsApi = {
  list: (params?: { providerId?: number; status?: string }) =>
    api.get<ListResponse<Model>>(withParams('/api/v1/models', params)),
  create: (body: ModelBody) => api.post<Model & { message: string }>('/api/v1/models', body),
  update: (id: number, body: ModelBody) =>
    api.put<Model & { message: string }>(`/api/v1/models/${id}`, body),
  remove: (id: number) => api.del<{ message: string }>(`/api/v1/models/${id}`),
  prices: (modelId: number) => api.get<ListResponse<ModelPrice>>(`/api/v1/models/${modelId}/prices`),
  createPrice: (modelId: number, body: ModelPriceBody) =>
    api.post<ModelPrice & { message: string }>(`/api/v1/models/${modelId}/prices`, body),
  updatePrice: (priceId: number, body: ModelPriceBody) =>
    api.put<ModelPrice & { message: string }>(`/api/v1/model-prices/${priceId}`, body),
  removePrice: (priceId: number) =>
    api.del<{ message: string }>(`/api/v1/model-prices/${priceId}`),
}

export interface ApiKeyBody {
  name: string
  /** 授权访问的 Model API id 集合（至少一个） */
  apiIds: number[]
  /** ISO-8601 含时区偏移（如 2027-01-01T00:00:00.000Z），null 为永不过期 */
  expiresAt: string | null
}

export const apiKeysApi = {
  /** 分页列表：page 从 1 起，pageSize 默认 20（服务端上限 200）；
   * name 模糊匹配，apiId/excludeApiId 为授权口径的正/反向过滤 */
  list: (params?: {
    apiId?: number
    excludeApiId?: number
    status?: string
    name?: string
    page?: number
    pageSize?: number
  }) => api.get<ListResponse<ApiKey>>(withParams('/api/v1/api-keys', params)),
  create: (body: ApiKeyBody) => api.post<CreateApiKeyResponse>('/api/v1/api-keys', body),
  /** 回显完整密钥（解密副本；历史密钥无副本返回 key: null） */
  revealKey: (id: number) => api.get<{ id: number; name: string; status: string; key: string | null; message?: string }>(`/api/v1/api-keys/${id}/key`),
  enable: (id: number) => api.post<{ message: string }>(`/api/v1/api-keys/${id}/enable`),
  disable: (id: number) => api.post<{ message: string }>(`/api/v1/api-keys/${id}/disable`),
  revoke: (id: number) => api.post<{ message: string }>(`/api/v1/api-keys/${id}/revoke`),
  remove: (id: number) => api.del<{ message: string }>(`/api/v1/api-keys/${id}`),
  /** 某把 key 的授权关系列表 */
  listGrants: (id: number) => api.get<ListResponse<ApiKeyGrant>>(`/api/v1/api-keys/${id}/grants`),
  /** 整体替换授权关系（授权面板的"已选集合"语义，即时生效；空数组 = 清空全部授权） */
  replaceGrants: (id: number, apiIds: number[]) =>
    api.put<{ total: number; message: string }>(`/api/v1/api-keys/${id}/grants`, { apiIds }),
  /** 解除单条授权（即时生效） */
  revokeGrant: (id: number, apiId: number) =>
    api.del<{ message: string }>(`/api/v1/api-keys/${id}/grants/${apiId}`),
  /** 批量启用 */
  batchEnable: (ids: number[]) => api.post<{ updated: number; message: string }>('/api/v1/api-keys/batch-enable', { ids }),
  /** 批量禁用 */
  batchDisable: (ids: number[]) => api.post<{ updated: number; message: string }>('/api/v1/api-keys/batch-disable', { ids }),
  /** 批量删除 */
  batchDelete: (ids: number[]) => api.post<{ deleted: number; message: string }>('/api/v1/api-keys/batch-delete', { ids }),
}

/** 入口路由条目（route_strategies）提交体 */
export interface RouteStrategyInput {
  providerId: number
  /**
   * 上游模型名（改写 model 字段）；null = 沿用请求中的模型名原样转发（透传）。
   * 保存时后端在该供应商名下 select-or-create 目录条目，不需要预先建模型。
   */
  model: string | null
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
  /** 上游模型名；null = 透传 */
  model: string | null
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

// ---------------------------------------------------------------------------
// 网关实例纳管（管理台通过各网关的 OpenAPI 主动对接：探活 + 资源维护转发）
// ---------------------------------------------------------------------------

/** 被纳管网关 /admin/status 的快照（与本管理台自身的 AdminStatus 同构） */
export type RemoteGatewayStatus = AdminStatus

export interface GatewayInstance {
  id: number
  name: string
  baseUrl: string
  /** 管理密钥已登记（加密落库，永不回显） */
  adminKeyConfigured: boolean
  environment?: string | null
  description?: string | null
  lastProbeAt?: string | null
  online: boolean
  lastProbeError?: string | null
  remote?: RemoteGatewayStatus | null
  createdAt?: string | null
}

export interface GatewayInstanceBody {
  name: string
  baseUrl: string
  /** 编辑时留空 = 保留原密钥 */
  adminKey?: string | null
  environment?: string | null
  description?: string | null
}

export const gatewayInstancesApi = {
  /** 列表（读最近一次探测落库结果；页面 15s 自动轮询展示后台 30s 探活的新鲜度）。
   * 管理台专属面（/admin 前缀，仅会话鉴权——实例登记是管理台自身数据，不进公开 OpenAPI） */
  list: (params?: { name?: string; environment?: string }) =>
    api.get<ListResponse<GatewayInstance>>(withParams('/admin/gateway-instances', params)),
  create: (body: GatewayInstanceBody) =>
    api.post<GatewayInstance & { message?: string }>('/admin/gateway-instances', body),
  update: (id: number, body: Partial<GatewayInstanceBody>) =>
    api.put<GatewayInstance>(`/admin/gateway-instances/${id}`, body),
  remove: (id: number) => api.del<{ message: string }>(`/admin/gateway-instances/${id}`),
}

// ---------------------------------------------------------------------------
// 管理员账户（/admin/users，管理台专属面；密码哈希永不回显）
// ---------------------------------------------------------------------------

export interface AdminUser {
  id: number
  username: string
  displayName?: string | null
  status: 'active' | 'disabled' | string
  createdAt?: string | null
  updatedAt?: string | null
}

export const adminUsersApi = {
  list: () => api.get<ListResponse<AdminUser>>('/admin/users'),
  create: (body: { username: string; password: string; displayName?: string | null }) =>
    api.post<AdminUser & { message: string }>('/admin/users', body),
  update: (id: number, body: { displayName?: string | null }) =>
    api.put<AdminUser & { message: string }>(`/admin/users/${id}`, body),
  enable: (id: number) => api.post<{ message: string }>(`/admin/users/${id}/enable`),
  disable: (id: number) => api.post<{ message: string }>(`/admin/users/${id}/disable`),
  resetPassword: (id: number, password: string) =>
    api.post<{ message: string }>(`/admin/users/${id}/password`, { password }),
  remove: (id: number) => api.del<{ message: string }>(`/admin/users/${id}`),
  /** 本人改密（校验当前密码；其他会话自动失效，当前会话保持登录） */
  changePassword: (currentPassword: string, newPassword: string) =>
    api.post<{ message: string }>('/admin/password', { currentPassword, newPassword }),
}
