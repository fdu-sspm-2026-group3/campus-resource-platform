-- 收件箱与投递查询使用同一关联规则，旧消息无需改写或重新投递。
CREATE OR REPLACE FUNCTION notify_business_reference(source_name text, template text, biz text, vars jsonb)
RETURNS text LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT CASE
        WHEN source_name = 'm1-seat'
             AND (
                 (template IN ('SEAT_REMIND_BEFORE','SEAT_REMIND_BEFORE_DEADLINE') AND biz ~ ':remind-before$')
                 OR (template IN ('SEAT_REMIND_GRACE','SEAT_REMIND_GRACE_DEADLINE') AND biz ~ ':remind-grace$')
                 OR (template = 'SEAT_VIOLATED' AND biz ~ ':violated$')
                 OR (template = 'SEAT_MAINTENANCE_CANCELLED' AND biz ~ ':maintenance-cancelled$')
             )
        THEN 'reservation:' || substring(biz FROM '^m1:reservation:([1-9][0-9]{0,18}):(remind-before|remind-grace|violated|maintenance-cancelled)$')
        WHEN source_name = 'm3-ticket'
             AND (
                 (template = 'TICKET_DISPATCHED' AND biz ~ ':dispatched$')
                 OR (template = 'TICKET_ESCALATED' AND biz ~ ':(dispatch-timeout|repair-timeout)$')
                 OR (template = 'TICKET_ACCEPTED' AND biz ~ ':accepted$')
                 OR (template = 'TICKET_ASSIGNED' AND biz ~ ':assigned:[1-9][0-9]*$')
                 OR (template = 'TICKET_ACCEPTANCE_RESULT' AND biz ~ ':acceptance-result:[1-9][0-9]*$')
             )
        THEN 'ticket:' || substring(biz FROM '^M3_NOTIFY:([1-9][0-9]{0,18}):(dispatched|dispatch-timeout|repair-timeout|accepted|assigned:[1-9][0-9]*|acceptance-result:[1-9][0-9]*)$')
        WHEN source_name = 'm2-room' AND template = 'M2_WORKFLOW_EVENT'
             AND biz ~ '^m2-room:record:[1-9][0-9]*:user:[1-9][0-9]*$'
             AND jsonb_typeof(vars->'bookingId') = 'string'
             AND vars->>'bookingId' ~ '^[1-9][0-9]{0,18}$'
        THEN 'room-booking:' || (vars->>'bookingId')
        ELSE NULL
    END
$$;

CREATE INDEX IF NOT EXISTS ix_notify_message_business_reference ON notify_message (
    notify_business_reference(source_service,template_code,biz_key,variables), created_at DESC, id DESC
);
