package com.fudan.csp.dspace;

import java.sql.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class SpaceProjectionMigrationTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Test void req_d_008_legacySeedUpgradeInventoriesDuplicatesAndRepeatRetainsReplyConstraint() throws Exception {
        Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())
                .target("4").load().migrate();
        try(var connection=DriverManager.getConnection(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())) {
            assertThat(count(connection,"SELECT count(*) FROM seat")).isEqualTo(9);
            Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()).load().migrate();
            assertThat(count(connection,"SELECT count(*) FROM space_global_number_inventory")).isEqualTo(3);
            assertThat(count(connection,"SELECT count(*) FROM seat WHERE global_seat_no IS NOT NULL")).isEqualTo(1);
            assertThat(count(connection,"SELECT count(*) FROM seat WHERE seat_no='A01'")).isEqualTo(3);
            assertThat(count(connection,"SELECT count(*) FROM space_seat_number")).isEqualTo(1);
            try(var statement=connection.createStatement()) {
                statement.execute(new String(new ClassPathResource("db/migration/V5__managed_space_projection.sql")
                        .getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
            }
            assertThat(count(connection,"SELECT count(*) FROM pg_constraint WHERE conname='ck_space_write_reply'")).isEqualTo(1);
            assertThat(count(connection,"SELECT count(*) FROM space_seat_number")).isEqualTo(1);
            assertThat(count(connection,"SELECT count(*) FROM seat WHERE global_seat_no IS NOT NULL")).isEqualTo(1);
        }
    }
    private int count(Connection connection,String sql) throws Exception {
        try(var statement=connection.createStatement();var result=statement.executeQuery(sql)) {
            result.next(); return result.getInt(1);
        }
    }
}
