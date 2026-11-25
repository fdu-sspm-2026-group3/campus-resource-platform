-- ==============================================================================
--  M3 物业报修工单 —— 评价的幂等载体（V5）
--
--  Owner: G3 / P5（wangyang）
--  需求:  REQ-M3-006（同一工单只可评价一次）
--
--  两种"重复"必须分开：
--    1. 同一工单再评一次 —— 业务冲突，409 TICKET_ALREADY_RATED（uq_ratings_ticket 保证）
--    2. 同一次请求超时重发 —— 幂等重放，201 返回首次结果 alreadyProcessed=true
--  契约把评价也列入必须支持 Idempotency-Key 的写操作（R-12），
--  只有唯一约束的话第 2 种会被误报成第 1 种。
--
--  指纹用于区分"同键重放"与"同键改体"：后者返回 409
--  IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY，与上报/派单的判定一致。
-- ==============================================================================
ALTER TABLE ticket_ratings
    ADD COLUMN IF NOT EXISTS idempotency_key     VARCHAR(128),
    ADD COLUMN IF NOT EXISTS request_fingerprint VARCHAR(64);

-- 部分唯一索引：历史行（迁移前写入）没有幂等键，多行 NULL 不能互相冲突
CREATE UNIQUE INDEX IF NOT EXISTS uq_ratings_idempotency_key
    ON ticket_ratings (idempotency_key) WHERE idempotency_key IS NOT NULL;

COMMENT ON COLUMN ticket_ratings.idempotency_key IS '评价请求的幂等键（R-12）';
COMMENT ON COLUMN ticket_ratings.request_fingerprint IS '请求体规范化后的 SHA-256，用于区分重放与改体';
