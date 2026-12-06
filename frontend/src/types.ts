// Ferry 后端 API 类型（只读视图 — 基于现有 /admin/status, /admin/usage, /admin/config 真实响应）

export interface Status {
  ready: boolean;
  inFlight: number;
  uptimeSeconds: number;
  services: number;
  modelApis: number;
  adminEnabled: boolean;
  mode?: 'yaml' | 'db';
}

export interface UsageRoute {
  api: string;
  model: string;
  service: string;
  requests: number;
  success: number;
  failed: number;
  retries: number;
  upstreamFailures: number;
  avgDurationMs?: number;
  maxDurationMs?: number;
  avgFirstByteMs?: number;
  bytesOut: number;
  withUsage?: number;
  promptTokens?: number;
  completionTokens?: number;
}

export interface UsageKey {
  api: string;
  keyHash: string;
  requests: number;
  failed: number;
}

export interface Usage {
  since: number;
  uptimeSeconds: number;
  inFlight: number;
  routes: UsageRoute[];
  keys: UsageKey[];
}

export interface Service {
  name: string;
  protocol: 'openai' | 'anthropic';
  baseUrl: string;
  apiKey: string;   // 掩码：sk-p****
  timeoutMs: number;
  maxConcurrency?: number;
}

export interface Provider {
  service: string;
  model?: string;   // 空 = 同 public_name
  weight: number;
}

export interface Model {
  name: string;     // public_name
  providers: Provider[];
}

export interface ModelApi {
  name: string;
  protocol: 'openai' | 'anthropic';
  basePath: string;
  authEnabled: boolean;
  models: Model[];
}

export interface Config {
  services: Service[];
  modelApis: ModelApi[];
}

// 合并视图
export interface AdminData {
  status: Status;
  usage: Usage;
  config: Config;
}
