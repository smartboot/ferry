# Ferry 阶段一a：场景管理后端设计

> 状态：草案  
> 范围：让"业务场景 CRUD + API Key 管理 + 调用统计"跑起来  
> 前置文档：[阶段一后端里程碑](phase-1-backend.md)（DB + 认证已在此文档中设计）

---

## 1. 问题定义

当前 Ferry 的 `model-apis[]` 就是业务场景（每个 `model-api` = 一个场景入口：base-path、协议、模型路由、鉴权），但只有 YAML 静态配置，没有 CRUD。

**本次目标**：把场景从 YAML 迁移到数据库 CRUD，同时保持：

1. **YAML 向后兼容**：现有部署不破坏，YAML 可作为种子导入
2. **热更新语义不变**：`POST /admin/reload` 仍原子替换内存快照
3. **协议转发核心零改动**：`Forwarder`、`RouterTable` 只认 `FerryConfig` 快照，不感知数据来源
4. **API Key 独立管理**：每场景可关联多个 Key，支持创建/吊销/脱敏

**本次范围明确**：

| 包含 | 不包含 |
|---|---|
| 场景 CRUD（名称/描述/部门/项目/标签/状态） | 费用/计费（阶段三） |
| 场景模型路由配置（默认/备用/权重） | 预算（阶段三） |
| 场景级 API Key 管理 | 请求日志持久化（阶段四） |
| 场景调用统计（实时累计） | 多租户 RBAC（阶段五） |
| 供应商/模型 CRUD（已有 phase-1 表） | 插件运行时（阶段五） |
| 管理员 JWT 认证（已有 phase-1） | 部门/项目独立 CRUD（阶段五） |

---

## 2. 数据模型

### 2.1 表结构

```sql
-- ================================================================
-- 场景（替代 ferry.yaml 中 model-apis[].name 的语义）
-- ================================================================
CREATE TABLE scenarios (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    name            TEXT NOT NULL UNIQUE,        -- 公开名称（如"智能客服"）
    slug            TEXT NOT NULL UNIQUE,        -- 标识（如"customer-service"，URL 可用）
    protocol        TEXT NOT NULL,               -- openai | anthropic
    base_path       TEXT NOT NULL DEFAULT '/',   -- 入口路径
    description     TEXT,
    department      TEXT,                        -- 可选归属
    project         TEXT,                        -- 可选归属
    tags            TEXT[],                      -- 可选标签
    auth_enabled    BOOLEAN NOT NULL DEFAULT true,
    status          TEXT NOT NULL DEFAULT 'active',  -- active | disabled
    created_by      BIGINT REFERENCES admin_users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX scenarios_by_slug ON scenarios(slug);
CREATE INDEX scenarios_by_department ON scenarios(department);
CREATE INDEX scenarios_by_status ON scenarios(status);

-- ================================================================
-- 场景公开模型（替代 model-apis[].models[].name）
-- ================================================================
CREATE TABLE scenario_models (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    scenario_id     BIGINT NOT NULL REFERENCES scenarios(id) ON DELETE CASCADE,
    public_name     TEXT NOT NULL,               -- 业务方看到的模型名
    description     TEXT,
    position        INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(scenario_id, public_name)
);

-- ================================================================
-- 场景模型路由（替代 model-apis[].models[].providers[]）
-- ================================================================
CREATE TABLE scenario_model_routes (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    scenario_model_id BIGINT NOT NULL REFERENCES scenario_models(id) ON DELETE CASCADE,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    model_id        BIGINT REFERENCES models(id), -- NULL = 同 public_name
    weight          INTEGER NOT NULL DEFAULT 100,
    position        INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(scenario_model_id, provider_id, model_id)
);

-- ================================================================
-- 场景 fallback（替代 model-apis[].fallback[]）
-- ================================================================
CREATE TABLE scenario_fallbacks (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    scenario_id     BIGINT NOT NULL REFERENCES scenarios(id) ON DELETE CASCADE,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    model_id        BIGINT REFERENCES models(id),
    position        INTEGER NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ================================================================
-- 场景 API Key（替代 model-apis[].api-keys[]，支持 CRUD）
-- ================================================================
CREATE TABLE scenario_api_keys (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    scenario_id     BIGINT NOT NULL REFERENCES scenarios(id) ON DELETE CASCADE,
    name            TEXT NOT NULL,               -- 业务名称（如"客服前端"）
    key_hash        TEXT NOT NULL UNIQUE,        -- SHA-256
    key_prefix      TEXT NOT NULL,               -- sk-xxxx 前 8 位（展示用）
    status          TEXT NOT NULL DEFAULT 'active',  -- active | disabled | revoked
    last_used_at    TIMESTAMPTZ,
    created_by      BIGINT REFERENCES admin_users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ
);
CREATE INDEX scenario_api_keys_by_hash ON scenario_api_keys(key_hash);
CREATE INDEX scenario_api_keys_by_scenario ON scenario_api_keys(scenario_id);
```

