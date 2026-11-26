package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class TemplateConcurrentWriteTest extends NotifyHttpTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @Test void req_d_014_sameKeyConcurrentCreateCommitsOneReceiptAndExactResponse() throws Exception {
        String code = TemplateIdempotencyTest.code();
        var workers = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            var call = (java.util.concurrent.Callable<org.springframework.http.ResponseEntity<String>>) () -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return write(HttpMethod.POST, code, "same", "initial");
            };
            var a = workers.submit(call); var b = workers.submit(call);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var first = a.get(10, TimeUnit.SECONDS); var second = b.get(10, TimeUnit.SECONDS);
            assertThat(List.of(first.getStatusCode(), second.getStatusCode()))
                    .containsExactly(HttpStatus.CREATED, HttpStatus.CREATED);
            assertThat(first.getBody()).isEqualTo(second.getBody());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_template WHERE code=?", Integer.class, code)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_template_receipt WHERE template_code=?", Integer.class, code)).isEqualTo(1);
        } finally { start.countDown(); workers.shutdownNow(); }
    }

    @Test void req_d_014_updateReadsLatestLockedRowAndPreservesOmittedEnabled() throws Exception {
        String code = TemplateIdempotencyTest.code();
        assertThat(write(HttpMethod.POST, code, "create", "initial").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var workers = Executors.newSingleThreadExecutor();
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            // Real concurrent transaction: the administrator disables while a second update is pending.
            try (var update = connection.prepareStatement("UPDATE notify_template SET enabled=false WHERE code=?")) {
                update.setString(1, code); assertThat(update.executeUpdate()).isEqualTo(1);
            }
            var pending = workers.submit(() -> write(HttpMethod.PUT, code, "other-intent", "second"));
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            boolean waiting = false;
            while (System.nanoTime() < deadline) {
                waiting = jdbc.queryForObject("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname=current_database() AND wait_event_type='Lock'
                        AND query ILIKE '%notify_template%'
                        """, Integer.class) > 0;
                if (waiting) break;
                Thread.sleep(25);
            }
            assertThat(waiting).as("HTTP request must really contend on PostgreSQL template row").isTrue();
            connection.commit();
            var response = pending.get(10, TimeUnit.SECONDS);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).contains("\"enabled\":false");
            assertThat(jdbc.queryForMap("SELECT name,enabled FROM notify_template WHERE code=?", code))
                    .containsEntry("name", "second").containsEntry("enabled", false);
        } finally { workers.shutdownNow(); }
    }

    private org.springframework.http.ResponseEntity<String> write(HttpMethod method, String code, String key, String name) {
        var body = method == HttpMethod.POST ? TemplateIdempotencyTest.createBody(code)
                : TemplateIdempotencyTest.updateBody(name, null);
        var headers = new HttpHeaders(); headers.set("Idempotency-Key", key);
        return http.exchange("/api/d/notify/v1/templates" + (method == HttpMethod.PUT ? "/" + code : ""),
                method, new HttpEntity<>(body, headers), String.class);
    }
}
