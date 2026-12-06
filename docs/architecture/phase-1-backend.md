# Ferry 阶段一后端里程碑：双模式运行与资源 CRUD

> 状态：草案 v2（吸收"yaml 模式不依赖数据库"的约束）  
> 适用范围：Ferry 0.x → 1.0 过渡  
> 目标读者：后端开发、前端对接、产品验收  
> 关联文档：[产品定义与路线图](../product/definition-and-roadmap.md)、[当前源码映射与架构差距](source-mapping.md)

---

## 1. 背景与动机

### 1.1 当前后端实际能力

Ferry 后端（截至 master HEAD）实际只做了 4 件事：

| 能力 | 现状 | 局限 |
|---|---|---|
| OpenAI / Anthropic 双协议转发（含跨协议） | 已完成，含流式 | 无 |
| 模型权重路由 + Fallback | YAML 驱动，运行时内存 | 无 CRUD，无持久化 |
| 消费者 API Key 鉴权 | 静态列表校验 | 无创建 / 吊销 / 脱敏回显 |
| 配置热更新（POST /admin/reload） | YAML → 内存原子替换 | 只有一个 reload 端点，无资源级写操作 |
| 累计 token / 延迟统计 | 进程内 AtomicLong，无时间窗口 | 重启归零，无 per-request 日志 |

### 1.2 产品目标与差距

PRD 描述的是"企业 AI 资源管理平台"（场景 / 费用 / 预算 / 多租户），当前后端是"单进程 AI 代理 + YAML 配置"。差距不是补接口，是**后端要长出一整层**。

### 1.3 新增约束（v2 修订）

**yaml 配置方式必须保留——部分部署场景（政企内网、边缘盒子、快速试用）不能依赖数据库。** Ferry 必须支持零外部依赖跑起来，同时支持接入 DB 后解锁管理平台能力。

---

## 2. 双运行模式（核心设计）

### 2.1 模式定义

| | **yaml 模式（轻量）** | **DB 模式（标准）** |
|---|---|---|
| 外部依赖 | 无（单 JAR 即跑） | PostgreSQL |
| 配置真源 | ferry.yaml | 数据库 |
| 配置管理 | 手改 yaml + POST /admin/reload | REST API CRUD |
| 管理员认证 | yaml 内静态凭证 | admin_users 表（JWT） |
| 消费者 API Key | yaml 静态列表 | DB CRUD（创建/吊销/脱敏） |
| 控制台能力 | 只读看板（现有 v1 形态） | 完整管理台（React SPA） |
| 场景/费用/预算（阶段二/三） | **不可用**（无持久层） | 可用 |
| 适用场景 | 内网隔离、边缘部署、PoC、个人用 | 企业管理平台 |

**同一份代码，同一套 API 面 vocabulary**——差异在：写操作在 yaml 模式返回 `409 MODE_NOT_SUPPORTED`，前端据此降级展示只读视图。

### 2.2 模式判定

自动探测，无显式开关：

```
启动时检测 ferry.db 配置段（feat.yaml 或环境变量 FERRY_DB_URL）：
  - 存在且可连接 → DB 模式
  - 不存在        → yaml 模式
```

`GET /admin/status` 返回 `mode: "yaml" | "db"`，前端据此渲染。

### 2.3 设计原则

**保留的**：

- **单 JAR / 单 JVM 部署**（yaml 模式下零外部依赖，DB 模式下仅加 PostgreSQL）
- **Feat Cloud 装配**（@Bean / @Controller / @Autowired）
- **协议转发核心不动**：Forwarder / ProviderRegistry / StreamRelay / MessageConverter 保持现状
- **热更新语义不动**：配置换代仍是原子替换 + 在途引用计数排干
- **yaml 是 yaml 模式的唯一真源**（现有行为完全兼容，包括手工编辑 + reload 工作流）

**新增的**：

- **DB 模式**：PostgreSQL + HikariCP（进程内连接池，不嵌数据库）
- **JWT 认证**：两种模式统一用 JWT 对前端，差异只在用户存储位置
- **资源 CRUD API**：仅 DB 模式生效

**放弃的**：

- ~~"yaml 降级为种子格式"~~（v1 草案的设计——改为 yaml 始终是独立合法模式）
- ~~"进程内 AtomicLong 统计替换"~~（阶段四再做）

