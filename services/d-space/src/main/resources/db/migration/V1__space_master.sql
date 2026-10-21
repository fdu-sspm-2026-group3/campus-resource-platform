-- G1-02；关联 REQ-D-007、REQ-D-008、REQ-D-009、REQ-D-010、REQ-D-011。
-- 按 P2 确认的当前 v1 契约约束建模。
-- 仅含 D-space 主数据，不承载 M1 预约、阻断或跨服务外键。

CREATE TABLE IF NOT EXISTS room (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    location VARCHAR(255) NOT NULL,
    department_id BIGINT NOT NULL,
    capacity INTEGER NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT ck_room_name_nonblank CHECK (name ~ '[^[:space:]]'),
    CONSTRAINT ck_room_location_nonblank CHECK (location ~ '[^[:space:]]'),
    CONSTRAINT ck_room_department_positive CHECK (department_id > 0),
    CONSTRAINT ck_room_capacity_positive CHECK (capacity > 0)
);

-- 院系由 D-identity 拥有，不建立跨库外键。
CREATE INDEX IF NOT EXISTS idx_room_department_live
    ON room (department_id)
    WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS seat (
    id BIGSERIAL PRIMARY KEY,
    room_id BIGINT NOT NULL,
    seat_no VARCHAR(64) NOT NULL,
    power_socket_type VARCHAR(8) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_seat_room FOREIGN KEY (room_id)
        REFERENCES room (id) ON DELETE RESTRICT,
    CONSTRAINT ck_seat_no_nonblank CHECK (seat_no ~ '[^[:space:]]'),
    CONSTRAINT ck_seat_power_socket_type
        CHECK (power_socket_type IN ('FIXED', 'RAIL', 'NONE')),
    -- 包含软删除记录，阻止注销后的编号被新座位复用；不保留改号前的旧编号。
    CONSTRAINT uq_seat_room_no UNIQUE (room_id, seat_no)
);

CREATE INDEX IF NOT EXISTS idx_seat_room_active_live
    ON seat (room_id, active)
    WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS room_weekly_open_window (
    id BIGSERIAL PRIMARY KEY,
    room_id BIGINT NOT NULL,
    day_of_week SMALLINT NOT NULL,
    start_minute SMALLINT NOT NULL,
    end_minute SMALLINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_weekly_window_room FOREIGN KEY (room_id)
        REFERENCES room (id) ON DELETE RESTRICT,
    CONSTRAINT ck_weekly_window_day CHECK (day_of_week BETWEEN 1 AND 7),
    CONSTRAINT ck_weekly_window_start CHECK (start_minute BETWEEN 0 AND 1439),
    CONSTRAINT ck_weekly_window_end CHECK (end_minute BETWEEN 1 AND 1440),
    CONSTRAINT ck_weekly_window_order CHECK (start_minute < end_minute)
);

-- 精确重复由数据库拦截；部分重叠由后续应用在锁定所属 room 后校验。
CREATE UNIQUE INDEX IF NOT EXISTS uq_weekly_window_live
    ON room_weekly_open_window (room_id, day_of_week, start_minute, end_minute)
    WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS room_open_exception (
    id BIGSERIAL PRIMARY KEY,
    room_id BIGINT NOT NULL,
    exception_date DATE NOT NULL,
    reason TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_open_exception_room FOREIGN KEY (room_id)
        REFERENCES room (id) ON DELETE RESTRICT,
    CONSTRAINT ck_open_exception_reason_nonblank CHECK (reason ~ '[^[:space:]]')
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_open_exception_date_live
    ON room_open_exception (room_id, exception_date)
    WHERE deleted_at IS NULL;

-- 父例外存在但无有效子时段表示整日关闭，不回退周规则。
CREATE TABLE IF NOT EXISTS room_open_exception_window (
    id BIGSERIAL PRIMARY KEY,
    exception_id BIGINT NOT NULL,
    start_minute SMALLINT NOT NULL,
    end_minute SMALLINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT fk_exception_window_parent FOREIGN KEY (exception_id)
        REFERENCES room_open_exception (id) ON DELETE RESTRICT,
    CONSTRAINT ck_exception_window_start CHECK (start_minute BETWEEN 0 AND 1439),
    CONSTRAINT ck_exception_window_end CHECK (end_minute BETWEEN 1 AND 1440),
    CONSTRAINT ck_exception_window_order CHECK (start_minute < end_minute)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_exception_window_live
    ON room_open_exception_window (exception_id, start_minute, end_minute)
    WHERE deleted_at IS NULL;
