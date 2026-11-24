-- ==============================================================================
--  M3 物业报修工单 —— 超时升级 + 通知外发（V6）
--
--  Owner: G3 / P5（wangyang）
--  块号:  G3-25（超时升级）/ G3-31（通知外发）
--  需求:  REQ-M3-004、REQ-X-010
--  依据:  contracts/m3-ticket.v1.yaml /tickets/{id}/timeline 的 source=SYSTEM 说明、
--        docs/02 §9.3（本地先提交、外发失败进 outbox）
--
--  本迁移只做三件彼此相关的事，因为它们同属"让后台任务能安全地重复扫描"：
--    1. tickets 增加两列的"已升级"标记 —— 升级必须是恰好一次，靠标记而不是靠日志反查；
--    2. 放宽 ticket_transitions 的"状态必须改变"约束 —— 升级不改变工单状态；
--    3. outbox 的 action 域扩展到通知动作 —— 通知与写回共用同一条退避重试通道。
--
--  R-02：V1/V4 已合并，不改它们，一律在这里 ALTER。
--  R-03：ADD COLUMN IF NOT EXISTS；约束先 DROP IF EXISTS 再按需重建。
-- ==============================================================================


-- ==============================================================================
--  1. 升级标记
--
--  为什么不用"日志里有没有 ESCALATE"来判重：
--    · 每次扫描都要 LEFT JOIN 日志并按 action 过滤，代价随历史增长；
--    · 更要紧的是判重与写入不在同一行上 —— 两个实例同时扫描会各写一条日志。
--  “把标记列当锁用”让判重与置位在同一条 UPDATE 里完成（见 EscalationRepository）。
--  分成两列而不是一列：同一张工单可能先"超时未接单"升级一次，修到一半又
--  “超时未完工”再升级一次，两次对应不同的计时起点（dispatched_at / started_at）。
-- ==============================================================================
ALTER TABLE tickets ADD COLUMN IF NOT EXISTS dispatch_escalated_at TIMESTAMPTZ;
ALTER TABLE tickets ADD COLUMN IF NOT EXISTS repair_escalated_at   TIMESTAMPTZ;

COMMENT ON COLUMN tickets.dispatch_escalated_at IS
    'DISPATCHED 超时未接单的升级时间（REQ-M3-004 ①）；非空表示已升级过，保证恰好一次';
COMMENT ON COLUMN tickets.repair_escalated_at IS
    'IN_REPAIR 超时未完工的升级时间（REQ-M3-004 ②）；与 dispatch_escalated_at 分开，因为计时起点不同';

-- 扫描"到点未处理"的工单：部分索引让扫描代价只与待升级工单数量有关，与历史无关
CREATE INDEX IF NOT EXISTS idx_tickets_dispatch_overdue
    ON tickets (dispatched_at)
    WHERE status = 'DISPATCHED' AND deleted_at IS NULL AND dispatch_escalated_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_tickets_repair_overdue
    ON tickets (started_at)
    WHERE status = 'IN_REPAIR' AND deleted_at IS NULL AND repair_escalated_at IS NULL;


-- ==============================================================================
--  2. 允许“升级”这类状态不变的流转
--
--  V1 的 ck_transitions_status_changed 只给 REASSIGN 开了口子。升级（ESCALATE）
--  既不换人也不换状态，只是记一条“这单该有人管了”的审计 —— 若不放宽，
--  写入会撞检查约束，而现象是 500 而不是可解释的拒绝。
--
--  放宽的边界仍然很窄：只有 REASSIGN 与 ESCALATE 允许 from_status = to_status，
--  其余动作照样必须真的改变状态（这条约束是状态机之外的第三道防线）。
-- ==============================================================================
ALTER TABLE ticket_transitions DROP CONSTRAINT IF EXISTS ck_transitions_status_changed;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_transitions_status_changed'
    ) THEN
        ALTER TABLE ticket_transitions
            ADD CONSTRAINT ck_transitions_status_changed
            CHECK (from_status IS DISTINCT FROM to_status OR action IN ('REASSIGN', 'ESCALATE'));
    END IF;
END $$;


-- ==============================================================================
--  3. outbox 的 action 域扩展到通知
--
--  V4 只允许 BLOCK_ROOM / RELEASE_ROOM，长度 16 也放不下 NOTIFY_DISPATCH_TIMEOUT（24）。
--  通知与写回共用一条通道的理由：退避表、认领窗口、DEAD 处理完全相同，
--  分成两张表就要把同一套重试逻辑抄两遍，且"哪些外发卡住了"要查两个地方。
--
--  幂等键的写法保持 {source}:{ticketId}:{action}：
--    M3_MAINTENANCE:{id}:block|release（与 M1 侧同值）
--    M3_NOTIFY:{id}:dispatched|dispatch-timeout|repair-timeout|accepted
--  通知这条同时作为 d-notify 的 bizKey，重试与重复触发都只会发出一条消息（REQ-D-012）。
-- ==============================================================================
ALTER TABLE m3_outbox ALTER COLUMN action TYPE VARCHAR(32);

ALTER TABLE m3_outbox DROP CONSTRAINT IF EXISTS ck_outbox_action;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_outbox_action') THEN
        ALTER TABLE m3_outbox
            ADD CONSTRAINT ck_outbox_action
            CHECK (action IN (
                'BLOCK_ROOM', 'RELEASE_ROOM',
                'NOTIFY_DISPATCHED', 'NOTIFY_DISPATCH_TIMEOUT',
                'NOTIFY_REPAIR_TIMEOUT', 'NOTIFY_ACCEPTED'
            ));
    END IF;
END $$;

COMMENT ON COLUMN m3_outbox.action IS
    'BLOCK_ROOM/RELEASE_ROOM=写回 M1；NOTIFY_*=外发 d-notify（共用退避通道）';
COMMENT ON COLUMN m3_outbox.idempotency_key IS
    'M3_MAINTENANCE:{ticketId}:block|release（与 M1 同值）或 M3_NOTIFY:{ticketId}:{kind}（同时是 bizKey）';


-- ==============================================================================
--  4. 通知外发需要的目标地址与模板参数
--
--  收件人由业务关系决定（派单→处理人，评价→上报人），不存在 tickets 上；
--  "升级至上级"在系统里没有组织层级可查，只能用配置的上级账号
--  （m3.escalation.supervisor-user-id）。这里加两列存放"当时算出来的收件人与变量"，
--  而不是补偿时重新推导：
--    · 补偿发生在几分钟后，此时 assignee 可能已被改派、工单可能已被取消，
--      重新推导会发给错的人；
--    · 排查 DEAD 记录时需要知道当初打算发给谁。
-- ==============================================================================
ALTER TABLE m3_outbox ADD COLUMN IF NOT EXISTS recipient_id BIGINT;
ALTER TABLE m3_outbox ADD COLUMN IF NOT EXISTS payload JSONB;

COMMENT ON COLUMN m3_outbox.recipient_id IS
    '通知收件人（d-notify recipient.userId）；写回动作为空';
COMMENT ON COLUMN m3_outbox.payload IS
    '通知模板变量（d-notify variables）；写入时快照，补偿时不重新推导';