### 2.2 与现有 `providers` / `models` 的关系

```
scenarios ──scenario_models── scenario_model_routes ── providers（已有）
                                                 └── models（已有）
scenarios ──scenario_api_keys（新增）
```

`providers` 和 `models` 沿用 phase-1 设计，不再重复。

### 2.3 数据迁移规则

**首次启动（DB 为空 + ferry.yaml 存在）**：

```
ferry.yaml
├── services[] ──────────────────────→ providers 表
└── model-apis[] ───────────────────→ scenarios 表
    └── models[] ───────────────────→ scenario_models 表
        └── providers[] ────────────→ scenario_model_routes 表
    └── fallback[] ──────────────────→ scenario_fallbacks 表
    └── api-keys[] ──────────────────→ scenario_api_keys 表（仅 hash，原文丢弃）
```

**后续更新**：CRUD 直接操作 DB，YAML 仅用于导出。

---

## 3. REST API 设计

### 3.1 场景 CRUD

```
GET    /api/v1/scenarios                       # 列表（分页 + 筛选）
POST   /api/v1/scenarios                       # 创建
GET    /api/v1/scenarios/{id}                  # 详情（含模型路由 + api-keys）
PUT    /api/v1/scenarios/{id}                  # 更新
DELETE /api/v1/scenarios/{id}                  # 删除
POST   /api/v1/scenarios/{id}/enable           # 启用
POST   /api/v1/scenarios/{id}/disable          # 停用
```

**请求 / 响应形状**：

```typescript
// POST /api/v1/scenarios
interface CreateScenarioRequest {
  name: string;         // 必填
  slug?: string;        // 选填，未填时根据 name 自动生成（拼音 / ASCII slug）
  protocol: 'openai' | 'anthropic';
  basePath?: string;    // 默认 '/'
  description?: string;
  department?: string;
  project?: string;
  tags?: string[];
  models: {
    publicName: string;
    routes: {
      providerId: number;
      modelId?: number;
      weight: number;
    }[];
  }[];
  fallbacks?: {
    providerId: number;
    modelId?: number;
  }[];
}

// GET /api/v1/scenarios/{id}
interface ScenarioResponse {
  id: number;
  name: string;
  slug: string;
  protocol: string;
  basePath: string;
  description?: string;
  department?: string;
  project?: string;
  tags: string[];
  authEnabled: boolean;
  status: 'active' | 'disabled';
  models: {
    publicName: string;
    routes: {
      providerId: number;
      providerName: string;
      modelId?: number;
      modelName?: string;
      weight: number;
    }[];
  }[];
  fallbacks: {
    providerId: number;
    providerName: string;
    modelId?: number;
    modelName?: string;
  }[];
  apiKeys: {
    id: number;
    name: string;
    keyPrefix: string;   // 脱敏：sk-xxxx
    status: string;
    lastUsedAt?: string;
    createdAt: string;
  }[];
  stats: {
    totalRequests: number;
    successRate: number;
    promptTokens: number;
    completionTokens: number;
    since: string;        // 启动时间戳
  };
  createdAt: string;
  updatedAt: string;
}
```

### 3.2 API Key 管理

```
GET    /api/v1/scenarios/{id}/api-keys             # 列表（脱敏）
POST   /api/v1/scenarios/{id}/api-keys             # 创建（唯一返回完整 key）
POST   /api/v1/scenarios/{id}/api-keys/{kid}/enable
POST   /api/v1/scenarios/{id}/api-keys/{kid}/disable
POST   /api/v1/scenarios/{id}/api-keys/{kid}/revoke
DELETE /api/v1/scenarios/{id}/api-keys/{kid}
```

