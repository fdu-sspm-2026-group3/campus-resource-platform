package com.fudan.csp.didentity.infrastructure;

import com.fudan.csp.didentity.application.AuditDelivery;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Query projection and inbox checkpoint commit together, so replay after a crash remains safe. */
@Component
public class AuditProjection implements AuditDelivery {
    private static final Logger LOG=LoggerFactory.getLogger(AuditProjection.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private volatile boolean stopped;

    public AuditProjection(JdbcTemplate jdbc,PlatformTransactionManager manager,Clock clock) {
        this.jdbc=jdbc; this.transactions=new TransactionTemplate(manager); this.clock=clock;
        this.transactions.setTimeout(20);
    }

    @jakarta.annotation.PreDestroy
    public void stop() {
        stopped=true;
        synchronized(this) { LOG.debug("审计后台投递已停止"); }
    }

    @Override
    public synchronized int drain() {
        if(stopped) return 0;
        int delivered=0;
        for(int i=0;i<20 && !stopped;i++) {
            String[] selected={null};
            try {
                boolean changed=Boolean.TRUE.equals(transactions.execute(status -> {
                    OffsetDateTime now=OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
                    List<String> rows=jdbc.query("SELECT event_id FROM audit_inbox "
                            +"WHERE processed_at IS NULL AND next_attempt_at<=? "
                            +"ORDER BY next_attempt_at,event_id LIMIT 1 FOR UPDATE SKIP LOCKED",
                            (rs,n)->rs.getString(1),now);
                    if(rows.isEmpty()) return false;
                    selected[0]=rows.get(0);
                    jdbc.update("""
                            INSERT INTO audit_event(event_id,service_code,actor_id,actor_type,action,
                                resource_type,resource_id,occurred_at,request_id,payload)
                            SELECT event_id,service_code,(payload->>'actorId')::bigint,payload->>'actorType',
                                payload->>'action',payload->>'resourceType',payload->>'resourceId',
                                (payload->>'occurredAt')::timestamptz,(payload->>'requestId')::uuid,payload
                              FROM audit_inbox WHERE event_id=?
                            ON CONFLICT(event_id) DO NOTHING
                            """,selected[0]);
                    jdbc.update("UPDATE audit_inbox SET processed_at=? WHERE event_id=?",now,selected[0]);
                    return true;
                }));
                if(!changed) break;
                delivered++;
            } catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException e) {
                LOG.warn("审计投影暂未完成，保留持久事件 exception={}",e.getClass().getSimpleName());
                if(selected[0]!=null) {
                    try {
                        jdbc.update("UPDATE audit_inbox SET attempts=attempts+1,next_attempt_at=? "
                                +"WHERE event_id=? AND processed_at IS NULL",
                                OffsetDateTime.ofInstant(clock.instant().plusSeconds(30),ZoneOffset.UTC),selected[0]);
                    } catch(org.springframework.dao.DataAccessException unavailable) {
                        LOG.warn("审计数据库暂不可用，等待下一次扫描");
                    }
                }
                break;
            }
        }
        return delivered;
    }
}
