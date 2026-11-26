package com.fudan.csp.m2room;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** G2-15-T2 / REQ-M2-003：真实配置加载与 Flyway，只使用可丢弃的 PostgreSQL 测试容器。 */
@Testcontainers
class ApprovalFlowSeedTest {
    private static final long ROOM = 73001;
    private static final long APPROVER = 2048;
    private static final String SEED = "db/migration/R__seed_m2_dev_approval_flow.sql";

    @Container
    static final PostgreSQLContainer<?> DEV = database("dev");
    @Container
    static final PostgreSQLContainer<?> TEST = database("test");
    @Container
    static final PostgreSQLContainer<?> PROD = database("prod");

    @Test
    void req_m2_003_explicitDevConfigurationCreatesOnlyOneLevelOneFlow() {
        run(DEV, settings(ROOM, APPROVER), (jdbc, flyway) -> {
            assertSingleFlow(jdbc, ROOM, APPROVER);
            assertNoBookings(jdbc);
        });
    }

    @Test
    void req_m2_003_missingEnvironmentSettingsDisableSeeding() {
        run(DEV, Map.of(), (jdbc, flyway) -> {
            assertEmptyFlows(jdbc);
            assertNoBookings(jdbc);
            assertThat(flyway.getConfiguration().getPlaceholders())
                    .containsEntry("m2DemoRoomId", "0").containsEntry("m2DemoApproverId", "0");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.5", "abc", "true", "9223372036854775808"})
    void req_m2_003_invalidRoomOrApproverNeverCreatesPartialFlow(String invalid) {
        run(DEV, Map.of("M2_DEMO_ROOM_ID", invalid, "M2_DEMO_APPROVER_ID", "2048"),
                (jdbc, flyway) -> {
                    assertEmptyFlows(jdbc);
                    migrate(flyway, Long.toString(ROOM), invalid);
                    assertEmptyFlows(jdbc);
                    assertNoBookings(jdbc);
                });
    }

    @ParameterizedTest
    @ValueSource(longs = {1L, Long.MAX_VALUE})
    void req_m2_003_positiveInt64BoundariesAreStoredWithoutTruncation(long id) {
        run(DEV, settings(id, id), (jdbc, flyway) -> assertSingleFlow(jdbc, id, id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "prod"})
    void req_m2_003_explicitDemoSettingsCannotSeedOtherEnvironments(String environment) {
        run(environment.equals("test") ? TEST : PROD, settings(ROOM, APPROVER), (jdbc, flyway) -> {
            assertEmptyFlows(jdbc);
            assertNoBookings(jdbc);
        });
    }

    @Test
    void req_m2_003_rawReplayAndChangedApproverPreserveEveryExistingColumn() {
        run(DEV, settings(ROOM, APPROVER), (jdbc, flyway) -> {
            assertSingleFlow(jdbc, ROOM, APPROVER);
            var before = snapshot(jdbc);
            // Raw replay proves SQL idempotency even when Flyway would skip an unchanged checksum.
            replay(flyway);
            replay(flyway);
            migrate(flyway, Long.toString(ROOM), "4096");
            assertThat(snapshot(jdbc)).isEqualTo(before);
            assertNoBookings(jdbc);
        });
    }

    @Test
    void req_m2_003_changingRoomInitializesOnlyThePreviouslyUnconfiguredRoom() {
        run(DEV, settings(ROOM, APPROVER), (jdbc, flyway) -> {
            assertSingleFlow(jdbc, ROOM, APPROVER);
            var before = snapshot(jdbc);
            migrate(flyway, Long.toString(ROOM + 1), "4096");
            var after = snapshot(jdbc);
            assertThat(after.get(0)).hasSize(2).containsAll(before.get(0));
            assertThat(after.get(1)).hasSize(2).containsAll(before.get(1));
            assertThat(jdbc.queryForMap("""
                    SELECT f.room_id, f.version_no, f.is_active, n.level, n.approver_user_id
                    FROM approval_flow_version f JOIN approval_flow_node n ON n.flow_version_id=f.id
                    WHERE f.room_id=?
                    """, ROOM + 1)).containsAllEntriesOf(Map.of("room_id", ROOM + 1,
                            "version_no", 1L, "is_active", true, "level", 1, "approver_user_id", 4096L));
            assertNoBookings(jdbc);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "INACTIVE", "DELETED", "NO_NODES"})
    void req_m2_003_existingFlowHistoryIsNeverOverwrittenReactivatedOrRepaired(String state) {
        run(DEV, Map.of(), (jdbc, flyway) -> {
            // Fixture data represents administrator-maintained history, not seed output.
            long id = jdbc.queryForObject("""
                    INSERT INTO approval_flow_version(room_id,version_no,is_active,created_at,deleted_at)
                    VALUES (?,7,?,TIMESTAMPTZ '2026-01-01 00:00:00+00',
                            CASE WHEN ? THEN TIMESTAMPTZ '2026-02-01 00:00:00+00' END) RETURNING id
                    """, Long.class, ROOM, state.equals("ACTIVE"), state.equals("DELETED"));
            if (!state.equals("NO_NODES")) {
                jdbc.update("""
                        INSERT INTO approval_flow_node(flow_version_id,level,approver_user_id)
                        VALUES (?,1,4096),(?,2,8192)
                        """, id, id);
            }
            var before = snapshot(jdbc);
            migrate(flyway, Long.toString(ROOM), Long.toString(APPROVER));
            assertThat(snapshot(jdbc)).isEqualTo(before);
            assertNoBookings(jdbc);
        });
    }

    @Test
    void req_m2_003_nodeWriteFailureRollsBackTheEntireSeed() {
        run(DEV, Map.of(), (jdbc, flyway) -> {
            // Test-only constraint injects a real database rejection in this disposable schema.
            jdbc.execute("ALTER TABLE approval_flow_node ADD CONSTRAINT test_reject_demo_approver "
                    + "CHECK (approver_user_id <> 2048)");
            assertThatThrownBy(() -> migrate(flyway, Long.toString(ROOM), Long.toString(APPROVER)))
                    .isInstanceOf(FlywayException.class).hasStackTraceContaining("test_reject_demo_approver");
            assertEmptyFlows(jdbc);
            assertNoBookings(jdbc);
        });
    }

    private static PostgreSQLContainer<?> database(String suffix) {
        return new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("db_m2_seed_" + suffix);
    }

    private static Map<String, String> settings(long room, long approver) {
        return Map.of("M2_DEMO_ROOM_ID", Long.toString(room), "M2_DEMO_APPROVER_ID", Long.toString(approver));
    }

    private void run(PostgreSQLContainer<?> database, Map<String, String> settings,
            BiConsumer<JdbcTemplate, Flyway> assertions) {
        String schema = "seed_" + UUID.randomUUID().toString().replace("-", "");
        String url = database.getJdbcUrl() + (database.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        new ApplicationContextRunner()
                // Loading the real YAML catches missing environment-to-Flyway wiring as well as missing SQL.
                .withInitializer(context -> context.getEnvironment().getPropertySources().remove("systemEnvironment"))
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class))
                .withPropertyValues("spring.datasource.url=" + url, "spring.datasource.username=" + database.getUsername(),
                        "spring.datasource.password=" + database.getPassword(), "spring.flyway.default-schema=" + schema,
                        "spring.datasource.hikari.maximum-pool-size=2", "spring.profiles.active=dev")
                .withPropertyValues(settings.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                        .toArray(String[]::new))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertions.accept(new JdbcTemplate(context.getBean(DataSource.class)), context.getBean(Flyway.class));
                });
    }

    private void migrate(Flyway initial, String room, String approver) {
        Flyway.configure().dataSource(initial.getConfiguration().getDataSource())
                .defaultSchema(initial.getConfiguration().getDefaultSchema())
                .locations("classpath:db/migration")
                .placeholders(Map.of("m2DemoRoomId", room, "m2DemoApproverId", approver)).load().migrate();
    }

    private void replay(Flyway flyway) {
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            String sql = new ClassPathResource(SEED).getContentAsString(StandardCharsets.UTF_8);
            for (var entry : flyway.getConfiguration().getPlaceholders().entrySet()) {
                sql = sql.replace("${" + entry.getKey() + "}", entry.getValue());
            }
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute(sql);
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        } catch (Exception failure) {
            throw new AssertionError("Real seed replay failed", failure);
        }
    }

    private List<List<Map<String, Object>>> snapshot(JdbcTemplate jdbc) {
        return List.of(jdbc.queryForList("SELECT * FROM approval_flow_version ORDER BY id"),
                jdbc.queryForList("SELECT * FROM approval_flow_node ORDER BY id"));
    }

    private void assertSingleFlow(JdbcTemplate jdbc, long room, long approver) {
        var flows = snapshot(jdbc);
        assertThat(flows.get(0)).as("enabled dev seed must persist exactly one flow").hasSize(1);
        assertThat(flows.get(1)).as("the flow must have exactly one designated approver").hasSize(1);
        var flow = flows.get(0).get(0);
        assertThat(flow).containsAllEntriesOf(Map.of("room_id", room, "version_no", 1L, "is_active", true))
                .containsEntry("deleted_at", null);
        assertThat(flow.get("created_at")).isNotNull();
        assertThat(flows.get(1).get(0)).containsAllEntriesOf(Map.of("flow_version_id", flow.get("id"),
                "level", 1, "approver_user_id", approver)).containsEntry("deleted_at", null);
        assertThat(flows.get(1).get(0).get("created_at")).isNotNull();
    }

    private void assertEmptyFlows(JdbcTemplate jdbc) {
        var flows = snapshot(jdbc);
        assertThat(flows.get(0)).isEmpty();
        assertThat(flows.get(1)).isEmpty();
    }

    private void assertNoBookings(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM room_booking) + (SELECT count(*) FROM approval_node)
                     + (SELECT count(*) FROM approval_record) + (SELECT count(*) FROM booking_submission_receipt)
                """, Long.class)).isZero();
    }
}
