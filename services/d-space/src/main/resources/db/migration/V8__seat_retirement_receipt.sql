-- REQ-D-008/004: add only the v2 seat retirement receipt; retain all old operation semantics.
ALTER TABLE space_write_receipt DROP CONSTRAINT IF EXISTS ck_space_write_operation_v2;
ALTER TABLE space_write_receipt ADD CONSTRAINT ck_space_write_operation_v2 CHECK (operation IN (
    'ROOM_CREATE','ROOM_UPDATE','ROOM_DELETE','SEAT_BATCH_CREATE','SEAT_UPDATE',
    'ROOM_CREATE_V2','ROOM_UPDATE_V2','ROOM_DELETE_V2','SEAT_BATCH_CREATE_V2','SEAT_UPDATE_V2',
    'ROOM_AVAILABILITY_V2','SEAT_DELETE_V2'
));
ALTER TABLE space_write_receipt DROP CONSTRAINT IF EXISTS ck_space_write_reply;
ALTER TABLE space_write_receipt ADD CONSTRAINT ck_space_write_reply CHECK (
    (operation IN ('ROOM_DELETE','ROOM_DELETE_V2','SEAT_DELETE_V2')
        AND response_status=204 AND response_body IS NULL)
    OR (response_body IS NOT NULL AND (
        (operation IN ('ROOM_CREATE','ROOM_CREATE_V2') AND response_status=201 AND jsonb_typeof(response_body)='object')
        OR (operation IN ('ROOM_UPDATE','SEAT_UPDATE','ROOM_UPDATE_V2','SEAT_UPDATE_V2','ROOM_AVAILABILITY_V2')
            AND response_status=200 AND jsonb_typeof(response_body)='object')
        OR (operation IN ('SEAT_BATCH_CREATE','SEAT_BATCH_CREATE_V2') AND response_status=201
            AND jsonb_typeof(response_body)='array')
    ))
);
