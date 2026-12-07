package com.fudan.csp.m1seat.application;

import com.fudan.csp.m1seat.infrastructure.*;
import java.sql.Timestamp;
import java.time.Clock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 旧维修预约补偿和稳定通知投递，外部故障不撤销已完成的业务。 */
@Component
public class MaintenanceWorker {
    private final MaintenanceRepository maintenance;
    private final ReservationCreationRepository rooms;
    private final ReminderNotifyClient notify;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate transactions;
    public MaintenanceWorker(MaintenanceRepository maintenance,ReservationCreationRepository rooms,
            ReminderNotifyClient notify,JdbcTemplate jdbc,Clock clock,PlatformTransactionManager manager) {
        this.maintenance=maintenance; this.rooms=rooms; this.notify=notify; this.jdbc=jdbc; this.clock=clock;
        transactions=new TransactionTemplate(manager); transactions.setTimeout(40);
    }
    public void runOnce() {
        for(long room:maintenance.rooms()) {
            if(Thread.currentThread().isInterrupted()) return;
            transactions.executeWithoutResult(s->{
                rooms.lockRoom(room);
                maintenance.protectRoom(room,clock.instant(),null,null);
            });
        }
    }
    public void deliver() {
        if(!notify.enabled()) return;
        for(int i=0;i<20 && !Thread.currentThread().isInterrupted();i++) {
            Boolean processed=transactions.execute(s->{
                var rows=jdbc.query("SELECT id,payload::text FROM seat_maintenance_notice WHERE status='PENDING' "
                        +"AND next_attempt_at<=? ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",
                        (r,n)->new Object[]{r.getLong(1),r.getString(2)},Timestamp.from(clock.instant()));
                if(rows.isEmpty()) return false;
                var row=rows.get(0);
                try {
                    notify.post((String)row[1]);
                    jdbc.update("UPDATE seat_maintenance_notice SET status='SENT',sent_at=? WHERE id=?",
                            Timestamp.from(clock.instant()),row[0]);
                } catch(org.springframework.web.client.RestClientException | IllegalArgumentException e) {
                    jdbc.update("UPDATE seat_maintenance_notice SET attempts=attempts+1,next_attempt_at=? WHERE id=?",
                            Timestamp.from(clock.instant().plusSeconds(30)),row[0]);
                }
                return true;
            });
            if(!Boolean.TRUE.equals(processed)) break;
        }
    }
}