---

## 3. 数据模型（仅 DB 模式）

### 3.1 表结构

```sql
-- 管理员账户
CREATE TABLE admin_users (
    id            BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    username      TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,           -- bcrypt
    display_name  TEXT,
    status        TEXT NOT NULL DEFAULT 'active',
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 供应商
CREATE TABLE providers (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    name            TEXT NOT NULL UNIQUE,
    protocol        TEXT NOT NULL,          -- openai | anthropic
    base_url        TEXT NOT NULL,
    api_key_encrypted TEXT,                 -- AES-256-GCM；接口永不回显
    timeout_ms      INTEGER NOT NULL DEFAULT 120000,
    max_concurrency INTEGER,
    status          TEXT NOT NULL DEFAULT 'active',
    description     TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 模型
CREATE TABLE models (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    name            TEXT NOT NULL,
    display_name    TEXT,
    model_type      TEXT,
    context_length  INTEGER,
    status          TEXT NOT NULL DEFAULT 'active',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(provider_id, name)
);

-- 模型 API 入口
CREATE TABLE model_apis (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    name            TEXT NOT NULL UNIQUE,
    protocol        TEXT NOT NULL,
    base_path       TEXT NOT NULL DEFAULT '/',
    auth_enabled    BOOLEAN NOT NULL DEFAULT true,
    description     TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 入口下的公开模型
CREATE TABLE api_models (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    api_id          BIGINT NOT NULL REFERENCES model_apis(id) ON DELETE CASCADE,
    public_name     TEXT NOT NULL,
    description     TEXT,
    status          TEXT NOT NULL DEFAULT 'active',
    position        INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(api_id, public_name)
);

-- 路由策略
CREATE TABLE route_strategies (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    api_model_id    BIGINT NOT NULL REFERENCES api_models(id) ON DELETE CASCADE,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    model_id        BIGINT REFERENCES models(id),
    weight          INTEGER NOT NULL DEFAULT 100,
    position        INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(api_model_id, provider_id, model_id)
);

-- Fallback 链
CREATE TABLE fallback_routes (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    api_id          BIGINT NOT NULL REFERENCES model_apis(id) ON DELETE CASCADE,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    model_id        BIGINT REFERENCES models(id),
    position        INTEGER NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 消费者 API Key
CREATE TABLE api_keys (
    id              BIGINT PRIMARY KEY GENERATED ALWAYS AS IDENTITY,
    name            TEXT NOT NULL,
    key_hash        TEXT NOT NULL UNIQUE,   -- SHA-256
    key_prefix      TEXT NOT NULL,          -- 展示用前缀
    scenario_id     BIGINT,                 -- 阶段二预留
    api_id          BIGINT REFERENCES model_apis(id),
    status          TEXT NOT NULL DEFAULT 'active',
    last_used_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ
);
CREATE INDEX api_keys_by_hash ON api_keys(key_hash);
```

### 3.2 与 YAML 字段对应（导入 / 导出用）

DB 模式首次启动若相关表为空，可选从 `conf/ferry.yaml` 导入种子（`ferry.db.seed: conf/ferry.yaml` 配置项）。`GET /api/v1/config/export` 可导出当前 DB 状态的 YAML（备份 / 版本控制 / 迁移回 yaml 模式）。

字段映射同 v1 草案：`services[] → providers`、`model-apis[] → model_apis + api_models + route_strategies + fallback_routes`、`model-apis[].api-keys[]`（DB 模式下转 api_keys 表，key 只存 hash）。

---

## 4. API 设计

### 4.1 认证（两种模式统一 JWT）

```
POST   /api/v1/auth/login          # → { access_token, refresh_token, expires_in }
POST   /api/v1/auth/refresh
POST   /api/v1/auth/logout
GET    /api/v1/auth/me
```

**用户来源差异**：

| | yaml 模式 | DB 模式 |
|---|---|---|
| 用户存储 | `admin.users: [{username, password}]`（feat.yaml/ferry.yaml 静态配置） | `admin_users` 表 |
| 首次引导 | yaml 里必须写死初始管理员 | 空表时自动生成（admin + 随机密码打到 stdout） |
| 改密 | 改 yaml + reload | API 改密 |
| refresh token | 不持久化（进程内缓存，重启失效） | DB 持久化（重启保留） |