**创建响应**：

```typescript
interface CreateApiKeyResponse {
  id: number;
  name: string;
  key: string;          // 完整 key：sk_xxxx...（仅创建时返回一次）
  keyPrefix: string;    // 展示前缀
  expiresAt?: string;
}
```

### 3.3 场景统计（实时累计）

```
GET    /api/v1/scenarios/{id}/usage                # 当前场景的 usage 统计
```

复用现有 `UsageMetrics`，按 `api` 维度过滤。

### 3.4 配置导出

```
GET    /api/v1/config/export                       # 导出当前 DB 状态为 ferry.yaml 等价 YAML
POST   /api/v1/config/import                       # 从 YAML 导入（幂等：同名覆盖）
```

### 3.5 与现有端点的关系

| 现有端点 | 是否保留 | 说明 |
|---|---|---|
| `GET /admin/status` | ✅ 保留 | 仍返回全局 status |
| `GET /admin/usage` | ✅ 保留 | 仍返回全局 usage |
| `GET /admin/config` | ⚠️ 逐步废弃 | 被 `GET /api/v1/scenarios` 替代 |
| `POST /admin/reload` | ✅ 保留 | DB 写入后自动触发 |
| `GET /admin/console` | ✅ 保留 | v1 控制台作为降级路径 |
| `GET /healthz`, `/readyz` | ✅ 保留 | 不变 |

**数据面转发路径不变**：`GatewayController` → `RouterTable` → `ModelApiHandler` → `Forwarder` 全链路无改动。`RouterTable` 仍然从 `FerryConfig` 构建，`FerryConfig` 的构造来源从 YAML 变成 DB。

---

## 4. 核心流程

### 4.1 场景创建

```
1. POST /api/v1/scenarios { name, slug, protocol, basePath, models... }
2. 后端校验：
   - name / slug 唯一
   - protocol ∈ {openai, anthropic}
   - 每个 model 至少有一个 route
   - route 中引用的 provider_id / model_id 存在
3. 事务写入：
   - scenarios 表插入一行
   - scenario_models 表 N 行
   - scenario_model_routes 表 M 行
   - scenario_fallbacks 表 K 行
4. 原子触发 reload（synchronized swapRuntime）：
   - 从 DB 重建 FerryConfig
   - 原子替换 ProviderRegistry + RouterTable
   - 在途请求按引用计数排干
5. 返回 201 + 完整 ScenarioResponse
6. 前端跳转到 `/scenarios/{id}` 详情页
```

**关键约束**：第 4 步 reload 必须成功——如果重建失败，DB 事务回滚（或标记场景为 disabled），不能出现"DB 里有但运行时不用"的分裂态。

### 4.2 场景停用

```
1. POST /api/v1/scenarios/{id}/disable
2. 更新 scenarios.status = 'disabled'
3. 触发 reload：RouterTable 不再为该场景注册路由
4. 仍在途的请求正常收尾（RouterTable 旧实例仍服务在途请求直到完成）
5. 新请求收到 404（路由不存在）
```

**不删除数据**：停用的场景保留在 DB，可随时启用。DELETE 才是物理删除。

### 4.3 API Key 创建

```
1. POST /api/v1/scenarios/{id}/api-keys { name }
2. 生成 key: 'sk_' + 32 字节随机 hex = 66 字符
3. 存储: key_hash = SHA-256(key), key_prefix = key[0..7]
4. 返回: { id, name, key, keyPrefix }（完整 key 仅本次返回）
5. 不触发 reload（key 校验走 ProviderRegistry 内存缓存）
6. 需要 reload 的场景：
   - 新 key 立即生效 → reload 刷新内存缓存
   - 禁用/吊销 → 立即 reload 让旧 key 失效
```

**当前鉴权路径**：`ModelApiHandler.authorized()` 遍历 `apiKeys()` 列表。phase-1a 需要改为：从 `ProviderRegistry` 读当前 key hash 集合（reload 时刷新），鉴权时查 hash 表。

---

## 5. 认证与权限

### 5.1 复用 phase-1 JWT 认证

