package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.ByteArrayResource;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real migrations and raw SQL replay; all databases here are disposable containers. */
@Testcontainers
class RoomDurationSeedTest {

    private static final String KEY = "m2.room.2.max-booking-minutes";
    private static final String RESOURCE = "db/migration/R__seed_m2_dev_room_duration.sql";

    @Container
    static final PostgreSQLContainer<?> DEV =
            new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("db_d_identity_dev");

    @Container
    static final PostgreSQLContainer<?> PROD =
            new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("db_d_identity_prod");

    private JdbcTemplate dev;
    private JdbcTemplate prod;

    @BeforeEach
    void req_d_005_migrateDisposableDatabases() {
        dev = database(DEV);
        prod = database(PROD);
        // Isolated fixture reset; a missing seed must remain missing and fail the assertions below.
        dev.update("UPDATE system_config SET config_value='60'::jsonb,version=1,updated_by=NULL "
                + "WHERE config_key=?", KEY);
    }

    @Test
    void req_d_005_confirmedDevRoomStartsAt60AndReplayingDoesNotChangeAnyColumn() throws Exception {
        assertThat(dev.queryForList("SELECT config_value::text FROM system_config WHERE config_key=?",
                String.class, KEY)).containsExactly("60");
        Map<String,Object> before = dev.queryForMap("SELECT * FROM system_config WHERE config_key=?", KEY);
        replay(DEV);
        replay(DEV);
        assertThat(dev.queryForMap("SELECT * FROM system_config WHERE config_key=?", KEY)).isEqualTo(before);
    }

    @Test
    void req_d_005_seedDoesNotOverwriteAdministratorValueOrVersion() throws Exception {
        assertThat(dev.queryForList("SELECT config_value::text FROM system_config WHERE config_key=?",
                String.class, KEY)).containsExactly("60");
        assertThat(dev.update("UPDATE system_config SET config_value='120'::jsonb,version=2,updated_by=999 "
                + "WHERE config_key=?", KEY)).isEqualTo(1);
        Map<String,Object> before = dev.queryForMap("SELECT * FROM system_config WHERE config_key=?", KEY);
        replay(DEV);
        assertThat(dev.queryForMap("SELECT * FROM system_config WHERE config_key=?", KEY)).isEqualTo(before);
    }

    @Test
    void req_d_005_devOnlyConfirmedRoomIsNotAssumedToExistInProduction() {
        assertThat(prod.queryForObject("SELECT count(*) FROM system_config "
                + "WHERE config_key LIKE 'm2.room.%'", Long.class)).isZero();
    }

    private JdbcTemplate database(PostgreSQLContainer<?> container) {
        Flyway.configure().dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId", "2")).load().migrate();
        return new JdbcTemplate(new DriverManagerDataSource(
                container.getJdbcUrl(), container.getUsername(), container.getPassword()));
    }

    private void replay(PostgreSQLContainer<?> container) throws Exception {
        try (Connection connection = java.sql.DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword())) {
            String sql = new ClassPathResource(RESOURCE).getContentAsString(StandardCharsets.UTF_8)
                    .replace("${m2DemoRoomId}", "2");
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
