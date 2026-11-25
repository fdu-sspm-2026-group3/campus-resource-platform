package com.fudan.csp.dspace;

import java.sql.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class RoomTypeMigrationTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Test void req_d_007_v5UpgradeStoresGeneralAndRepeatMigrationPreservesMaintainedType() throws Exception {
        Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()).target("5").load().migrate();
        var flyway=Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()).load();
        flyway.migrate();
        try(var c=DriverManager.getConnection(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
                var s=c.createStatement()) {
            try(var r=s.executeQuery("SELECT count(*) FROM room WHERE room_type='GENERAL'")) {
                r.next(); assertThat(r.getInt(1)).isEqualTo(3);
            }
            s.executeUpdate("UPDATE room SET room_type='LAB' WHERE id=(SELECT min(id) FROM room)");
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            try(var r=s.executeQuery("SELECT room_type FROM room ORDER BY id LIMIT 1")) {
                r.next(); assertThat(r.getString(1)).isEqualTo("LAB");
            }
            assertThatThrownInvalid(s,"UPDATE room SET room_type='lowercase'");
        }
    }
    private void assertThatThrownInvalid(Statement s,String sql) {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.executeUpdate(sql)).isInstanceOf(SQLException.class);
    }
}
