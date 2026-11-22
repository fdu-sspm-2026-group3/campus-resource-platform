-- ==============================================================================
--  M3 物业报修工单 —— M1 写回补偿队列（V4）
--
--  Owner: G3 / P5（wangyang）
--  需求:  REQ-X-007（写回失败补偿）/ REQ-M3-003（开工下架）/ REQ-M3-005（验收恢复）
--  依据:  docs/02 §9.3、AGENTS.md R-14（先提交本地事务再调外部服务）
--
--  为什么必须有这张表：
--    开工要调 M1 下架座位、验收要调 M1 恢复。调用放在本地事务里会让外部超时
--    卡住数据库连接；放在事务后又可能在提交后崩溃，丢掉这次调用。
--    契约与 docs/02 §9.3 的结论是：本地先提交，调用失败就落一条 outbox，
--    返回 202 DOWNSTREAM_SYNC_PENDING，由后台按退避重试 —— 不允许静默丢弃。
--
--  idempotency_key 取 M1 契约的写法 {source}:{sourceRef}:{action}，
--  即 M3_MAINTENANCE:{ticketId}:block / :release。它与 M1 侧的幂等键同一个值，
--  重试时 M1 直接返回首次结果，不会重复写阻断或重复恢复座位。
--
--  唯一约束而不是普通索引：一张工单的一次下架、一次恢复各只能有一条补偿记录，
--  并发重试不能产生第二条（否则后台会重复调用，虽然 M1 幂等，但错误计数会失真）。
-- ==============================================================================
CREATE TABLE IF NOT EXISTS m3_outbox (
    id               BIGSERIAL    PRIMARY KEY,

    ticket_id        BIGINT       NOT NULL,
    action           VARCHAR(16)  NOT NULL,

    -- 与 M1 契约一致的幂等键：M3_MAINTENANCE:{ticketId}:block / :release
    idempotency_key  VARCHAR(128) NOT NULL,

    status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING',

    -- 已尝试次数；达到上限后置 DEAD，必须人工介入（docs/02 §9.3）
    attempts         INTEGER      NOT NULL DEFAULT 0,
    next_retry_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    -- 最后一次失败原因，用于管理端"待补偿"列表判断该找谁
    last_error       TEXT,

    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at          TIMESTAMPTZ,

    CONSTRAINT fk_outbox_ticket
        FOREIGN KEY (ticket_id) REFERENCES tickets (id) ON DELETE RESTRICT,

    CONSTRAINT ck_outbox_action CHECK (action IN ('BLOCK_ROOM', 'RELEASE_ROOM')),

    CONSTRAINT ck_outbox_status CHECK (status IN ('PENDING', 'SENT', 'DEAD')),

    CONSTRAINT uq_outbox_idempotency_key UNIQUE (idempotency_key),

    -- 已发送必须有发送时间；未发送不能有（防止"标记成功但不知道什么时候成功"）
    CONSTRAINT ck_outbox_sent_at CHECK ((status = 'SENT') = (sent_at IS NOT NULL))
);

COMMENT ON TABLE  m3_outbox IS 'M3 → M1 写回补偿队列（REQ-X-007，docs/02 §9.3）';
COMMENT ON COLUMN m3_outbox.idempotency_key IS 'M3_MAINTENANCE:{ticketId}:block|release，与 M1 侧同值';
COMMENT ON COLUMN m3_outbox.status IS 'PENDING=待重试，SENT=已同步，DEAD=超限需人工';

-- 后台扫描只取到点的 PENDING；部分索引让扫描代价与已发送历史无关
CREATE INDEX IF NOT EXISTS idx_outbox_due
    ON m3_outbox (next_retry_at) WHERE status = 'PENDING';

-- 管理端"待补偿"列表按工单查
CREATE INDEX IF NOT EXISTS idx_outbox_ticket
    ON m3_outbox (ticket_id);
