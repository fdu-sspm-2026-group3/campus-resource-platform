package com.fudan.csp.m1seat.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name="m1.audit.scheduling-enabled",havingValue="true",matchIfMissing=true)
public class RoomBlockAuditScheduling {}
