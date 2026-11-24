package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class DefaultConfigSeedTest {
    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    private JdbcTemplate jdbc;

    @BeforeEach
    void req_d_005_migrateRealEmptyDatabase() {
        Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId", "0")).load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        jdbc.update("UPDATE system_config SET config_value='\"20:00-22:00\"'::jsonb,version=1,updated_by=NULL "
                + "WHERE config_key='deploy.window'");
    }

    @Test
    void req_d_005_deploymentWindowIsASeededJsonStringAndRawReplayPreservesEveryColumn() throws Exception {
        assertThat(jdbc.queryForList("SELECT config_value #>> '{}' FROM system_config "
                + "WHERE config_key='deploy.window'", String.class)).containsExactly("20:00-22:00");
        assertThat(jdbc.queryForObject("SELECT jsonb_typeof(config_value) FROM system_config "
                + "WHERE config_key='deploy.window'", String.class)).isEqualTo("string");
        Map<String, Object> before = row();
        replay();
        replay();
        assertThat(row()).isEqualTo(before);
        assertThat(historyCount()).isZero();
    }

    @Test
    void req_d_005_deploymentSeedKeepsAdministratorValueVersionAndMetadata() throws Exception {
        assertThat(jdbc.update("UPDATE system_config SET config_value='\"21:00-23:00\"'::jsonb,version=7,"
                + "updated_by=(SELECT id FROM app_user WHERE username='demo.admin') "
                + "WHERE config_key='deploy.window'")).isEqualTo(1);
        Map<String, Object> before = row();
        replay();
        replay();
        assertThat(row()).isEqualTo(before);
        assertThat(historyCount()).isZero();
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM system_config WHERE config_key='deploy.window'");
    }

    private long historyCount() {
        return jdbc.queryForObject("SELECT count(*) FROM system_config_history "
                + "WHERE config_key='deploy.window'", Long.class);
    }

    private void replay() throws Exception {
        try (Connection connection = java.sql.DriverManager.getConnection(
                PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())) {
            ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.support.EncodedResource(
                            new ClassPathResource("db/migration/R__seed_deployment_window.sql"), StandardCharsets.UTF_8));
        }
    }
}
