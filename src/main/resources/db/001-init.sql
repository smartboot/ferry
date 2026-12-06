-- ================================================================
-- Ferry 阶段一：DB 模式建表 DDL
-- 依赖：PostgreSQL 14+
-- 说明：DB 模式是可选的——不配置 ferry.db 时整个持久层不初始化。
--       首次启动若相关表为空，从 conf/ferry.yaml 导入种子数据。
-- ================================================================

-- 管理员账户（JWT 认证）
CREATE TABLE IF NOT EXISTS admin_users (
    id            BIGSERIAL PRIMARY KEY,
    username      TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,                    -- bcrypt
    display_name  TEXT,
    status        TEXT NOT NULL DEFAULT 'active',   -- active | disabled
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 供应商（替代 ferry.yaml services[]）
CREATE TABLE IF NOT EXISTS providers (
    id              BIGSERIAL PRIMARY KEY,
    name            TEXT NOT NULL UNIQUE,
    protocol        TEXT NOT NULL,                   -- openai | anthropic
    base_url        TEXT NOT NULL,
    api_key_encrypted TEXT,                          -- AES-256-GCM；接口永不回显
    timeout_ms      INTEGER NOT NULL DEFAULT 120000,
    max_concurrency INTEGER,                         -- NULL = 不限制
    status          TEXT NOT NULL DEFAULT 'active',  -- active | disabled
    description     TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 模型（供应商提供的能力清单；与 model-apis 解耦）
CREATE TABLE IF NOT EXISTS models (
    id              BIGSERIAL PRIMARY KEY,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    name            TEXT NOT NULL,                   -- 上游真实模型名
    display_name    TEXT,
    model_type      TEXT,                            -- chat | completion | embedding | ...
    context_length  INTEGER,
    status          TEXT NOT NULL DEFAULT 'active',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(provider_id, name)
);

-- 模型 API 入口（替代 ferry.yaml model-apis[]）
CREATE TABLE IF NOT EXISTS model_apis (
    id              BIGSERIAL PRIMARY KEY,
    name            TEXT NOT NULL UNIQUE,
    protocol        TEXT NOT NULL,                   -- openai | anthropic
    base_path       TEXT NOT NULL DEFAULT '/',
    auth_enabled    BOOLEAN NOT NULL DEFAULT true,
    description     TEXT,
    status          TEXT NOT NULL DEFAULT 'active',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 入口下的公开模型（替代 model-apis[].models[]）
CREATE TABLE IF NOT EXISTS api_models (
    id              BIGSERIAL PRIMARY KEY,
    api_id          BIGINT NOT NULL REFERENCES model_apis(id) ON DELETE CASCADE,
    public_name     TEXT NOT NULL,                   -- 业务方看到的模型名
    description     TEXT,
    status          TEXT NOT NULL DEFAULT 'active',
    position        INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(api_id, public_name)
);

-- 路由策略（替代 model-apis[].models[].providers[]）
CREATE TABLE IF NOT EXISTS route_strategies (
    id                BIGSERIAL PRIMARY KEY,
    api_model_id      BIGINT NOT NULL REFERENCES api_models(id) ON DELETE CASCADE,
    provider_id       BIGINT NOT NULL REFERENCES providers(id),
    model_id          BIGINT REFERENCES models(id),  -- NULL = 同 public_name
    weight            INTEGER NOT NULL DEFAULT 100,
    position          INTEGER NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(api_model_id, provider_id, model_id)
);

-- Fallback 链（替代 model-apis[].fallback[]）
CREATE TABLE IF NOT EXISTS fallback_routes (
    id              BIGSERIAL PRIMARY KEY,
    api_id          BIGINT NOT NULL REFERENCES model_apis(id) ON DELETE CASCADE,
    provider_id     BIGINT NOT NULL REFERENCES providers(id),
    model_id        BIGINT REFERENCES models(id),
    position        INTEGER NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 消费者 API Key（替代 model-apis[].api-keys[]；支持 CRUD）
CREATE TABLE IF NOT EXISTS api_keys (
    id              BIGSERIAL PRIMARY KEY,
    name            TEXT NOT NULL,
    key_hash        TEXT NOT NULL UNIQUE,            -- SHA-256 hex
    key_prefix      TEXT NOT NULL,                   -- 展示用：sk-xxxx 前 8 位
    api_id          BIGINT REFERENCES model_apis(id) ON DELETE CASCADE,
    status          TEXT NOT NULL DEFAULT 'active',  -- active | disabled | revoked
    last_used_at    TIMESTAMPTZ,
    created_by      BIGINT REFERENCES admin_users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS api_keys_by_hash ON api_keys(key_hash);
CREATE INDEX IF NOT EXISTS api_keys_by_api ON api_keys(api_id);
