-- G2-05/G2-08：配置中心、配置变更留痕与登录幂等回执。
-- 依据 REQ-D-005（配置在线可改、变更留痕、无需重新部署）与 REQ-D-002（登录）。
-- 不改 V1：角色种子、演示账号与配置初值放在 R__seed_identity.sql（R-02 / R-04）。

CREATE TABLE IF NOT EXISTS system_config (
    config_key   TEXT        PRIMARY KEY,
    config_value JSONB       NOT NULL,
    version      BIGINT      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 种子数据的修改者为空；人工修改后记录用户 ID，不替代下方完整历史。
    updated_by   BIGINT,
    CONSTRAINT ck_system_config_key_nonblank CHECK (config_key ~ '[^[:space:]]'),
    CONSTRAINT ck_system_config_version_positive CHECK (version >= 1)
);

-- 每次修改追加一行，保留旧值、新值与变更人；仅记最后修改者不足以回答"谁改过什么"。
CREATE TABLE IF NOT EXISTS system_config_history (
    id          BIGSERIAL   PRIMARY KEY,
    config_key  TEXT        NOT NULL,
    old_value   JSONB,
    new_value   JSONB       NOT NULL,
    version     BIGINT      NOT NULL CHECK (version >= 1),
    changed_by  BIGINT,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_system_config_history_key_time
    ON system_config_history (config_key, changed_at DESC);

-- 登录幂等回执：同键同请求返回首次签发的令牌，不同请求体返回 409。
-- 凭据再校验发生在读取回执之前，因此密码变更后旧键不会继续换出可用令牌。
CREATE TABLE IF NOT EXISTS login_receipt (
    scope           TEXT        NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash    VARCHAR(64) NOT NULL,
    response        JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (scope, idempotency_key)
);
