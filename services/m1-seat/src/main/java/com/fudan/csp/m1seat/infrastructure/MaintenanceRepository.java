package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 维修取消、日志、提醒和通知意图使用调用方的同一业务事务。 */
@Repository
public class MaintenanceRepository {
    private record Affected(long id, long user, long seat, String status, String ref, String reason) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ReservationReminderRepository reminders;
    private final ReservationAuditRepository audit;
    public MaintenanceRepository(JdbcTemplate jdbc, ObjectMapper json,
            ReservationReminderRepository reminders, ReservationAuditRepository audit) {
        this.jdbc=jdbc; this.json=json; this.reminders=reminders; this.audit=audit;
    }
    public long countImpact(long room, Instant now) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM seat_reservation WHERE room_id=?
                AND status IN ('RESERVED','CHECKED_IN') AND time_to>?
                """, Long.class, room, PostgresTimeBounds.floor(now));
    }
    public List<Long> rooms() {
        return jdbc.queryForList("""
                SELECT DISTINCT b.room_id FROM seat_reservation b JOIN room_block r ON r.room_id=b.room_id
                WHERE b.status IN ('RESERVED','CHECKED_IN') AND r.status='ACTIVE' AND r.source='M3_MAINTENANCE'
                AND b.time_to>r.created_at
                AND (r.time_from IS NULL OR b.time_from<r.time_to AND b.time_to>r.time_from)
                ORDER BY b.room_id LIMIT 100
                """,Long.class);
    }
    public boolean blocked(CheckinRepository.Booking b) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM room_block r WHERE r.room_id=?
                AND r.status='ACTIVE' AND r.source='M3_MAINTENANCE' AND ? > r.created_at
                AND (r.time_from IS NULL OR ? < r.time_to AND ? > r.time_from))
                """,Boolean.class,b.room(),Timestamp.from(b.to()),Timestamp.from(b.from()),Timestamp.from(b.to())));
    }
    public int protectRoom(long room, Instant now, String roomName, String trace) {
        var affected=jdbc.query("""
                SELECT b.id,b.user_id,b.seat_id,b.status,r.source_ref,r.reason
                FROM seat_reservation b JOIN LATERAL (
                  SELECT source_ref,reason FROM room_block r
                  WHERE r.room_id=b.room_id AND r.status='ACTIVE' AND r.source='M3_MAINTENANCE'
                  AND b.time_to>r.created_at
                  AND (r.time_from IS NULL OR b.time_from<r.time_to AND b.time_to>r.time_from)
                  ORDER BY r.created_at,r.id LIMIT 1
                ) r ON true WHERE b.room_id=? AND b.status IN ('RESERVED','CHECKED_IN')
                ORDER BY b.id FOR UPDATE OF b
                """,(r,n)->new Affected(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),
                        r.getString(5),r.getString(6)),room);
        for(var b:affected) {
            jdbc.update("UPDATE seat_reservation SET status='CANCELLED',updated_at=? WHERE id=?",Timestamp.from(now),b.id());
            jdbc.update("""
                    INSERT INTO seat_state_change_log(seat_id,room_id,from_status,to_status,source,source_ref,reason,operator,occurred_at)
                    VALUES (?,?,?,'BLOCKED_BY_MAINTENANCE','M3_MAINTENANCE',?,'ROOM_MAINTENANCE','system',?)
                    """,b.seat(),room,b.status(),b.ref(),Timestamp.from(now));
            reminders.stop(b.id(),now);
            audit.enqueue(b.id(),ReservationAuditRepository.Kind.MAINTENANCE_CANCELLED,b.status(),null,now,trace);
            String name=roomName;
            if(name==null || name.isBlank()) {
                var names=jdbc.queryForList("SELECT response->>'roomName' FROM reservation_creation "
                        +"WHERE user_id=? AND response->>'reservationId'=? ORDER BY created_at,idempotency_key LIMIT 1",
                        String.class,b.user(),Long.toString(b.id()));
                name=names.isEmpty() || names.get(0)==null || names.get(0).isBlank() ? "教室 #"+room : names.get(0);
            }
            var payload=json.valueToTree(Map.of("bizKey","m1:reservation:"+b.id()+":maintenance-cancelled",
                    "templateCode","SEAT_MAINTENANCE_CANCELLED","channel","AUTO",
                    "recipients",List.of(Map.of("userId",b.user())),"variables",Map.of(
                            "roomName",name,"reason",b.reason()==null || b.reason().isBlank() ? "维修" : b.reason(),
                            "blockSource","M3_MAINTENANCE")));
            jdbc.update("INSERT INTO seat_maintenance_notice(reservation_id,payload,next_attempt_at,created_at) "
                    +"VALUES (?,CAST(? AS jsonb),?,?)",b.id(),payload.toString(),Timestamp.from(now),Timestamp.from(now));
        }
        return affected.size();
    }
}
