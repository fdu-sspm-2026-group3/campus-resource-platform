package com.fudan.csp.dnotify.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import java.util.regex.Pattern;

/** 仅识别本系统业务服务的已知消息格式，正文和任意 URL 均不能影响跳转。 */
public record NotificationTarget(String kind, long id) {
    private static final Pattern SEAT=Pattern.compile("m1:reservation:([1-9][0-9]*):remind-(before|grace)");
    private static final Pattern TICKET=Pattern.compile("M3_NOTIFY:([1-9][0-9]*):(dispatched|dispatch-timeout|repair-timeout|accepted|assigned|acceptance-result)(:[1-9][0-9]*)?");
    private static final Pattern ROOM=Pattern.compile("m2-room:record:[1-9][0-9]*:user:[1-9][0-9]*");
    private static final Set<String> SEAT_TEMPLATES=Set.of("SEAT_REMIND_BEFORE","SEAT_REMIND_GRACE",
            "SEAT_REMIND_BEFORE_DEADLINE","SEAT_REMIND_GRACE_DEADLINE");
    private static final Set<String> TICKET_TEMPLATES=Set.of("TICKET_DISPATCHED","TICKET_ESCALATED",
            "TICKET_ACCEPTED","TICKET_ASSIGNED","TICKET_ACCEPTANCE_RESULT");
    static NotificationTarget resolve(String service,String template,String key,String variables,ObjectMapper json) {
        if (service==null || template==null || key==null) return null;
        try {
            var seat=SEAT.matcher(key);
            if ("m1-seat".equals(service) && SEAT_TEMPLATES.contains(template) && seat.matches())
                return new NotificationTarget("reservation",Long.parseLong(seat.group(1)));
            var ticket=TICKET.matcher(key);
            if ("m3-ticket".equals(service) && TICKET_TEMPLATES.contains(template) && ticket.matches())
                return new NotificationTarget("ticket",Long.parseLong(ticket.group(1)));
            if ("m2-room".equals(service) && "M2_WORKFLOW_EVENT".equals(template) && ROOM.matcher(key).matches()) {
                var id=json.readTree(variables).path("bookingId");
                if (id.isTextual() && id.asText().matches("[1-9][0-9]*"))
                    return new NotificationTarget("room-booking",Long.parseLong(id.asText()));
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException | NumberFormatException invalid) {
            // 旧载荷未知或编号溢出时保留通知正文，不提供猜测的目标。
        }
        return null;
    }
}
