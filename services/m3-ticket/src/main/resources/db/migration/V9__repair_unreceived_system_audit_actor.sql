-- REQ-M3-009: repair only invalid, unreceived SYSTEM escalation snapshots.
-- V8 and received audit history are immutable. Preserve the original causal event,
-- requestId, occurredAt and all remaining JSON semantics; never mint a new event.
-- Missing actorId is the sole permitted snapshot repair. Its presence makes this
-- script idempotent, including a second direct execution in migration regression.
UPDATE m3_audit_outbox AS queue
SET payload = jsonb_set(queue.payload, '{actorId}', 'null'::jsonb, true),
    status = 'PENDING',
    attempts = 0,
    generation = queue.generation + 1,
    next_retry_at = now(),
    updated_at = now()
FROM ticket_transitions AS transition
WHERE queue.status IN ('PENDING', 'DEAD')
  AND jsonb_typeof(queue.payload) = 'object'
  AND NOT (queue.payload ? 'actorId')
  AND transition.source = 'SYSTEM'
  AND transition.operator_id IS NULL
  AND transition.action = 'ESCALATE'
  AND queue.event_id = 'm3-ticket:transition:' || transition.id::text
  AND queue.payload -> 'eventId' = to_jsonb(queue.event_id)
  AND queue.payload -> 'service' = '"m3-ticket"'::jsonb
  AND queue.payload -> 'resourceType' = '"TICKET"'::jsonb
  AND queue.payload -> 'resourceId' = to_jsonb(transition.ticket_id::text)
  AND queue.payload -> 'action' = to_jsonb('TICKET_' || transition.action)
  AND queue.payload -> 'actorType' = '"SYSTEM"'::jsonb
  AND jsonb_typeof(queue.payload -> 'before') = 'object'
  AND jsonb_typeof(queue.payload -> 'after') = 'object'
  AND queue.payload #> '{before,status}' = to_jsonb(transition.from_status)
  AND queue.payload #> '{after,status}' = to_jsonb(transition.to_status)
  AND jsonb_typeof(queue.payload -> 'requestId') = 'string'
  AND length(queue.payload ->> 'requestId') > 0
  AND jsonb_typeof(queue.payload -> 'occurredAt') = 'string'
  AND length(queue.payload ->> 'occurredAt') > 0;