JWT 本身两种模式完全一致（前端无感知）：HS256、access 15min、refresh 7d、rotation。

**yaml 模式默认用户**：不配置 `admin.users` 时退回现有 `admin.api-keys` 静态 key 鉴权（兼容当前 console）。

### 4.2 供应商 / 模型 / 入口 / API Key（仅 DB 模式）

```
GET    /api/v1/providers[/...]     # 列表/详情
POST   /api/v1/providers           # 创建
PUT    /api/v1/providers/{id}      # 更新
DELETE /api/v1/providers/{id}      # 删除

GET    /api/v1/models[/...]        # 同上
GET    /api/v1/model-apis[/...]    # 入口+路由策略整体读写
GET    /api/v1/api-keys[/...]      # 列表脱敏
POST   /api/v1/api-keys            # 创建（唯一一次返回完整 key）
```

**yaml 模式行为**：`GET` 类返回当前 yaml 快照（便于前端统一渲染）；`POST/PUT/DELETE` 返回：

```json
409 { "error": { "code": "MODE_NOT_SUPPORTED",
                 "message": "当前部署为 yaml 配置模式，资源只读。启用数据库模式（ferry.db 配置段）后可管理。" } }
```

前端拿到 409 + 该 code 时降级：写按钮置灰 + 顶部模式提示条。

### 4.3 现有端点（两种模式均可用）

```
GET    /admin/status               # 新增返回 mode 字段
GET    /admin/usage                # 不变
GET    /admin/metrics              # 不变（Prometheus）
POST   /admin/reload               # yaml 模式：重读 yaml；DB 模式：重查 DB
GET    /healthz, /readyz           # 不变
GET    /admin/console              # v1 vanilla 控制台（两模式都保留，React SPA 上线后作为降级路径）
```

### 4.4 响应规范

```json
{ "data": ..., "pagination": { "page": 1, "page_size": 20, "total": 142 } }
{ "error": { "code": "VALIDATION_FAILED", "message": "providers[2].service 未定义", "details": [...] } }
```

---

## 5. 配置加载与热更新

### 5.1 ConfigLoader 双源策略

```
现有（保留）：  ConfigLoader.loadFile(path)     → FerryConfig   # yaml 模式
新增：         ConfigLoader.loadFromDb(repo)   → FerryConfig   # DB 模式
```

`FerryConfig` 不变快照结构完全不变——只是构造来源多了一个。`ProviderRegistry` / `RouterTable` / `Forwarder` 对配置来源无感知。

### 5.2 热更新

- yaml 模式：现有行为（重读 yaml → swapRuntime 原子替换）
- DB 模式：CRUD 写 DB 成功后**自动触发** reload（重查 DB → swapRuntime）；同时保留手动 `POST /admin/reload` 兜底

`swapRuntime` 的 synchronized 串行 + 先换连接池后换路由表 + 在途引用计数排干语义两种模式共用。

### 5.3 yaml 模式完全向后兼容

现有用户的 `ferry.yaml` + `POST /admin/reload` + 手工编辑工作流**一个字都不用改**。不配 `ferry.db` 就永远是现状 + 新增的只读 API。

---

## 6. 认证细节

### 6.1 JWT

```
access_token:  HS256, 15min, payload { sub, username, roles }
refresh_token: 随机 64 字节；DB 模式存 hash 表，yaml 模式进程内缓存
rotation:      refresh 发新 token 旧 token 立即作废；reuse 检测作废全部
secret:        进程启动生成（FERRY_JWT_SECRET 环境变量可固定）
```

### 6.2 拦截器

现有 `AdminAuthInterceptor` 重构为两段：
1. `JwtAuthInterceptor`（新）：校验 JWT，注入用户上下文——挂在 `/api/v1/*` 和 `/admin/*`
2. 静态 key 兜底：未配置 `admin.users` 且 yaml 模式时，`admin.api-keys` 仍可过（兼容期）

### 6.3 加密

- 供应商 key：AES-256-GCM（`FERRY_ENCRYPTION_KEY`），接口永不回显
- 消费者 key：只存 SHA-256（与现状一致）

---

## 7. 非目标（阶段一不做）

