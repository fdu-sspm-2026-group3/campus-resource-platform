-- REQ-D-007/008: preserve v1 local numbers; v2 has a separate global registry.
-- Legacy seeds contain duplicates. Refuse automatic conversion, retain inventory in a view.
-- This migration was introduced locally in this task, never merged or deployed.

ALTER TABLE room ALTER COLUMN department_id DROP NOT NULL;
ALTER TABLE room ADD COLUMN IF NOT EXISTS v1_visible BOOLEAN NOT NULL DEFAULT TRUE;
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='ck_school_room_projection') THEN
        ALTER TABLE room ADD CONSTRAINT ck_school_room_projection
            CHECK (department_id IS NOT NULL OR (visibility='CAMPUS' AND NOT v1_visible));
    END IF;
END $$;

ALTER TABLE seat ADD COLUMN IF NOT EXISTS global_seat_no VARCHAR(64);
CREATE UNIQUE INDEX IF NOT EXISTS uq_seat_global_no ON seat(global_seat_no);
CREATE TABLE IF NOT EXISTS space_seat_number (
    id BIGSERIAL PRIMARY KEY,
    seat_no VARCHAR(64) NOT NULL UNIQUE CHECK (seat_no ~ '[^[:space:]]'),
    seat_id BIGINT NOT NULL REFERENCES seat(id),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);
INSERT INTO space_seat_number(seat_no,seat_id,created_at,updated_at)
    SELECT s.seat_no,s.id,s.created_at,s.updated_at FROM seat s
    WHERE NOT EXISTS (SELECT 1 FROM seat other WHERE other.seat_no=s.seat_no AND other.id<>s.id)
    ON CONFLICT (seat_no) DO NOTHING;
UPDATE seat s SET global_seat_no=n.seat_no FROM space_seat_number n
    WHERE n.seat_id=s.id AND s.global_seat_no IS NULL;
CREATE OR REPLACE VIEW space_global_number_inventory AS
    SELECT seat_no,count(*) AS seat_count,array_agg(id ORDER BY id) AS seat_ids
    FROM seat GROUP BY seat_no HAVING count(*)>1;

-- Existing receipts retain their operation and exact response.
ALTER TABLE space_write_receipt DROP CONSTRAINT IF EXISTS space_write_receipt_operation_check;
ALTER TABLE space_write_receipt DROP CONSTRAINT IF EXISTS ck_space_write_reply;
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='ck_space_write_operation_v2') THEN
        ALTER TABLE space_write_receipt ADD CONSTRAINT ck_space_write_operation_v2 CHECK (operation IN (
            'ROOM_CREATE','ROOM_UPDATE','ROOM_DELETE','SEAT_BATCH_CREATE','SEAT_UPDATE',
            'ROOM_CREATE_V2','ROOM_UPDATE_V2','ROOM_DELETE_V2','SEAT_BATCH_CREATE_V2','SEAT_UPDATE_V2',
            'ROOM_AVAILABILITY_V2'
        ));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='ck_space_write_reply') THEN
        ALTER TABLE space_write_receipt ADD CONSTRAINT ck_space_write_reply CHECK (
            (operation IN ('ROOM_DELETE','ROOM_DELETE_V2') AND response_status=204 AND response_body IS NULL)
            OR (response_body IS NOT NULL AND (
                (operation IN ('ROOM_CREATE','ROOM_CREATE_V2') AND response_status=201 AND jsonb_typeof(response_body)='object')
                OR (operation IN ('ROOM_UPDATE','SEAT_UPDATE','ROOM_UPDATE_V2','SEAT_UPDATE_V2','ROOM_AVAILABILITY_V2')
                    AND response_status=200 AND jsonb_typeof(response_body)='object')
                OR (operation IN ('SEAT_BATCH_CREATE','SEAT_BATCH_CREATE_V2') AND response_status=201
                    AND jsonb_typeof(response_body)='array')
            ))
        );
    END IF;
END $$;
