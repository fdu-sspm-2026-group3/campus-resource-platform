package com.fudan.csp.dnotify.application;

import com.fudan.csp.dnotify.infrastructure.NotifyTemplateEntity;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 保留原厂模板兼容；只改写可信服务的原厂文案，不覆盖自定义模板。 */
final class DefaultBusinessCopy {
    record Text(String subject, String body) {}

    private static final String ROOM_SUBJECT = "【教室预约】申请 ${bookingId} 状态更新";
    private static final String ROOM_BODY = "申请 ${bookingId}，教室 ${roomId}。事件：${action}，状态：${status}，当前级别：${level}。"
            + "预约时间：${timeFrom} 至 ${timeTo}。请在教室预约页面查看详情。";
    private static final Pattern ROOM_KEY = Pattern.compile("m2-room:record:[1-9][0-9]*:user:[1-9][0-9]*");
    private static final Pattern PENDING = Pattern.compile("(CANCEL_)?PENDING_L([1-8])");
    private static final DateTimeFormatter CAMPUS_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private DefaultBusinessCopy() {}

    static Text render(String caller, String key, NotifyTemplateEntity template, Map<String, String> vars, Text fallback) {
        if ("m2-room".equals(caller) && ROOM_KEY.matcher(key).matches()
                && matches(template, "M2_WORKFLOW_EVENT", ROOM_SUBJECT, ROOM_BODY,
                        List.of("bookingId", "roomId", "action", "status", "level", "timeFrom", "timeTo"))) {
            return room(vars, fallback);
        }
        if ("m3-ticket".equals(caller) && key.matches("M3_NOTIFY:[1-9][0-9]*:acceptance-result:[1-9][0-9]*")
                && matches(template, "TICKET_ACCEPTANCE_RESULT", "【报修】工单 ${ticketNo} 验收结果",
                        "您上报的工单 ${ticketNo} 验收结果：${result}。说明：${reason}。",
                        List.of("ticketNo", "result", "reason"))) {
            String action = switch (vars.get("result")) {
                case "验收通过" -> "报修验收通过";
                case "退回维修" -> "报修已退回继续维修";
                default -> null;
            };
            if (action != null) return new Text(action + " · " + vars.get("ticketNo"), fallback.body());
        }
        if ("m3-ticket".equals(caller) && key.matches("M3_NOTIFY:[1-9][0-9]*:accepted")
                && matches(template, "TICKET_ACCEPTED", "【报修】工单 ${ticketNo} 已验收",
                        "工单 ${ticketNo} 已验收通过，感谢您的评价（${rating} 星）。",
                        List.of("ticketNo", "rating")) && vars.get("rating").matches("[1-5]")) {
            return new Text("维修评价已记录（" + vars.get("rating") + " 星） · " + vars.get("ticketNo"),
                    fallback.body());
        }
        return fallback;
    }

    private static boolean matches(NotifyTemplateEntity t, String code, String subject, String body, List<String> vars) {
        return code.equals(t.getCode()) && subject.equals(t.getSubject()) && body.equals(t.getBody())
                && vars.equals(t.getVariables());
    }

    private static Text room(Map<String, String> vars, Text fallback) {
        try {
            Instant from = Instant.parse(vars.get("timeFrom")), to = Instant.parse(vars.get("timeTo"));
            if (!from.isBefore(to) || !vars.get("roomId").matches("[1-9][0-9]*")
                    || !vars.get("bookingId").matches("[1-9][0-9]*")) return fallback;
            String status = vars.get("status");
            String title = roomTitle(vars.get("action"), status);
            String room = vars.get("roomName");
            if (room == null || room.isBlank()) room = "教室 #" + vars.get("roomId");
            return new Text(title, "申请 #" + vars.get("bookingId") + " · " + room + "。预约时间："
                    + CAMPUS_TIME.format(from) + " 至 " + CAMPUS_TIME.format(to) + "（北京时间）。请在教室预约页面查看详情。");
        } catch (DateTimeParseException invalid) { return fallback; }
    }

    private static String roomTitle(String action, String status) {
        var next = PENDING.matcher(status);
        String level = next.matches() ? next.group(2) : "";
        return switch (action) {
            case "SUBMITTED" -> level.isEmpty() ? "教室申请已提交" : "申请已提交，等待第 " + level + " 级审批";
            case "APPROVED" -> "APPROVAL_PENDING_SYNC".equals(status) ? "终审通过，正在确认教室"
                    : level.isEmpty() ? "教室申请审批进度更新"
                    : "第 " + (Integer.parseInt(level) - 1) + " 级已通过，等待第 " + level + " 级审批";
            case "SYNC_CONFIRMED" -> "APPROVED".equals(status) ? "教室已为你预留"
                    : "CANCELLED".equals(status) ? "教室占用已解除" : "教室资源状态已确认";
            case "SYNC_FAILED" -> "REJECTED".equals(status) ? "所选时段冲突，教室未预留" : "教室资源同步未完成";
            case "REJECTED" -> "教室申请未通过";
            case "EXPIRED" -> "审批超时，教室未预留";
            case "CANCEL_REQUESTED" -> "撤销已提交，等待审批";
            case "CANCEL_APPROVED" -> "CANCELLED".equals(status) ? "撤销审批通过，正在确认释放" : "撤销审批进度更新";
            case "CANCEL_REJECTED" -> "撤销未通过，保留原申请";
            case "CANCEL_EXPIRED" -> "撤销审批超时，保留原申请";
            case "CANCELLED" -> "教室申请已撤销";
            case "TRANSFERRED", "TAKEN_OVER" -> "教室申请审批人已变更";
            case "COMPENSATION_RETRIED" -> "教室资源同步正在重试";
            default -> "教室申请进度更新";
        };
    }
}
