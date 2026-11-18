package com.fudan.csp.dspace.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "dspace.audit.scheduling-enabled", havingValue = "true", matchIfMissing = true)
public class SpaceAuditScheduling {}
