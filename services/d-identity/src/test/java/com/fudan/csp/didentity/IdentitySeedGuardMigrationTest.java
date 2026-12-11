package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = "d-identity.audit.scheduler-enabled=false")
@Testcontainers
class IdentitySeedGuardMigrationTest {
    private static final Path SQL = Path.of("src/main/resources/db/migration");
    private static final String RELEASE_SEED = "R__seed_violation_release_permission.sql";
    private static final Set<String> V6_SEEDS = Set.of(
            "R__seed_deployment_window.sql", "R__seed_identity.sql", "R__seed_m2_dev_room_duration.sql",
            "R__seed_m2_test_room_duration.sql", "R__seed_p4_capabilities.sql", "R__seed_seat_violation_policy.sql",
            "R__seed_ticket_permissions.sql", "R__seed_z_identity_catalog.sql");
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired Flyway applicationFlyway;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path temp;

    @BeforeEach void resetOwnedDatabase() { fixture(SQL).clean(); }

    @Test void req_p_023_v5RevocationHistorySurvivesUpgradeAndRepeatableChecksumChange() throws Exception {
        Path baseline = copy("v5", false);
        fixture(baseline).migrate();
        assertThat(fixture(baseline).info().current().getVersion().toString()).isEqualTo("5");
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id="
                + "(SELECT id FROM rbac_role WHERE code='STUDENT') AND permission_id="
                + "(SELECT id FROM rbac_permission WHERE code='SEAT_BOOK')");
        jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id="
                + "(SELECT id FROM app_user WHERE username='demo.student')");
        long permissions = live("role_permission"), roles = live("user_role");
        Path candidate = copy("upgrade", true);
        assertThat(fixture(candidate).migrate().migrationsExecuted).isGreaterThanOrEqualTo(9);
        assertThat(live("role_permission")).isEqualTo(permissions);
        assertThat(live("user_role")).isEqualTo(roles);
        assertThat(fixture(candidate).info().current().getVersion().toString()).isEqualTo("6");
        assertThat(fixture(candidate).migrate().migrationsExecuted).isZero();
    }

    @Test void req_p_023_seedCallbackIsLocalToEachSeedAndClearedBeforeVersionedWrites() throws Exception {
        Path candidate = copy("candidate", true);
        var probe = new SessionProbe(false);
        fixture(candidate, probe).migrate();
        assertThat(probe.seedFlags).hasSize(8).allMatch("on"::equals);
        assertThat(probe.versionFlags).hasSize(6).noneMatch("on"::equals);
        assertThat(probe.completedFlags).hasSize(14).noneMatch("on"::equals);
        assertThat(probe.afterMigrate).isNotEqualTo("on");
        assertThat(live("user_role")).isEqualTo(2);
        jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id="
                + "(SELECT id FROM app_user WHERE username='demo.student')");
        Files.writeString(candidate.resolve("V7__explicit_test_grant.sql"), """
                INSERT INTO user_role(user_id,role_id)
                SELECT u.id,r.id FROM app_user u CROSS JOIN rbac_role r
                WHERE u.username='demo.student' AND r.code='STUDENT';
                """);
        assertThat(fixture(candidate).migrate().migrationsExecuted).isEqualTo(1);
        assertThat(live("user_role")).isEqualTo(2);
    }

    @Test void req_p_023_failedSeedRollsBackFlagAndDoesNotLeakIntoLaterGrant() throws Exception {
        Path candidate = copy("failed", true);
        Files.writeString(candidate.resolve("R__seed_zz_failure.sql"), "SELECT 1/0;");
        var probe = new SessionProbe(true);
        assertThatThrownBy(() -> fixture(candidate, probe).migrate())
                .hasMessageContaining("division by zero");
        assertThat(probe.seedFlags).hasSize(9).allMatch("on"::equals);
        assertThat(probe.afterError).isNotEqualTo("on");
        assertThat(probe.failedConnectionCleared).isTrue();
        Files.delete(candidate.resolve("R__seed_zz_failure.sql"));
        assertThat(fixture(candidate).migrate().migrationsExecuted).isZero();
        jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id="
                + "(SELECT id FROM app_user WHERE username='demo.student')");
        assertThat(jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT u.id,r.id FROM app_user u "
                + "CROSS JOIN rbac_role r WHERE u.username='demo.student' AND r.code='STUDENT'")).isEqualTo(1);
        assertThat(live("user_role")).isEqualTo(2);
    }

    @Test void req_p_023_autocommitSeedFailsClosedBeforeItCanRestoreARevokedRelation() throws Exception {
        Path candidate = copy("nontransactional", true);
        fixture(candidate).migrate();
        jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id="
                + "(SELECT id FROM app_user WHERE username='demo.student')");
        Path seed = candidate.resolve("R__seed_identity.sql");
        Files.writeString(seed, Files.readString(seed) + "\n-- changed checksum\n");
        Files.writeString(candidate.resolve("R__seed_identity.sql.conf"), "executeInTransaction=false\n");
        assertThatThrownBy(() -> fixture(candidate).migrate())
                .hasMessageContaining("Identity seeds require a transactional Flyway execution");
        assertThat(live("user_role")).isEqualTo(1);
        Files.delete(candidate.resolve("R__seed_identity.sql.conf"));
        assertThat(fixture(candidate).migrate().migrationsExecuted).isEqualTo(1);
        assertThat(live("user_role")).isEqualTo(1);
    }

    @Test void req_p_023_newGuardDdlCanReplayWithoutChangingExistingRelations() throws Exception {
        Path candidate = copy("ddl-replay", true);
        fixture(candidate).migrate();
        long roles = live("user_role"), permissions = live("role_permission");
        Files.copy(candidate.resolve("V6__identity_seed_revocation_guard.sql"),
                candidate.resolve("V7__test_guard_ddl_replay.sql"));
        assertThat(fixture(candidate).migrate().migrationsExecuted).isEqualTo(1);
        assertThat(live("user_role")).isEqualTo(roles);
        assertThat(live("role_permission")).isEqualTo(permissions);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal "
                + "AND tgname IN ('identity_seed_user_role_guard','identity_seed_role_permission_guard')",
                Long.class)).isEqualTo(2);
    }

    @Test void req_m1_008_freshInstallationGrantsReleaseOnlyToSystemAdmin() {
        fixture(SQL).migrate();
        assertThat(releaseRoles()).containsExactly("SYSTEM_ADMIN");
        assertThat(fixture(SQL).migrate().migrationsExecuted).isZero();
    }

    @Test void req_m1_008_upgradeGrantsReleaseButSeedReplayPreservesRevocation() throws Exception {
        Path directory = Files.createDirectory(temp.resolve("release-upgrade"));
        try (var paths = Files.list(SQL)) {
            for (Path source : paths.filter(p -> p.toString().endsWith(".sql")).toList()) {
                if (!source.getFileName().toString().equals(RELEASE_SEED)) {
                    Files.copy(source, directory.resolve(source.getFileName()));
                }
            }
        }
        fixture(directory).migrate();
        assertThat(releaseRoles()).isEmpty();
        Path seed = directory.resolve(RELEASE_SEED);
        Files.copy(SQL.resolve(RELEASE_SEED), seed);
        assertThat(fixture(directory).migrate().migrationsExecuted).isEqualTo(1);
        assertThat(releaseRoles()).containsExactly("SYSTEM_ADMIN");
        assertThat(jdbc.update("""
                UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP
                WHERE permission_id=(SELECT id FROM rbac_permission WHERE code='SEAT_VIOLATION_RELEASE')
                  AND deleted_at IS NULL
                """)).isEqualTo(1);
        Files.writeString(seed, Files.readString(seed) + "\n-- 验证种子重新执行不会恢复旧授权\n");
        assertThat(fixture(directory).migrate().migrationsExecuted).isEqualTo(1);
        assertThat(releaseRoles()).isEmpty();
    }

    private List<String> releaseRoles() {
        return jdbc.queryForList("""
                SELECT r.code FROM role_permission rp
                JOIN rbac_role r ON r.id=rp.role_id
                JOIN rbac_permission p ON p.id=rp.permission_id
                WHERE p.code='SEAT_VIOLATION_RELEASE' AND rp.deleted_at IS NULL
                  AND r.deleted_at IS NULL AND p.deleted_at IS NULL
                """, String.class);
    }

    private Flyway fixture(Path directory, SessionProbe... probes) {
        var callbacks = new ArrayList<>(List.of(applicationFlyway.getConfiguration().getCallbacks()));
        callbacks.addAll(List.of(probes));
        return Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("filesystem:" + directory.toAbsolutePath())
                .callbacks(callbacks.toArray(org.flywaydb.core.api.callback.Callback[]::new))
                .placeholders(Map.of("m2DemoRoomId", "0")).cleanDisabled(false).load();
    }

    private Path copy(String name, boolean latest) throws Exception {
        Path directory = Files.createDirectory(temp.resolve(name));
        try (var paths = Files.list(SQL)) {
            for (Path source : paths.filter(p -> p.toString().endsWith(".sql")).toList()) {
                String filename = source.getFileName().toString();
                // 固定 V5 到 V6 的迁移和种子清单，给测试使用的 V7 留出位置。
                if (filename.startsWith("V") && Integer.parseInt(filename.substring(1, filename.indexOf("__"))) > 6) continue;
                if (!latest && filename.matches("V[6-9].*")) continue;
                if (filename.startsWith("R__") && !V6_SEEDS.contains(filename)) continue;
                String contents = Files.readString(source);
                if (filename.startsWith("R__")) contents += "\n-- " + name + "\n";
                Files.writeString(directory.resolve(filename), contents);
            }
        }
        return directory;
    }

    private long live(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE deleted_at IS NULL", Long.class);
    }

    /** 观察真实的 Flyway 连接，不设置标记或模拟防护。 */
    private static final class SessionProbe extends BaseCallback {
        final List<String> seedFlags = new ArrayList<>(), versionFlags = new ArrayList<>(), completedFlags = new ArrayList<>();
        final boolean observeFailure;
        String afterMigrate, afterError;
        Connection migrationConnection;
        boolean failedConnectionCleared;
        SessionProbe(boolean observeFailure) { this.observeFailure = observeFailure; }
        @Override public String getCallbackName() { return "zz-test-observer"; }
        @Override public boolean supports(Event event, Context context) {
            return event == Event.BEFORE_EACH_MIGRATE || event == Event.AFTER_EACH_MIGRATE
                    || event == Event.AFTER_MIGRATE || event == Event.AFTER_MIGRATE_ERROR;
        }
        @Override public void handle(Event event, Context context) {
            try {
                if (event == Event.BEFORE_EACH_MIGRATE) {
                    migrationConnection = context.getConnection();
                    var flags = context.getMigrationInfo().getScript().startsWith("R__seed_") ? seedFlags : versionFlags;
                    flags.add(flag(context.getConnection()));
                } else if (event == Event.AFTER_EACH_MIGRATE) completedFlags.add(flag(context.getConnection()));
                else if (event == Event.AFTER_MIGRATE) afterMigrate = flag(context.getConnection());
                else if (observeFailure) {
                    afterError = flag(context.getConnection());
                    failedConnectionCleared = migrationConnection.isClosed()
                            || !"on".equals(flag(migrationConnection));
                }
            } catch (java.sql.SQLException error) { throw new IllegalStateException(error); }
        }
        private String flag(Connection connection) throws java.sql.SQLException {
            try (var statement = connection.createStatement();
                    var result = statement.executeQuery("SELECT COALESCE(current_setting('csp.identity_seed',true),'')")) {
                result.next(); return result.getString(1);
            }
        }
    }
}
