-- G2-13 / REQ-M2-002、REQ-M2-003：只建立 M2 自有数据，不复制用户或教室主数据。
-- 规则配置表、幂等结果和 outbox 由后续独立迁移建立；本迁移不提供默认业务配置。
CREATE TABLE IF NOT EXISTS room_booking (
    id BIGSERIAL PRIMARY KEY,
    room_id BIGINT NOT NULL CHECK (room_id > 0),
    applicant_id BIGINT NOT NULL CHECK (applicant_id > 0),
    booking_date DATE NOT NULL,
    time_from TIMESTAMPTZ NOT NULL,
    time_to TIMESTAMPTZ NOT NULL,
    purpose TEXT NOT NULL CHECK (purpose ~ '[^[:space:]]'),
    expected_attendees INTEGER NOT NULL CHECK (expected_attendees > 0),
    contact_phone TEXT NOT NULL CHECK (contact_phone ~ '[^[:space:]]'),
    status TEXT NOT NULL,
    current_level INTEGER,
    -- 为后续跨实例并发控制保留版本；不以进程内锁代替数据库一致性。
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT ck_room_booking_time_order CHECK (time_from < time_to),
    CONSTRAINT ck_room_booking_status CHECK (
        status ~ '^PENDING_L[1-9][0-9]*$'
        OR status IN ('APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
    ),
    CONSTRAINT ck_room_booking_current_level CHECK (
        (status LIKE 'PENDING_L%' AND current_level IS NOT NULL
            AND current_level > 0 AND status = 'PENDING_L' || current_level::TEXT)
        OR (status IN ('APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
            AND current_level IS NULL)
    )
);

COMMENT ON COLUMN room_booking.room_id IS
    'D-space 外部标识；只经 HTTP 校验，不建立跨服务外键。';
COMMENT ON COLUMN room_booking.applicant_id IS
    'D-identity 用户标识，来自可信认证主体，不接受客户端代填。';
COMMENT ON COLUMN room_booking.contact_phone IS
    '个人数据：联系电话；仅用于联系，查询按授权脱敏，禁止完整写入日志。';
COMMENT ON COLUMN room_booking.booking_date IS
    '申请日期；校区时区、整点和教室时长上限由应用按已确认规则校验。';
COMMENT ON COLUMN room_booking.updated_at IS
    '插入时提供默认值；后续更新由应用在同一事务内显式维护。';

-- 每个申请保存自己的有序节点快照，配置更新不得改写在途路径。
CREATE TABLE IF NOT EXISTS approval_node (
    id BIGSERIAL PRIMARY KEY,
    booking_id BIGINT NOT NULL REFERENCES room_booking (id),
    level INTEGER NOT NULL CHECK (level > 0),
    approver_role TEXT CHECK (approver_role ~ '[^[:space:]]'),
    status TEXT NOT NULL CHECK (
        status IN ('NOT_STARTED', 'PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
    ),
    deadline_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_approval_node_booking_level UNIQUE (booking_id, level)
);

COMMENT ON COLUMN approval_node.approver_role IS
    '提交时的角色标识快照；允许尚未解析，不代表永久权限，操作时仍须实时授权。';
COMMENT ON COLUMN approval_node.deadline_at IS
    '节点激活时计算；超时配置和边界未确认前不填默认期限。';
COMMENT ON TABLE approval_node IS
    '申请审批链实例；级别连续、当前级别对应节点和串行流转由应用事务保证。';

-- 保留软删除节点的级别唯一性，避免历史记录被重新创建的节点冒用。
CREATE UNIQUE INDEX IF NOT EXISTS uq_approval_node_one_pending
    ON approval_node (booking_id)
    WHERE status = 'PENDING' AND deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS approval_record (
    id BIGSERIAL PRIMARY KEY,
    booking_id BIGINT NOT NULL REFERENCES room_booking (id),
    level INTEGER,
    action TEXT NOT NULL CHECK (
        action IN ('SUBMITTED', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
    ),
    actor_type TEXT NOT NULL CHECK (actor_type IN ('USER', 'SYSTEM')),
    actor_id BIGINT,
    opinion TEXT,
    from_status TEXT,
    to_status TEXT NOT NULL,
    trace_id TEXT NOT NULL CHECK (trace_id ~ '[^[:space:]]'),
    occurred_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_approval_record_node FOREIGN KEY (booking_id, level)
        REFERENCES approval_node (booking_id, level),
    CONSTRAINT ck_approval_record_actor CHECK (
        (actor_type = 'USER' AND actor_id IS NOT NULL AND actor_id > 0)
        OR (actor_type = 'SYSTEM' AND actor_id IS NULL)
    ),
    CONSTRAINT ck_approval_record_from_status CHECK (
        from_status IS NULL OR from_status ~ '^PENDING_L[1-9][0-9]*$'
        OR from_status IN ('APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
    ),
    CONSTRAINT ck_approval_record_to_status CHECK (
        to_status ~ '^PENDING_L[1-9][0-9]*$'
        OR to_status IN ('APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')
    ),
    CONSTRAINT ck_approval_record_rejection CHECK (
        action <> 'REJECTED' OR (opinion IS NOT NULL AND char_length(
            regexp_replace(opinion, '^[[:space:]]+|[[:space:]]+$', '', 'g')
        ) >= 5)
    )
);

COMMENT ON TABLE approval_record IS
    'M2 业务时间线，保留历史；不能替代 D-identity 集中审计。';
COMMENT ON COLUMN approval_record.actor_id IS
    'D-identity 用户标识；系统动作为空，不存姓名、学号或联系方式。';
COMMENT ON COLUMN approval_record.level IS
    '节点动作引用本申请的节点；申请级动作可为空。';
COMMENT ON COLUMN approval_record.occurred_at IS
    '业务发生时刻由应用注入的 Clock 提供，不用入库时刻代替。';

CREATE INDEX IF NOT EXISTS idx_room_booking_applicant_created
    ON room_booking (applicant_id, created_at DESC, id DESC)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_room_booking_status_time
    ON room_booking (status, time_from)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_approval_node_pending_deadline
    ON approval_node (deadline_at, booking_id)
    WHERE status = 'PENDING' AND deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_approval_record_timeline
    ON approval_record (booking_id, occurred_at, id)
    WHERE deleted_at IS NULL;