所有 `/api/v1/*` 端点走 `JwtAuthInterceptor`：

- 从 `Authorization: Bearer <access_token>` 提取 JWT
- 校验签名 + 过期
- 注入 user_id 到请求上下文
- 场景的 `created_by` 字段记录创建者

### 5.2 权限

phase-1a **不引入 RBAC**，所有登录管理员拥有全部场景管理权限。

**预留字段**：`scenarios.created_by`、`scenario_api_keys.created_by`——阶段五做 RBAC 时可直接用。

---

## 6. 配置加载路径（YAML → DB 迁移）

### 6.1 `ConfigLoader` 新增数据源

```java
// 现有（保留）
FerryConfig loadFile(Path yamlPath) throws ConfigException;

// 新增
FerryConfig loadFromDb(ScenarioRepository repo,
                       ProviderRepository provRepo,
                       ModelRepository modelRepo) throws ConfigException;
```

**`FerryConfig` 结构不变**——只是构造来源从 YAML 变成 DB 查询结果组装。

### 6.2 `AdminController.reload` 行为

```
yaml 模式：重读 YAML → swapRuntime
DB 模式：  重查 DB   → swapRuntime（自动触发）
```

DB 模式下 `POST /admin/reload` 变为**兜底操作**（正常情况下 DB 写入后自动 reload）。

### 6.3 启动顺序

```
1. Feat Cloud 装配 @Bean
2. 检测 ferry.db 配置段
3. 若无 DB → yaml 模式，ConfigLoader.loadFile(ferry.yaml)
4. 若有 DB → DB 模式
   a. 首次启动（scenarios 表为空）→ 从 ferry.yaml 导入种子
   b. 非首次启动 → ConfigLoader.loadFromDb(repo)
5. 构建 FerryConfig → ProviderRegistry.init() → RouterTable.init()
6. 开始监听端口
```

---

## 7. 错误处理

### 7.1 校验错误

```json
400 {
  "error": {
    "code": "VALIDATION_FAILED",
    "message": "models[0].routes[0].providerId 引用的供应商不存在",
    "details": [
      { "path": "models[0].routes[0].providerId", "message": "供应商 ID 999 不存在" }
    ]
  }
}
```

**字段路径格式**与现有 YAML 校验一致（`models[0].routes[0].providerId`），前端可直接映射到表单字段。

### 7.2 冲突错误

```json
409 {
  "error": {
    "code": "SCENARIO_NAME_EXISTS",
    "message": "场景名称 '智能客服' 已存在"
  }
}
```

```json
409 {
  "error": {
    "code": "SCENARIO_HAS_ACTIVE_KEYS",
    "message": "该场景下还有 3 个活跃 API Key，禁止删除",
    "details": { "activeKeyCount": 3 }
  }
}
```

### 7.3 模式不支持

```json
409 {
  "error": {
    "code": "MODE_NOT_SUPPORTED",
    "message": "当前部署为 YAML 配置模式，场景管理需要数据库模式"
  }
}
```

YAML 模式下所有 `/api/v1/scenarios` 写操作返回此错误。

---

## 8. 实施顺序

### 8.1 第一阶段：Schema + Repository（1 天）

- [ ] 建表 DDL（scenarios + 关联表 + scenario_api_keys）
- [ ] HikariCP 连接池 + 简单 Repository（手写 SQL 或轻量 ORM）
- [ ] `ConfigLoader.loadFromDb()` 组装 FerryConfig
- [ ] 首次启动 YAML 种子导入
- [ ] 单元测试：YAML → DB 导入正确性

### 8.2 第二阶段：场景 CRUD（1.5 天）

- [ ] `POST /api/v1/scenarios` 创建 + 校验 + reload
- [ ] `GET /api/v1/scenarios/{id}` 详情
- [ ] `PUT /api/v1/scenarios/{id}` 更新 + reload
- [ ] `POST /api/v1/scenarios/{id}/disable` 停用 + reload
- [ ] `POST /api/v1/scenarios/{id}/enable` 启用 + reload
- [ ] `DELETE /api/v1/scenarios/{id}` 删除（含关联检查）+ reload
- [ ] 集成测试：创建 → 查询 → 停用 → 启用 → 删除 全链路

