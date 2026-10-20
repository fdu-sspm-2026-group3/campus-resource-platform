-- ==============================================================================
--  M3 物业报修工单 —— 核心表（V1）
--
--  Owner: G3 / P5（wangyang）
--  块号:  G3-13（docs/10 §7.1）
--  需求:  REQ-M3-001 / 002 / 005 / 006 / 007 / 008 / 009 / 010
--  断言:  A-RESET —— 空库一次性重放成功（make reset，REQ-P-022）
--
--  硬性约定（AGENTS.md）:
--    R-01  只通过本文件改库，禁止手工 DDL
--    R-03  幂等：CREATE ... IF NOT EXISTS，可重复执行
--    R-06  蛇形命名 / id BIGSERIAL / 时间列 TIMESTAMPTZ / 软删除 deleted_at
--    R-07  contact_phone 属个人数据，出参必须脱敏（形如 138****0000）
--
--  范围说明:
--    本块只建 3 张核心表 —— 工单、流转日志、评价。
--    幂等键记录表属写操作实现块（G3-16 / G3-17），outbox 补偿表属 G3-24，
--    各自独立 migration，避免一次迁移承担多个关注点（R-45 一次一块）。
--
--  枚举值必须与 contracts/m3-ticket.v1.yaml 保持一致；
--  契约变更时同步修改本文件（新增值走 V2，不改本文件——R-02）。
-- ==============================================================================


-- ==============================================================================
--  1. tickets —— 工单主表
--
--  status 取值见契约 TicketStatus（REQ-M3-008 显式状态机）。
--  数据库只保证「状态值合法」，**不保证流转合法**：合法流转由应用层
--  显式状态机判定（G3-14 参数化测试覆盖全部非法流转），此处不做跨行约束。
-- ==============================================================================
CREATE TABLE IF NOT EXISTS tickets (
    id                BIGSERIAL     PRIMARY KEY,

    -- 面向用户的工单编号，形如 T20261020001（契约 TicketCreatedResponse.ticketNo）
    ticket_no         VARCHAR(32)   NOT NULL,
    status            VARCHAR(16)   NOT NULL DEFAULT 'REPORTED',

    -- 故障位置：room_id 必填；seat_id 为空表示整间教室的公共设施故障
    room_id           BIGINT        NOT NULL,
    seat_id           BIGINT,

    category          VARCHAR(32)   NOT NULL,
    description       TEXT          NOT NULL,
    -- 图片 URL 列表，契约限制最多 3 张（REQ-M3-001）
    images            TEXT[]        NOT NULL DEFAULT '{}',

    -- 个人数据（R-07）：入库保留原值，出参必须脱敏
    contact_phone     VARCHAR(20)   NOT NULL,

    reporter_id       BIGINT        NOT NULL,
    assignee_id       BIGINT,

    -- 维修说明，ACCEPT 前必填（REQ-M3-005，缺失返回 400 REPAIR_NOTE_REQUIRED）
    repair_note       TEXT,

    -- 当前是否存在生效中的座位阻断（REQ-X-001 / REQ-X-002）。
    -- 由写回 M1 的结果决定，用于取消工单时判断是否需要调 release（REQ-M3-007）
    room_block_active BOOLEAN       NOT NULL DEFAULT FALSE,

    created_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    dispatched_at     TIMESTAMPTZ,
    started_at        TIMESTAMPTZ,
    completed_at      TIMESTAMPTZ,
    accepted_at       TIMESTAMPTZ,
    cancelled_at      TIMESTAMPTZ,

    -- 软删除（R-06 审计需要，不物理删除）
    deleted_at        TIMESTAMPTZ,

    CONSTRAINT uq_tickets_ticket_no UNIQUE (ticket_no),

    CONSTRAINT ck_tickets_status CHECK (status IN (
        'REPORTED', 'DISPATCHED', 'IN_REPAIR', 'COMPLETED', 'ACCEPTED', 'CANCELLED'
    )),

    CONSTRAINT ck_tickets_category CHECK (category IN (
        'AIR_CONDITIONER', 'LIGHTING', 'PROJECTOR', 'NETWORK',
        'PLUMBING', 'FURNITURE', 'CLEANING', 'OTHER'
    )),

    -- T + 8 位日期 + 至少 3 位流水（契约示例 T20261020001）
    CONSTRAINT ck_tickets_ticket_no_format CHECK (ticket_no ~ '^T[0-9]{11,}$'),

    CONSTRAINT ck_tickets_room_id CHECK (room_id > 0),
    CONSTRAINT ck_tickets_seat_id CHECK (seat_id IS NULL OR seat_id > 0),
    CONSTRAINT ck_tickets_description_len CHECK (char_length(description) BETWEEN 5 AND 2000),
    CONSTRAINT ck_tickets_repair_note_len CHECK (repair_note IS NULL OR char_length(repair_note) BETWEEN 5 AND 2000),
    CONSTRAINT ck_tickets_images_max CHECK (cardinality(images) <= 3),

    -- 维修中的工单必须有处理人（防「已维修中但不知道谁在修」）
    CONSTRAINT ck_tickets_in_repair_has_assignee
        CHECK (status <> 'IN_REPAIR' OR assignee_id IS NOT NULL),

    -- 已完工 / 已验收必须有维修说明（REQ-M3-005）
    CONSTRAINT ck_tickets_done_has_repair_note
        CHECK (status NOT IN ('COMPLETED', 'ACCEPTED') OR repair_note IS NOT NULL),

    -- 终态时间戳与状态一致（审计可追溯，REQ-M3-009）
    CONSTRAINT ck_tickets_accepted_at CHECK (status <> 'ACCEPTED'  OR accepted_at  IS NOT NULL),
    CONSTRAINT ck_tickets_cancelled_at CHECK (status <> 'CANCELLED' OR cancelled_at IS NOT NULL)
);

