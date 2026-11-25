-- ==============================================================================
--  M3 物业报修工单 —— 流转日志补幂等载体（V3）
--
--  Owner: G3 / P5（wangyang）
--  需求:  REQ-M3-002（派单/改派）＋ R-12（写接口必须幂等）
--  断言:  A-RESET —— 空库一次性重放成功（make reset，REQ-P-022）
--
--  为什么不用 tickets 上的那套幂等键（V2）:
--    V2 的 idempotency_key 挂在 tickets 上，语义是"这个键创建了哪张工单"，
--    一张工单只能被一个键创建。而状态迁移是"一张工单上的多次写操作"，
--    一张工单会被派单、开工、完工、验收……各用一个键，无法复用同一列。
--
--  为什么落在 ticket_transitions 而不是新建一张命令表:
--    契约 §3 要求"同键重放不产生第二条副作用（不新增流转日志）"。
--    既然约束对象就是流转日志本身，把键挂在日志行上，唯一索引即约束，
--    不需要另一张表与日志表做两阶段一致性。
-- ==============================================================================

-- R-03 幂等：ADD COLUMN IF NOT EXISTS 可重复执行
ALTER TABLE ticket_transitions ADD COLUMN IF NOT EXISTS idempotency_key    VARCHAR(128);
ALTER TABLE ticket_transitions ADD COLUMN IF NOT EXISTS request_fingerprint CHAR(64);

COMMENT ON COLUMN ticket_transitions.idempotency_key IS
    '客户端 Idempotency-Key；同键重放不得产生第二条流转日志（契约 §3 / R-12）';
COMMENT ON COLUMN ticket_transitions.request_fingerprint IS
    '请求体规范化后的 SHA-256，用于区分"同键重放"与"同键改体"';

-- 带谓词的部分唯一索引：定时任务与数据修复写入的日志没有幂等键，
-- 多行 NULL 不能互相冲突，因此不能直接建 UNIQUE (idempotency_key)。
CREATE UNIQUE INDEX IF NOT EXISTS uq_transitions_idempotency_key
    ON ticket_transitions (idempotency_key) WHERE idempotency_key IS NOT NULL;
