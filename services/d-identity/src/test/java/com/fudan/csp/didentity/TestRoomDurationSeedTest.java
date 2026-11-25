package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** REQ-D-005 / REQ-M2-002: explicit opt-in in a disposable test database. */
@Testcontainers
class TestRoomDurationSeedTest {
    @Container static final PostgreSQLContainer<?> TEST =
            new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("db_d_identity_test");
    @Container static final PostgreSQLContainer<?> PROD =
            new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("db_d_identity_prod");

    @Test void req_d_005_testSeedCreatesOnlyConfirmedRoomAndPreservesAdministratorChanges() {
        migrate(TEST, "0");
        JdbcTemplate jdbc = database(TEST);
        assertThat(jdbc.queryForList("SELECT config_key FROM system_config WHERE config_key LIKE 'm2.room.%'"))
                .isEmpty();
        migrate(TEST, "417");
        String key = "m2.room.417.max-booking-minutes";
        assertThat(jdbc.queryForList("SELECT config_value::text FROM system_config WHERE config_key=?",
                String.class, key)).containsExactly("60");
        Map<String,Object> initial = jdbc.queryForMap("SELECT * FROM system_config WHERE config_key=?", key);
        migrate(TEST, "417");
        assertThat(jdbc.queryForMap("SELECT * FROM system_config WHERE config_key=?", key)).isEqualTo(initial);
        jdbc.update("UPDATE system_config SET config_value='120'::jsonb,version=2,updated_by=999 WHERE config_key=?", key);
        Map<String,Object> changed = jdbc.queryForMap("SELECT * FROM system_config WHERE config_key=?", key);
        migrate(TEST, "0");
        migrate(TEST, "417");
        assertThat(jdbc.queryForMap("SELECT * FROM system_config WHERE config_key=?", key)).isEqualTo(changed);
        assertThat(jdbc.queryForList("SELECT config_key FROM system_config WHERE config_key LIKE 'm2.room.%'",
                String.class)).containsExactly(key);
    }

    @Test void req_d_005_testOptInDoesNotInitializeProduction() {
        migrate(PROD, "417");
        assertThat(database(PROD).queryForList("SELECT config_key FROM system_config WHERE config_key LIKE 'm2.room.%'"))
                .isEmpty();
    }

    private void migrate(PostgreSQLContainer<?> pg, String room) {
        Flyway.configure().dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId", room)).load().migrate();
    }
    private JdbcTemplate database(PostgreSQLContainer<?> pg) {
        return new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()));
    }
}