COMMENT ON TABLE  tickets IS 'M3 工单主表（G3-13 / REQ-M3-001）';
COMMENT ON COLUMN tickets.ticket_no      IS '对外工单编号，形如 T20261020001';
COMMENT ON COLUMN tickets.contact_phone  IS '个人数据（R-07）：出参必须脱敏为 138****0000';
COMMENT ON COLUMN tickets.room_block_active IS '是否存在生效中的 M1 座位阻断（REQ-X-001/002）';
COMMENT ON COLUMN tickets.deleted_at     IS '软删除标记，R-06 禁止物理删除';

-- ---- 索引：服务列表与筛选（REQ-M3-010 三种视角）----------------------------
-- 所有列表查询都带 deleted_at IS NULL，故用部分索引
CREATE INDEX IF NOT EXISTS idx_tickets_status_created
    ON tickets (status, created_at DESC) WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_tickets_reporter_created
    ON tickets (reporter_id, created_at DESC) WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_tickets_assignee_created
    ON tickets (assignee_id, created_at DESC) WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_tickets_room
    ON tickets (room_id) WHERE deleted_at IS NULL;


-- ==============================================================================
--  2. ticket_transitions —— 流转日志（REQ-M3-009 时间线可还原）
--
--  每次状态变更写一行；首次创建（REPORT）的 from_status 为 NULL。
--  改派（REASSIGN）状态不变，是唯一允许 from_status = to_status 的动作。
--  非法流转**不写日志**（契约 §1：拒绝且状态保持不变），因此本表只记录
--  实际发生的迁移，可作为状态机的审计证据。
-- ==============================================================================
CREATE TABLE IF NOT EXISTS ticket_transitions (
    id           BIGSERIAL    PRIMARY KEY,
    ticket_id    BIGINT       NOT NULL,
    from_status  VARCHAR(16),
    to_status    VARCHAR(16)  NOT NULL,
    action       VARCHAR(16)  NOT NULL,
    source       VARCHAR(8)   NOT NULL,

    -- source = SYSTEM（如超时升级 ESCALATE）时无操作人
    operator_id  BIGINT,
    note         TEXT,

    occurred_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT fk_transitions_ticket
        FOREIGN KEY (ticket_id) REFERENCES tickets (id) ON DELETE RESTRICT,

    CONSTRAINT ck_transitions_to_status CHECK (to_status IN (
        'REPORTED', 'DISPATCHED', 'IN_REPAIR', 'COMPLETED', 'ACCEPTED', 'CANCELLED'
    )),

    CONSTRAINT ck_transitions_from_status CHECK (from_status IS NULL OR from_status IN (
        'REPORTED', 'DISPATCHED', 'IN_REPAIR', 'COMPLETED', 'ACCEPTED', 'CANCELLED'
    )),

    CONSTRAINT ck_transitions_action CHECK (action IN (
        'REPORT', 'DISPATCH', 'REASSIGN', 'START', 'COMPLETE',
        'ACCEPT', 'REJECT', 'CANCEL', 'ESCALATE'
    )),

    CONSTRAINT ck_transitions_source CHECK (source IN ('USER', 'SYSTEM')),

    -- 只有改派允许状态不变
    CONSTRAINT ck_transitions_status_changed
        CHECK (from_status IS DISTINCT FROM to_status OR action = 'REASSIGN'),

    -- 只有创建动作的 from_status 为 NULL
    CONSTRAINT ck_transitions_report_from_null
        CHECK ((action = 'REPORT') = (from_status IS NULL)),

    -- 操作人与来源一致：SYSTEM 无人，USER 必须有人
    CONSTRAINT ck_transitions_operator_by_source
        CHECK ((source = 'SYSTEM' AND operator_id IS NULL)
            OR (source = 'USER'   AND operator_id IS NOT NULL))
);

