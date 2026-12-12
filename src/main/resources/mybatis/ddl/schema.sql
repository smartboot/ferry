-- ================================================================
-- Ferry DB 模式建表 DDL（Feat Cloud MyBatis 集成的 initial-sql）
-- 每次启动都执行——全部使用 IF NOT EXISTS，幂等安全
-- 本地：H2 文件库（PostgreSQL 兼容模式）
-- 生产：PostgreSQL
-- ================================================================

-- 管理员账户（JWT 认证，阶段一后启用）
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

-- 消费者授权关系（对标阿里云"消费者授权"）：一把 key 可授权访问多个 Model API（N:M）。
-- 多选授权的完整集合存在这里；解除授权即时生效（鉴权逐请求查库，不依赖热更新）。
CREATE TABLE IF NOT EXISTS api_key_grants (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    api_key_id      BIGINT NOT NULL,
    api_id          BIGINT NOT NULL,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(api_key_id, api_id),
    FOREIGN KEY (api_key_id) REFERENCES api_keys(id) ON DELETE CASCADE,
    FOREIGN KEY (api_id) REFERENCES model_apis(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS api_key_grants_by_api ON api_key_grants(api_id);

CREATE INDEX IF NOT EXISTS api_keys_by_hash ON api_keys(key_hash);
CREATE INDEX IF NOT EXISTS api_keys_by_api ON api_keys(api_id);
