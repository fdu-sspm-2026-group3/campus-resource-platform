package com.fudan.csp.dspace;

import java.sql.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class SeatRetirementMigrationTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Test void req_d_008_v7UpgradeAllowsSeatDeleteReceiptAndPreservesOldReplyWithZeroRepeat() throws Exception {
        Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()).target("7").load().migrate();
        try(var c=DriverManager.getConnection(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());var s=c.createStatement()) {
            String insert="INSERT INTO space_write_receipt(actor_id,operation,idempotency_key,room_id,request_hash,"
                    +"response_status,response_body) VALUES(17,'%s','%s',(SELECT min(id) FROM room),repeat('a',64),204,NULL)";
            s.executeUpdate(insert.formatted("ROOM_DELETE_V2","old-delete"));
            var flyway=Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(flyway.info().current().getVersion().toString()).isEqualTo("8");
            s.executeUpdate(insert.formatted("SEAT_DELETE_V2","seat-delete"));
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            try(var rows=s.executeQuery("SELECT operation,response_status,response_body FROM space_write_receipt ORDER BY id")) {
                assertThat(rows.next()).isTrue(); assertThat(rows.getString(1)).isEqualTo("ROOM_DELETE_V2");
                assertThat(rows.getInt(2)).isEqualTo(204); assertThat(rows.getObject(3)).isNull();
                assertThat(rows.next()).isTrue(); assertThat(rows.getString(1)).isEqualTo("SEAT_DELETE_V2");
                assertThat(rows.getInt(2)).isEqualTo(204); assertThat(rows.getObject(3)).isNull();
                assertThat(rows.next()).isFalse();
            }
        }
    }
}
