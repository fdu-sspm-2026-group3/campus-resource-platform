package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ticket.DownstreamAction;
import java.util.Map;

/** M1 hashes the request body; a retry must use the original values with the same key. */
record RoomWriteback(String reason, Long roomId, Long requestedBy) {

    static RoomWriteback of(DownstreamAction action, String ticketNo, Long roomId, Long operatorId) {
        if (action == DownstreamAction.RELEASE_ROOM) {
            return new RoomWriteback("工单 " + ticketNo + " 结束维修，恢复座位", null, null);
        }
        return new RoomWriteback("工单 " + ticketNo + " 维修中，整室下架", roomId, operatorId);
    }

    Map<String, String> toPayload() {
        return roomId == null ? Map.of("reason", reason)
                : Map.of("reason", reason, "roomId", roomId.toString(), "requestedBy", requestedBy.toString());
    }

    static RoomWriteback fromPayload(DownstreamAction action, Map<String, String> payload) {
        String reason = payload.get("reason");
        if (reason == null || reason.isBlank()) {
            throw new IllegalStateException("M1 写回快照缺少 reason");
        }
        if (action == DownstreamAction.RELEASE_ROOM) {
            return new RoomWriteback(reason, null, null);
        }
        try {
            return new RoomWriteback(reason, Long.parseLong(payload.get("roomId")),
                    Long.parseLong(payload.get("requestedBy")));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("M1 下架快照缺少有效的 roomId 或 requestedBy", e);
        }
    }
}
