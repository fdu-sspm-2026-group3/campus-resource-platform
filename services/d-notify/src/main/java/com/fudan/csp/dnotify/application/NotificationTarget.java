package com.fudan.csp.dnotify.application;

import java.util.Set;

/** 数据库按可信业务来源推导关联，网页仅使用固定类型构造站内跳转。 */
public record NotificationTarget(String kind, long id) {
    private static final Set<String> KINDS = Set.of("reservation", "ticket", "room-booking");

    static NotificationTarget fromReference(String reference) {
        if (reference == null) return null;
        int separator = reference.indexOf(':');
        if (separator < 0) return null;
        String kind = reference.substring(0, separator);
        try {
            long id = Long.parseLong(reference.substring(separator + 1));
            return valid(kind, id) ? new NotificationTarget(kind, id) : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    static boolean valid(String kind, Long id) {
        return kind != null && KINDS.contains(kind) && id != null && id > 0;
    }
}
