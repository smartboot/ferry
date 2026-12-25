-- ================================================================
-- Ferry DB 模式建表 DDL（Feat Cloud MyBatis 集成的 initial-sql）
-- 每次启动都执行——全部使用 IF NOT EXISTS，幂等安全
-- 本地：H2 文件库（PostgreSQL 兼容模式）
-- 生产：PostgreSQL
-- ================================================================

-- 管理员账户（浏览器登录：用户名 + PBKDF2-HMAC-SHA256 密码哈希；
-- 首次启动表为空时自动创建 admin 账户，随机初始密码打印到启动日志）
CREATE TABLE IF NOT EXISTS admin_users (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    display_name  VARCHAR(255),
    status        VARCHAR(20) NOT NULL DEFAULT 'active',
    created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 供应商（替代 ferry.yaml services[]）
CREATE TABLE IF NOT EXISTS providers (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    name            VARCHAR(255) NOT NULL UNIQUE,
    protocol        VARCHAR(20) NOT NULL,
    base_url        VARCHAR(1024) NOT NULL,
    api_key_encrypted VARCHAR(2048),
    timeout_ms      INTEGER NOT NULL DEFAULT 120000,
    max_concurrency INTEGER,
    status          VARCHAR(20) NOT NULL DEFAULT 'active',
    description     VARCHAR(1024),
    vendor          VARCHAR(100),
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- vendor（品牌归属，对标阿里云"关联供应商"）：纯管理元数据，便于按供应商统计消耗；
-- 数据面不使用。存量库幂等迁移。
ALTER TABLE providers ADD COLUMN IF NOT EXISTS vendor VARCHAR(100);

-- 模型（供应商能力清单，与 model-apis 解耦）
CREATE TABLE IF NOT EXISTS models (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    provider_id     BIGINT NOT NULL,
    name            VARCHAR(255) NOT NULL,
    display_name    VARCHAR(255),
    model_type      VARCHAR(50),
    context_length  INTEGER,
    status          VARCHAR(20) NOT NULL DEFAULT 'active',
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(provider_id, name),
    FOREIGN KEY (provider_id) REFERENCES providers(id)
);
-- 单价（成本估算用）：每百万 tokens 的单价，NULL = 未定价（该模型不计入估算）。
-- currency 为展示与分组口径（如 CNY/USD），不参与换算。存量库幂等迁移。
ALTER TABLE models ADD COLUMN IF NOT EXISTS input_price NUMERIC(12,6);
ALTER TABLE models ADD COLUMN IF NOT EXISTS output_price NUMERIC(12,6);
ALTER TABLE models ADD COLUMN IF NOT EXISTS currency VARCHAR(8) DEFAULT 'CNY';

-- 模型单价版本（生效时间区间）：价格会变，历史请求按发生时刻的价格记账，
-- 未来的调价可提前录入（到点自动生效）。同一模型区间不可重叠。
-- models.input_price 等列是上一版遗留口径，启动时一次性迁移为开放区间行后不再使用。
CREATE TABLE IF NOT EXISTS model_prices (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    model_id          BIGINT NOT NULL,
    input_price       NUMERIC(12,6),
    output_price      NUMERIC(12,6),
    -- 缓存写入（Anthropic cache creation）：每百万 tokens 单价；NULL = 按输入单价估算
    cache_write_price NUMERIC(12,6),
    -- 缓存读取（OpenAI cached_tokens / Anthropic cache read）：NULL = 按输入单价估算
    cache_read_price  NUMERIC(12,6),
    currency          VARCHAR(8) NOT NULL DEFAULT 'CNY',
    effective_from    TIMESTAMP NOT NULL,
    effective_to      TIMESTAMP,
    created_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(model_id, effective_from),
    FOREIGN KEY (model_id) REFERENCES models(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS model_prices_by_model ON model_prices(model_id);

-- 模型 API 入口（替代 ferry.yaml model-apis[]）
CREATE TABLE IF NOT EXISTS model_apis (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    name            VARCHAR(255) NOT NULL UNIQUE,
    protocol        VARCHAR(20) NOT NULL,
    base_path       VARCHAR(255) NOT NULL DEFAULT '/',
    auth_enabled    BOOLEAN NOT NULL DEFAULT TRUE,
    description     VARCHAR(1024),
    status          VARCHAR(20) NOT NULL DEFAULT 'active',
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 入口下的公开模型
CREATE TABLE IF NOT EXISTS api_models (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    api_id          BIGINT NOT NULL,
    public_name     VARCHAR(255) NOT NULL,
    description     VARCHAR(1024),
    status          VARCHAR(20) NOT NULL DEFAULT 'active',
    position        INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(api_id, public_name),
    FOREIGN KEY (api_id) REFERENCES model_apis(id) ON DELETE CASCADE
);

-- 路由策略
CREATE TABLE IF NOT EXISTS route_strategies (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    api_model_id      BIGINT NOT NULL,
    provider_id       BIGINT NOT NULL,
    model_id          BIGINT,
    weight            INTEGER NOT NULL DEFAULT 100,
    position          INTEGER NOT NULL DEFAULT 0,
    created_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (api_model_id) REFERENCES api_models(id) ON DELETE CASCADE,
    FOREIGN KEY (provider_id) REFERENCES providers(id)
);

-- Fallback 链
CREATE TABLE IF NOT EXISTS fallback_routes (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    api_id          BIGINT NOT NULL,
    provider_id     BIGINT NOT NULL,
    model_id        BIGINT,
    position        INTEGER NOT NULL,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (api_id) REFERENCES model_apis(id) ON DELETE CASCADE,
    FOREIGN KEY (provider_id) REFERENCES providers(id)
);

-- 消费者 API Key
CREATE TABLE IF NOT EXISTS api_keys (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    name            VARCHAR(255) NOT NULL,
    key_hash        VARCHAR(255) NOT NULL UNIQUE,
    key_prefix      VARCHAR(16) NOT NULL,
    api_id          BIGINT,
    status          VARCHAR(20) NOT NULL DEFAULT 'active',
    last_used_at    TIMESTAMP,
    created_by      BIGINT,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at      TIMESTAMP,
    FOREIGN KEY (api_id) REFERENCES model_apis(id) ON DELETE CASCADE
);

-- 消费者密钥的可回显副本（AES-256-GCM 加密，与供应商密钥同一套 Crypto）：
-- 供管理台"示例验证"按需解密取真实密钥；数据面鉴权不依赖此列——仍走 key_hash。
-- 历史密钥该列为 NULL = 未留存副本，无法回显。
ALTER TABLE api_keys ADD COLUMN IF NOT EXISTS key_encrypted VARCHAR(512);

-- 消费者授权关系（对标阿里云"消费者授权"）：一把 key 可授权访问多个 Model API（N:M）。
CREATE TABLE IF NOT EXISTS api_key_grants (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    api_key_id      BIGINT NOT NULL,
    api_id          BIGINT NOT NULL,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(api_key_id, api_id),
    FOREIGN KEY (api_key_id) REFERENCES api_keys(id) ON DELETE CASCADE,
    FOREIGN KEY (api_id) REFERENCES model_apis(id) ON DELETE CASCADE
);

-- 网关实例（实例纳管）：管理台登记各网关实例的 OpenAPI 地址与管理密钥，
-- 主动调它们的 /admin/status 探活、/admin/reload 远程热更新。
-- 本表只存在于"充当管理台"的实例上；被纳管的网关无感知（不要求任何上报逻辑）。
-- 实例纳管是纯管理面数据，不参与数据面路由，不进 FerryConfig 快照。
CREATE TABLE IF NOT EXISTS gateway_instances (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    name                VARCHAR(255) NOT NULL UNIQUE,
    base_url            VARCHAR(1024) NOT NULL,
    -- 该实例 admin.api-keys 之一（AES-256-GCM 加密，接口层永不回显）
    admin_key_encrypted VARCHAR(2048),
    -- 环境标签（prod/test/dev…）：纯管理元数据，便于分组展示
    environment         VARCHAR(100),
    description         VARCHAR(1024),
    -- 最近一次探测结果（手动或后台轮询写入）
    last_probe_at       TIMESTAMP,
    last_probe_ok       BOOLEAN,
    last_probe_error    VARCHAR(1024),
    -- 被纳管网关 /admin/status 返回的 JSON 快照原文
    remote_status       VARCHAR(2048),
    created_at          TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 早期版本的 status（active|disabled 暂停纳管）已删除：纳管只有"登记/解除"两态。
-- 存量库幂等迁移。
ALTER TABLE gateway_instances DROP COLUMN IF EXISTS status;

CREATE INDEX IF NOT EXISTS api_key_grants_by_api ON api_key_grants(api_id);

CREATE INDEX IF NOT EXISTS api_keys_by_hash ON api_keys(key_hash);
CREATE INDEX IF NOT EXISTS api_keys_by_api ON api_keys(api_id);
