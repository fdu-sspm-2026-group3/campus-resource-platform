package com.fudan.csp.m3ticket;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real V9 upgrade and empty-schema replay, without reconstructing historical effects. */
@Testcontainers
class WritebackEffectMigrationTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    JdbcTemplate jdbc;
    @BeforeEach void prepare() {
        var old = flyway().target("9").cleanDisabled(false).load();
        old.clean();
        old.migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
    }

    @Test void req_m3_009_v9UpgradeLeavesEveryOldOutboxFieldUntouched() throws Exception {
        long ticket = jdbc.queryForObject("INSERT INTO tickets(ticket_no,status,room_id,category,"
                + "description,contact_phone,reporter_id) VALUES ('T20261126001','REPORTED',7,"
                + "'LIGHTING','migration fixture','synthetic',12) RETURNING id", Long.class);
        for (String status : List.of("SENT", "PENDING", "DEAD")) {
            jdbc.update("INSERT INTO m3_outbox(ticket_id,action,idempotency_key,status,attempts,retry_base,"
                    + "next_retry_at,last_error,payload,created_at,updated_at,sent_at)"
                    + " VALUES (?,'BLOCK_ROOM',?,?,5,2,'2026-11-27T00:00:00Z','old error',"
                    + "'{\"original\":\"preserve\"}'::jsonb,'2026-11-26T00:00:00Z',"
                    + "'2026-11-26T00:01:00Z',CASE WHEN ?='SENT' THEN '2026-11-26T00:01:00Z'::timestamptz END)",
                    ticket, "migration-" + status, status, status);
        }
        List<String> before = oldRows();
        flyway().load().migrate();
        requireColumn();
        assertThat(oldRows()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox WHERE effect_result IS NOT NULL",
                Integer.class)).isZero();
        repeatSql();
        assertThat(oldRows()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isEqualTo(3);
    }

    @Test void req_m3_009_emptyMigrationAndRepeatedSqlDoNotCreateBusinessRows() throws Exception {
        var empty = flyway().cleanDisabled(false).load();
        empty.clean();
        empty.migrate();
        requireColumn();
        repeatSql();
        flyway().load().migrate();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m3_outbox", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tickets", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history"
                + " WHERE version='10' AND success", Integer.class)).isEqualTo(1);
    }

    private void requireColumn() {
        var columns = jdbc.queryForList("SELECT data_type,is_nullable,column_default FROM information_schema.columns"
                + " WHERE table_schema='public' AND table_name='m3_outbox' AND column_name='effect_result'");
        assertThat(columns).as("V10 must add only a nullable JSONB effect without a historical default").hasSize(1);
        assertThat(columns.get(0).get("data_type")).isEqualTo("jsonb");
        assertThat(columns.get(0).get("is_nullable")).isEqualTo("YES");
        assertThat(columns.get(0).get("column_default")).isNull();
    }
    private List<String> oldRows() {
        return jdbc.queryForList("SELECT (to_jsonb(o)-'effect_result')::text FROM m3_outbox o ORDER BY id", String.class);
    }
    private void repeatSql() throws Exception {
        try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
            statement.execute(new ClassPathResource("db/migration/V10__writeback_effect_result.sql")
                    .getContentAsString(StandardCharsets.UTF_8));
        }
    }
    private org.flywaydb.core.api.configuration.FluentConfiguration flyway() {
        return Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    }
}
