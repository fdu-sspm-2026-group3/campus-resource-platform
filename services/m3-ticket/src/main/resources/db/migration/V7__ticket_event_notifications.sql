-- REQ-M3-002/005, REQ-X-010 Retain previous action values and queue history.
ALTER TABLE m3_outbox DROP CONSTRAINT IF EXISTS ck_outbox_action;
ALTER TABLE m3_outbox ADD CONSTRAINT ck_outbox_action CHECK(action IN (
    'BLOCK_ROOM', 'RELEASE_ROOM', 'NOTIFY_DISPATCHED', 'NOTIFY_DISPATCH_TIMEOUT',
    'NOTIFY_REPAIR_TIMEOUT', 'NOTIFY_ACCEPTED', 'NOTIFY_ASSIGNED', 'NOTIFY_ACCEPTANCE_RESULT'
));
COMMENT ON COLUMN m3_outbox.idempotency_key IS
    'M1 keys unchanged; new assigned/acceptance-result notification keys include committed transitionId';
