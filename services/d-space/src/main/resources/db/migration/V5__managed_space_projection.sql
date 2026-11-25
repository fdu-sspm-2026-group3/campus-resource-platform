-- REQ-D-007/008: preserve v1 local numbers; v2 has a separate global registry.
-- Fail before altering any master data. Inventory includes deleted historical seats.
DO $$
BEGIN
    IF EXISTS (SELECT seat_no FROM seat GROUP BY seat_no HAVING count(*) > 1) THEN
        RAISE EXCEPTION 'SPACE_GLOBAL_NUMBER_INVENTORY_REQUIRED: duplicate legacy seat_no; no automatic renumbering'
            USING HINT = 'Inventory SELECT seat_no,count(*) FROM seat GROUP BY seat_no HAVING count(*)>1; owner must resolve explicitly';
    END IF;
END $$;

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
    SELECT seat_no,id,created_at,updated_at FROM seat ON CONFLICT (seat_no) DO NOTHING;
UPDATE seat SET global_seat_no=seat_no WHERE global_seat_no IS NULL;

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