COMMENT ON TABLE  ticket_transitions IS 'M3 工单流转日志（G3-13 / REQ-M3-009 时间线）';
COMMENT ON COLUMN ticket_transitions.from_status IS '首次创建（REPORT）时为 NULL';
COMMENT ON COLUMN ticket_transitions.source IS 'USER=人工操作，SYSTEM=超时升级等定时任务';

-- 时间线查询：按工单取全部记录并按发生顺序排列（契约 GET /tickets/{id}/timeline）
CREATE INDEX IF NOT EXISTS idx_transitions_ticket_time
    ON ticket_transitions (ticket_id, occurred_at, id);


-- ==============================================================================
--  3. ticket_ratings —— 评价（REQ-M3-006，限一次）
--
--  ticket_id 上的唯一约束是「限一次」的最终保证：
--  重复评价在数据库层直接冲突，应用层据此返回 409 TICKET_ALREADY_RATED。
--  这是契约语义，不是可选优化——应用层若漏判，数据库仍不会写出第二条。
-- ==============================================================================
CREATE TABLE IF NOT EXISTS ticket_ratings (
    id          BIGSERIAL    PRIMARY KEY,
    ticket_id   BIGINT       NOT NULL,
    score       SMALLINT     NOT NULL,
    comment     TEXT,
    rated_by    BIGINT       NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT fk_ratings_ticket
        FOREIGN KEY (ticket_id) REFERENCES tickets (id) ON DELETE RESTRICT,

    -- 一个工单只能被评价一次（REQ-M3-006）
    CONSTRAINT uq_ratings_ticket UNIQUE (ticket_id),

    CONSTRAINT ck_ratings_score CHECK (score BETWEEN 1 AND 5),
    CONSTRAINT ck_ratings_comment_len CHECK (comment IS NULL OR char_length(comment) <= 500)
);

COMMENT ON TABLE  ticket_ratings IS 'M3 工单评价（G3-13 / REQ-M3-006，每单限一次）';
COMMENT ON COLUMN ticket_ratings.score IS '1–5 星，契约 RatingRequest.score';