### 8.3 第三阶段：API Key 管理（1 天）

- [ ] 密钥生成 + SHA-256 hash 存储
- [ ] 鉴权路径改为 hash 表查询
- [ ] `POST/GET/enable/disable/revoke/DELETE` API Key 端点
- [ ] reload 刷新内存缓存
- [ ] 集成测试：创建 key → 用 key 调数据面 → 吊销 → 再次调用 401

### 8.4 第四阶段：统计 + 导出（0.5 天）

- [ ] `GET /api/v1/scenarios/{id}/usage` 从 UsageMetrics 按 api 维度过滤
- [ ] `GET /api/v1/config/export` DB → YAML 等价物
- [ ] `POST /api/v1/config/import` YAML → DB（幂等）

---

## 9. 与前端模块的接口约定

以下字段/端点是前端场景模块 v1 的**硬依赖**：

| 前端能力 | 依赖后端 | 状态 |
|---|---|---|
| 场景列表 | `GET /api/v1/scenarios` | **本次实现** |
| 创建场景 | `POST /api/v1/scenarios` | **本次实现** |
| 编辑场景 | `PUT /api/v1/scenarios/{id}` | **本次实现** |
| 停用/启用 | `POST .../disable` `.../enable` | **本次实现** |
| 场景详情 | `GET /api/v1/scenarios/{id}` | **本次实现** |
| 模型配置 | 同上（嵌套在详情响应） | **本次实现** |
| API Key 列表 | `GET .../api-keys` | **本次实现** |
| 创建 API Key | `POST .../api-keys` | **本次实现** |
| 调用统计 | `GET .../usage` | **本次实现** |
| 费用 | 无 | **阶段三** |
| 预算 | 无 | **阶段三** |
| 请求记录 | 无 | **阶段四** |

---

## 10. 非目标（明确排除）

以下不在本次范围内，避免范围蔓延：

- **部门/项目独立 CRUD**：部门、项目作为场景的可选文本字段存储，不独立建表
- **标签系统**：`tags TEXT[]` 数组存储，不做标签云/搜索
- **费用/计费**：阶段三
- **预算/额度预留**：阶段三
- **请求日志持久化**：阶段四
- **RBAC 细粒度权限**：阶段五
- **场景模板/克隆**：v2 功能
- **Webhook/事件通知**：v2 功能

---

## 11. 验收标准

### 11.1 功能

- [ ] 通过 API 创建场景 → DB 有记录 → `GET /admin/status` 中 modelApis 数量 +1
- [ ] 通过 API 创建场景 → 数据面新路由立即可用（reload 自动触发）
- [ ] 通过 API 创建 API Key → 用该 key 调数据面 200；吊销后同一 key 401
- [ ] 停用的场景 → 数据面返回 404；启用后恢复
- [ ] 删除有活跃 API Key 的场景 → 返回 409，不删
- [ ] 创建重名场景 → 返回 409
- [ ] 引用不存在的 provider → 返回 400 + 字段路径错误
- [ ] `GET /api/v1/config/export` → 返回与 DB 状态等价的 YAML
- [ ] YAML 模式下调写 API → 返回 409 MODE_NOT_SUPPORTED

### 11.2 工程

- [ ] `mvn clean package` 通过
- [ ] 所有新端点有集成测试（真实 HTTP）
- [ ] YAML → DB 迁移脚本可重复执行
- [ ] DB 连接池不泄漏（reload 10 次后连接数稳定）
- [ ] 在途请求不受 reload 影响（并发 10 请求 + reload 期间无 5xx）

---

## 12. 风险与缓解

| 风险 | 缓解 |
|---|---|
| DB 事务与 reload 竞态 | reload 走同一把 `synchronized swapRuntime` 锁；DB 写入失败则不 reload |
| YAML 导入字段映射丢失 | 导入脚本打印未映射字段警告；export 保证可逆 |
| API Key 吊销延迟 | 吊销后强制 reload 刷新内存缓存（当前鉴权路径从内存读） |
| slug 生成冲突 | 后端自动生成时加后缀（`-1`/`-2`）；前端可手动指定 |
| 前端页面等待后端 | 前端先用 Stub 页，等后端 API 就绪后接真实数据 |
