package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(LoginReceiptConcurrencyHttpTest.TimeConfiguration.class)
@Testcontainers
class LoginReceiptConcurrencyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper json;
    @Autowired MutableClock clock;

    @Test
    void req_d_002_concurrentSameIntentAcrossIssueTimesReturnsOnlyFirstReceipt() throws Exception {
        String key = "login-concurrent-" + UUID.randomUUID();
        Callable<JsonNode> login = () -> json.readTree(mvc.perform(post("/api/d/identity/v1/auth/login")
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"demo.admin","password":"Admin#2026","channel":"WEB"}
                        """)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        var pool = Executors.newFixedThreadPool(2);
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            // SELECT remains possible, but both old writers must pause after issuing their JWT.
            try (var statement = blocker.createStatement()) {
                statement.execute("LOCK TABLE login_receipt IN SHARE MODE");
            }
            var first = pool.submit(login);
            awaitBlockedRequests(1);
            clock.advanceSeconds(2);
            var second = pool.submit(login);
            // After the fix, the second request waits for the advisory lock before issuing.
            awaitBlockedRequests(2);
            blocker.rollback();
            JsonNode a = first.get(20, TimeUnit.SECONDS);
            JsonNode b = second.get(20, TimeUnit.SECONDS);
            assertThat(a.equals(b)).as("same intent must return identical first JSON without exposing JWT").isTrue();
            assertThat(a.equals(login.call())).as("later replay must retain that same first response").isTrue();
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM login_receipt WHERE scope='auth/login' AND idempotency_key=?",
                    Long.class, key)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).as("requests must terminate").isTrue();
        }
    }

    private void awaitBlockedRequests(int expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < end) {
            Integer count = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname=current_database() AND wait_event_type='Lock'
                    AND (query LIKE 'INSERT INTO login_receipt%'
                         OR query LIKE 'SELECT pg_advisory_xact_lock%')
                    """, Integer.class);
            if (count != null && count >= expected) return;
            Thread.sleep(20);
        }
        throw new AssertionError("expected PostgreSQL to confirm " + expected + " blocked login requests");
    }

    @TestConfiguration
    static class TimeConfiguration {
        @Bean @Primary MutableClock receiptClock() {
            return new MutableClock(new AtomicReference<>(Instant.parse("2026-11-25T00:00:00Z")), ZoneOffset.UTC);
        }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        private final ZoneId zone;
        MutableClock(AtomicReference<Instant> now, ZoneId zone) { this.now = now; this.zone = zone; }
        void advanceSeconds(long seconds) { now.updateAndGet(value -> value.plusSeconds(seconds)); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId value) { return new MutableClock(now, value); }
        @Override public Instant instant() { return now.get(); }
    }
}
