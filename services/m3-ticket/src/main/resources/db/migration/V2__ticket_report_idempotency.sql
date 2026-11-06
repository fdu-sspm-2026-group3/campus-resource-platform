-- ==============================================================================
--  V2 —— 上报幂等回执（R-12 / REQ-M3-001 / 契约 info.description §3）
--
--  契约 §3 要求：同键同体重放返回首次结果（alreadyProcessed=true）且不产生
--  第二条副作用；同键不同体返回 409 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY。
--
--  实现选择：**工单本身就是幂等回执**，不另建幂等表。
--    - idempotency_key  唯一（部分索引，允许 NULL 以兼容历史行）
--    - request_fingerprint 规范化请求体的 SHA-256，用于区分「同键同体」与「同键不同体」
--  好处：回执与业务对象同事务落库，不会出现"幂等表写成功、工单写失败"的半成品。
--
--  幂等性（R-03）：ADD COLUMN / CREATE INDEX 均带 IF NOT EXISTS；
--  ADD CONSTRAINT 无 IF NOT EXISTS 语法，用 DO 块按约束名判存。
-- ==============================================================================

ALTER TABLE tickets ADD COLUMN IF NOT EXISTS idempotency_key    VARCHAR(128);
ALTER TABLE tickets ADD COLUMN IF NOT EXISTS request_fingerprint CHAR(64);

COMMENT ON COLUMN tickets.idempotency_key     IS '上报接口的 Idempotency-Key 原文（R-12），用于同键重放';
COMMENT ON COLUMN tickets.request_fingerprint IS '规范化请求体的 SHA-256，用于判定同键是否同体';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_tickets_idempotency_key_len'
    ) THEN
        ALTER TABLE tickets ADD CONSTRAINT ck_tickets_idempotency_key_len
            CHECK (idempotency_key IS NULL OR char_length(idempotency_key) BETWEEN 8 AND 128);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_tickets_fingerprint_len'
    ) THEN
        ALTER TABLE tickets ADD CONSTRAINT ck_tickets_fingerprint_len
            CHECK (request_fingerprint IS NULL OR char_length(request_fingerprint) = 64);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_tickets_idempotency_paired'
    ) THEN
        -- 键与指纹成对出现：只有键没有指纹就无法判定"同键是否同体"
        ALTER TABLE tickets ADD CONSTRAINT ck_tickets_idempotency_paired
            CHECK ((idempotency_key IS NULL) = (request_fingerprint IS NULL));
    END IF;
END $$;

-- 部分唯一索引：同键只允许一张工单；NULL 不参与唯一性（历史数据无键）
CREATE UNIQUE INDEX IF NOT EXISTS uq_tickets_idempotency_key
    ON tickets (idempotency_key) WHERE idempotency_key IS NOT NULL;
