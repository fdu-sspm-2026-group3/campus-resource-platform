-- ==============================================================================
--  D-notify 通知服务 —— 核心表
--
--  依据：
--    REQ-D-012  统一通知发送（幂等）
--    REQ-D-014  模板管理
--    REQ-D-015  定时与取消
--    REQ-D-016  发送结果可查
--    AGENTS.md R-01（Flyway 独占 schema）、R-03（幂等迁移）、R-06（命名规范）
--
--  幂等：全部使用 IF NOT EXISTS，重复执行不报错（R-03）
--  时间：统一 TIMESTAMPTZ（R-06）
--  主键：BIGSERIAL（R-06）
-- ==============================================================================

-- ------------------------------------------------------------------------------
-- 1. 通知模板
--    variables 存该模板要求的变量名清单（JSON 数组），发送前据此校验（REQ-D-014）
-- ------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS notify_template (
    id          BIGSERIAL    PRIMARY KEY,
    code        VARCHAR(64)  NOT NULL,
    name        VARCHAR(100) NOT NULL,
    subject     VARCHAR(200) NOT NULL,
    body        TEXT         NOT NULL,
    variables   JSONB        NOT NULL DEFAULT '[]'::jsonb,
    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

COMMENT ON TABLE  notify_template             IS '通知模板（REQ-D-014）';
COMMENT ON COLUMN notify_template.code        IS '模板码，大写下划线，全局唯一';
COMMENT ON COLUMN notify_template.subject     IS '标题模板，支持 ${var} 占位';
COMMENT ON COLUMN notify_template.body        IS '正文模板，支持 ${var} 占位';
COMMENT ON COLUMN notify_template.variables   IS '要求的变量名清单（JSON 数组）';

CREATE UNIQUE INDEX IF NOT EXISTS ux_notify_template_code
    ON notify_template (code);

-- ------------------------------------------------------------------------------
-- 2. 通知消息
--    biz_key 唯一：同一业务动作只发一次（REQ-D-012）
--    request_fingerprint：同键不同请求体的判定依据（R-12）
-- ------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS notify_message (
    id                  BIGSERIAL    PRIMARY KEY,
    message_id          VARCHAR(64)  NOT NULL,
    biz_key             VARCHAR(200) NOT NULL,
    template_code       VARCHAR(64)  NOT NULL,
    channel             VARCHAR(16)  NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    recipients          JSONB        NOT NULL,
    variables           JSONB        NOT NULL,
    subject_rendered    VARCHAR(200),
    body_rendered       TEXT,
    request_fingerprint VARCHAR(64)  NOT NULL,
    scheduled_at        TIMESTAMPTZ,
    sent_at             TIMESTAMPTZ,
    attempt_count       INTEGER      NOT NULL DEFAULT 0,
    last_error          TEXT,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);

COMMENT ON TABLE  notify_message                     IS '通知消息（REQ-D-012/015/016）';
COMMENT ON COLUMN notify_message.message_id          IS '对外消息 ID，ntf_ 前缀';
COMMENT ON COLUMN notify_message.biz_key             IS '业务幂等键，全局唯一（REQ-D-012）';
COMMENT ON COLUMN notify_message.channel             IS 'AUTO / LOG / EMAIL / WECHAT';
COMMENT ON COLUMN notify_message.status              IS 'SCHEDULED / SENT / FAILED / CANCELLED';
COMMENT ON COLUMN notify_message.recipients          IS '接收人数组（JSON）';
COMMENT ON COLUMN notify_message.variables           IS '模板变量（JSON 对象）';
COMMENT ON COLUMN notify_message.request_fingerprint IS '请求体指纹，用于同键不同体的冲突判定';
COMMENT ON COLUMN notify_message.attempt_count       IS '已尝试投递次数（重试用）';
COMMENT ON COLUMN notify_message.last_error          IS '最近一次失败原因';

CREATE UNIQUE INDEX IF NOT EXISTS ux_notify_message_message_id
    ON notify_message (message_id);

CREATE UNIQUE INDEX IF NOT EXISTS ux_notify_message_biz_key
    ON notify_message (biz_key);

-- 调度器扫描到期消息：只关心 SCHEDULED 的，用部分索引减小体积
CREATE INDEX IF NOT EXISTS ix_notify_message_due
    ON notify_message (scheduled_at)
    WHERE status = 'SCHEDULED';

-- 管理端按时间倒序翻页（REQ-D-016）
CREATE INDEX IF NOT EXISTS ix_notify_message_created_at
    ON notify_message (created_at DESC);

-- ------------------------------------------------------------------------------
-- 3. 渠道配置
--    priority 数值越小越优先；AUTO 路由按此排序（REQ-D-013）
-- ------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS notify_channel_config (
    id          BIGSERIAL   PRIMARY KEY,
    code        VARCHAR(16) NOT NULL,
    enabled     BOOLEAN     NOT NULL DEFAULT TRUE,
    priority    INTEGER     NOT NULL DEFAULT 100,
    config      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE  notify_channel_config          IS '渠道配置（REQ-D-013）';
COMMENT ON COLUMN notify_channel_config.code     IS 'LOG / EMAIL / WECHAT';
COMMENT ON COLUMN notify_channel_config.priority IS '数值越小越优先，AUTO 路由依据';

CREATE UNIQUE INDEX IF NOT EXISTS ux_notify_channel_config_code
    ON notify_channel_config (code);
