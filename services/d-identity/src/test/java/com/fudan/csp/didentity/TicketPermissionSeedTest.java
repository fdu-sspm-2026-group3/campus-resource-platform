package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties="d-identity.audit.scheduler-enabled=false")
@Testcontainers
class TicketPermissionSeedTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired JdbcTemplate jdbc;

    @Test void req_d_001_ticketPermissionsAreExplicitAndRevocationSurvivesSeedReplay() {
        assertThat(jdbc.queryForList("SELECT code FROM rbac_permission WHERE code LIKE 'TICKET_%'"
                + " AND built_in AND deleted_at IS NULL ORDER BY code", String.class)).containsExactly(
                "TICKET_DISPATCH", "TICKET_MANAGE", "TICKET_READ", "TICKET_REPAIR", "TICKET_REPORT");
        assertThat(permissions("STUDENT")).contains("TICKET_REPORT", "TICKET_READ").doesNotContain("TICKET_MANAGE", "TICKET_DISPATCH");
        assertThat(permissions("MAINTAINER")).contains("TICKET_READ", "TICKET_REPAIR").doesNotContain("TICKET_MANAGE");
        assertThat(permissions("SYSTEM_ADMIN")).contains("TICKET_DISPATCH", "TICKET_MANAGE", "TICKET_REPAIR");
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id="
                + "(SELECT id FROM rbac_role WHERE code='STUDENT') AND permission_id="
                + "(SELECT id FROM rbac_permission WHERE code='TICKET_REPORT')");
        Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId","0")).load().migrate();
        assertThat(permissions("STUDENT")).doesNotContain("TICKET_REPORT");
    }

    private List<String> permissions(String role) {
        return jdbc.queryForList("SELECT p.code FROM rbac_permission p JOIN role_permission rp ON rp.permission_id=p.id"
                + " JOIN rbac_role r ON r.id=rp.role_id WHERE r.code=? AND rp.deleted_at IS NULL", String.class, role);
    }
}
