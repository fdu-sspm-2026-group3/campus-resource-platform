package com.fudan.csp.didentity.config;

import com.fudan.csp.didentity.application.AuditDelivery;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name="d-identity.audit.scheduler-enabled",matchIfMissing=true)
public class AuditSchedule {
    private final AuditDelivery delivery;

    public AuditSchedule(AuditDelivery delivery) { this.delivery=delivery; }

    @Scheduled(fixedDelayString="${d-identity.audit.poll-ms:1000}")
    public void deliver() { delivery.drain(); }
}