- Scenario 场景管理（阶段二，且**只有 DB 模式有**）
- 部门 / 项目 / 多租户（阶段五）
- 费用 / 计费 / 成本（阶段三，只有 DB 模式）
- 预算 + 并发额度（阶段三，只有 DB 模式）
- 请求日志持久化（阶段四，只有 DB 模式）
- 插件运行时（阶段五）
- RBAC 细粒度权限（阶段五，先单角色 admin）
- yaml 模式下的 yaml 文件写回（明确不做：注释丢失问题无解，yaml 模式定位就是手工管理）

---

## 8. 风险与缓解

| 风险 | 缓解 |
|---|---|
| 双模式分支逻辑扩散到转发核心 | 转发核心只认 `FerryConfig` 快照，模式差异收敛在 ConfigLoader / AdminController / 认证三处；CI 跑双模式全量回归 |
| DB 引入破坏"零依赖"卖点 | yaml 模式回归测试是验收硬标准（§10.1）；README 双部署路径说明 |
| CRUD 写 DB 与 reload 竞态 | 写操作 + 触发 reload 走同一把 swapRuntime 锁 |
| JWT secret 在 yaml 模式重启后变化（refresh 失效） | 文档标注 yaml 模式重启需重新登录（可接受）；或 `FERRY_JWT_SECRET` 固定 |
| 模式判定歧义（配了 DB 但连不上） | 启动失败并明确报错，不静默回退 yaml |

---

## 9. 验收标准

### 9.1 yaml 模式回归（零依赖不退化）

- [ ] 不配置 `ferry.db`，`java -jar ferry.jar` 直接跑，行为与当前 master 完全一致
- [ ] 现有 `ferry.yaml` 字段 + 手工编辑 + `POST /admin/reload` 工作流不变
- [ ] 现有 v1 vanilla 控制台可正常登录查看
- [ ] 新增 REST API 在 yaml 模式下：GET 返回快照数据，写操作返回 409 MODE_NOT_SUPPORTED
- [ ] `/admin/status` 返回 `mode: "yaml"`

### 9.2 DB 模式功能

- [ ] PostgreSQL 表结构符合 §3.1，可选 yaml 种子导入
- [ ] 供应商 / 模型 / 入口 / API Key 四类 CRUD 全部可用
- [ ] 创建 API Key 唯一一次返回完整 key，后续查询只返回脱敏前缀
- [ ] 供应商 key 加密存储，接口永不回显
- [ ] CRUD 写入后自动 reload，新请求立即走新配置，在途请求不中断
- [ ] JWT 登录 / 刷新 / 登出全链路
- [ ] `/admin/status` 返回 `mode: "db"`

### 9.3 转发链路（两模式共同）

- [ ] OpenAI / Anthropic 双协议转发 + 跨协议流式转换不回归
- [ ] Fallback 按 route_strategies + fallback_routes（DB 模式）/ yaml（yaml 模式）正确执行

### 9.4 工程

- [ ] `mvn clean package` 通过；单 JAR 双模式可启动
- [ ] docker-compose 提供 yaml 模式（无 pg）和 DB 模式（含 pg）两种拓扑
- [ ] 认证 / 加密 / 配置加载核心路径有测试

---

## 10. 交付物清单

| 交付物 | 说明 |
|---|---|
| `docs/architecture/phase-1-backend.md` | 本文档 |
| `schema/001-initial.sql` | 建表 DDL |
| `src/.../persistence/` | DB 连接 + Repository（仅 DB 模式激活） |
| `src/.../auth/` | JWT 模块（双模式统一） |
| `src/.../api/v1/` | REST 控制器（GET 双模式，写仅 DB） |
| `ConfigLoader.loadFromDb()` | 新增数据源 |
| `conf/ferry.yaml` | 不变（新增 `admin.users` 可选段） |
| `docker-compose.yml` | 两种拓扑 |
| 测试 | 双模式回归 + REST API 集成 |

---

## 11. 与后续阶段的关系

阶段二起的场景 / 费用 / 预算 / 请求日志**只存在于 DB 模式**——这些能力天然需要持久层。yaml 模式是纯网关形态（转发 + 静态配置 + 只读看板），它是 Ferry 的"Lite 版"定位，长期保留：

- 边缘 / 隔离网络部署：永远跑 yaml 模式
- 企业管理平台：DB 模式起步
- 试用 / PoC：yaml 模式起步，需要管理能力时加 PostgreSQL 升级，配置可导出迁移
