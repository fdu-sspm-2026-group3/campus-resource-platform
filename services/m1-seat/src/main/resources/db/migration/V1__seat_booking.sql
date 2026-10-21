-- M1 seat booking schema (G1-11 / REQ-M1-010 / REQ-X-005)
-- D-space identifiers are intentionally not foreign keys: each service owns
-- its database and cross-service access is HTTP-only (AGENTS.md R-05/R-09).

CREATE TABLE IF NOT EXISTS seat_reservation (
    id              BIGSERIAL PRIMARY KEY,
    seat_id         BIGINT      NOT NULL,
    room_id         BIGINT      NOT NULL,
    user_id         BIGINT      NOT NULL,
    time_from       TIMESTAMPTZ NOT NULL,
    time_to         TIMESTAMPTZ NOT NULL,
    status          VARCHAR(24) NOT NULL,
    checked_in_at   TIMESTAMPTZ,
    idempotency_key VARCHAR(128) UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_seat_reservation_time CHECK (time_to > time_from),
    CONSTRAINT chk_seat_reservation_status CHECK (
        status IN ('RESERVED', 'CHECKED_IN', 'COMPLETED', 'VIOLATED', 'CANCELLED')
    )
);

CREATE INDEX IF NOT EXISTS idx_seat_reservation_seat_time
    ON seat_reservation (seat_id, time_from, time_to);
CREATE INDEX IF NOT EXISTS idx_seat_reservation_room_time
    ON seat_reservation (room_id, time_from, time_to);
CREATE INDEX IF NOT EXISTS idx_seat_reservation_user_created
    ON seat_reservation (user_id, created_at DESC);

CREATE TABLE IF NOT EXISTS room_block (
    id              BIGSERIAL PRIMARY KEY,
    room_id         BIGINT      NOT NULL,
    source          VARCHAR(24) NOT NULL,
    source_ref      VARCHAR(64) NOT NULL,
    time_from       TIMESTAMPTZ,
    time_to         TIMESTAMPTZ,
    reason          VARCHAR(255),
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    idempotency_key VARCHAR(128) UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    released_at     TIMESTAMPTZ,
    CONSTRAINT chk_room_block_source CHECK (
        source IN ('M2_APPROVAL', 'M3_MAINTENANCE')
    ),
    CONSTRAINT chk_room_block_status CHECK (status IN ('ACTIVE', 'RELEASED')),
    CONSTRAINT chk_room_block_time CHECK (
        time_from IS NULL OR time_to IS NULL OR time_to > time_from
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_room_block_active
    ON room_block (room_id, source, source_ref)
    WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS idx_room_block_room_status_time
    ON room_block (room_id, status, time_from, time_to);

CREATE TABLE IF NOT EXISTS seat_state_change_log (
    id          BIGSERIAL PRIMARY KEY,
    seat_id     BIGINT      NOT NULL,
    room_id     BIGINT      NOT NULL,
    from_status VARCHAR(24),
    to_status   VARCHAR(24) NOT NULL,
    source      VARCHAR(24) NOT NULL,
    source_ref  VARCHAR(64),
    reason      VARCHAR(255),
    operator    VARCHAR(64),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_seat_state_log_source CHECK (
        source IN ('M1_SELF', 'M2_APPROVAL', 'M3_MAINTENANCE')
    ),
    CONSTRAINT chk_seat_state_log_status CHECK (
        to_status IN (
            'AVAILABLE', 'RESERVED', 'CHECKED_IN', 'BLOCKED_BY_APPROVAL',
            'BLOCKED_BY_MAINTENANCE', 'UNAVAILABLE_MASTER', 'SUSPENDED'
        )
    )
);

CREATE INDEX IF NOT EXISTS idx_sscl_seat_time
    ON seat_state_change_log (seat_id, occurred_at DESC);
CREATE INDEX IF NOT EXISTS idx_sscl_room_time
    ON seat_state_change_log (room_id, occurred_at DESC);
