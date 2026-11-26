package com.fudan.csp.dnotify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.assertThat;

/** The existing runtime checker reads bodies from this real service, never a JSON response stub. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class RuntimeSchemaAcceptanceTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    static final String API = "/api/d/notify/v1";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @LocalServerPort int port;
    private Path repo, folder, contract, admin, student, stranger, service, invalid;
    private String message, scheduled, preferenceKey;
    @AfterAll static void closeIdentity() { ID.server.stop(0); }

    @BeforeEach void prepare() throws Exception {
        repo = Path.of(System.getProperty("user.dir")).toRealPath();
        while (!Files.isRegularFile(repo.resolve("Makefile"))) repo = Objects.requireNonNull(repo.getParent());
        try (var files = Files.newDirectoryStream(repo.resolve("contracts"), "d-notify*")) {
            var iterator = files.iterator(); contract = iterator.next().toRealPath();
            assertThat(iterator.hasNext()).isFalse();
        }
        folder = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "csp-notify-schema-").toRealPath();
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        admin = headers("admin", 90, null);
        student = headers("student", 12, null);
        stranger = headers("stranger", 13, null);
        service = headers("service", 71, "m1-seat");
        invalid = file("invalid.json", Map.of("Authorization", "Bearer invalid-token"));
        ID.identityStatus.set(200); ID.admin.set(true); ID.serviceEnabled.set(true); ID.malformedIdentity.set(false);
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        createTemplate("SCHEMA_RUNTIME");
        message = create("runtime-visible-" + UUID.randomUUID(), false);
        scheduled = create("runtime-scheduled-" + UUID.randomUUID(), true);
        preferenceKey = "runtime-preference-" + UUID.randomUUID();
    }

    @Test void req_x_013_notifyRuntimeValidatesSuccessLegacyAndCurrentErrorsAgainstActualContract() throws Exception {
        String createKey = "schema-create-" + UUID.randomUUID();
        Path createHeaders = intent(service, createKey);
        Path preferences = intent(student, preferenceKey);
        var success = new ArrayList<Map<String, Object>>();
        success.add(write("create-log", "POST", "/messages", createHeaders, body(createKey, false), 202));
        success.add(write("replay-log", "POST", "/messages", createHeaders, body(createKey, false), 200));
        success.add(read("message", "/messages/{messageId}", student, Map.of("messageId", message), Map.of(), 200));
        success.add(read("list", "/messages", student, Map.of(), Map.of("size", 100), 200));
        success.add(read("inbox", "/inbox", student, Map.of(), Map.of(), 200));
        success.add(path(write("read", "PUT", "/inbox/{messageId}/read", intent(student, "schema-read"), null, 200),
                "messageId", message));
        success.add(path(write("read-replay", "PUT", "/inbox/{messageId}/read", intent(student, "schema-read"), null, 200),
                "messageId", message));
        success.add(read("preferences", "/preferences", student, Map.of(), Map.of(), 200));
        success.add(write("save-preferences", "PUT", "/preferences", preferences, Map.of("channels", List.of("LOG")), 200));
        success.add(write("replay-preferences", "PUT", "/preferences", preferences, Map.of("channels", List.of("LOG")), 200));
        success.add(read("attempts", "/messages/{messageId}/attempts", student, Map.of("messageId", message), Map.of(), 200));
        success.add(read("channels", "/channels", student, Map.of(), Map.of(), 200));
        success.add(read("templates", "/templates", admin, Map.of(), Map.of(), 200));
        success.add(read("template", "/templates/{templateCode}", admin, Map.of("templateCode", "SCHEMA_RUNTIME"), Map.of(), 200));
        success.add(path(write("cancel-scheduled", "DELETE", "/messages/{messageId}",
                intent(service, "schema-cancel"), null, 200), "messageId", scheduled));
        run("success", success, success.size(), 0);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message_read WHERE message_id=? AND user_id=12",
                Integer.class, message)).isEqualTo(1);

        var errors = new ArrayList<Map<String, Object>>();
        errors.add(read("legacy-401", "/messages", invalid, Map.of(), Map.of(), 401));
        errors.add(read("current-401", "/inbox", invalid, Map.of(), Map.of(), 401));
        errors.add(read("legacy-400", "/messages", student, Map.of(), Map.of("size", 0), 400));
        errors.add(read("current-400", "/inbox", student, Map.of(), Map.of("size", 0), 400));
        errors.add(read("legacy-404", "/messages/{messageId}", student, Map.of("messageId", "schema-missing"), Map.of(), 404));
        errors.add(path(write("current-404", "PUT", "/inbox/{messageId}/read",
                intent(student, "schema-missing-read"), null, 404), "messageId", "schema-missing"));
        errors.add(read("legacy-owner-403", "/messages/{messageId}", stranger, Map.of("messageId", message), Map.of(), 403));
        errors.add(read("current-service-403", "/inbox", service, Map.of(), Map.of(), 403));
        errors.add(write("current-409", "PUT", "/preferences", preferences, Map.of("channels", List.of("EMAIL")), 409));
        errors.add(path(write("legacy-admin-403", "PUT", "/templates/{templateCode}", intent(student, "schema-admin"),
                Map.of("name", "schema", "subject", "schema", "body", "schema", "variables", List.of()), 403),
                "templateCode", "SCHEMA_RUNTIME"));
        run("errors", errors, 0, errors.size());

        long messages = count("notify_message"), receipts = count("notify_preference_receipt"), reads = count("notify_message_read");
        ID.identityStatus.set(503);
        var outage = new ArrayList<Map<String, Object>>();
        outage.add(read("legacy-outage", "/messages", student, Map.of(), Map.of(), 503));
        outage.add(read("current-outage", "/inbox", student, Map.of(), Map.of(), 503));
        outage.add(read("preference-outage", "/preferences", student, Map.of(), Map.of(), 503));
        outage.add(read("attempts-outage", "/messages/{messageId}/attempts", student, Map.of("messageId", message), Map.of(), 503));
        String rejected = "schema-outage-" + UUID.randomUUID();
        outage.add(write("legacy-write-outage", "POST", "/messages", intent(service, rejected), body(rejected, false), 503));
        outage.add(write("current-write-outage", "PUT", "/preferences", intent(student, "schema-outage-preference"),
                Map.of("channels", List.of("LOG")), 503));
        outage.add(path(write("read-outage", "PUT", "/inbox/{messageId}/read",
                intent(student, "schema-outage-read"), null, 503), "messageId", message));
        run("outage", outage, 0, outage.size());
        assertThat(count("notify_message")).isEqualTo(messages);
        assertThat(count("notify_preference_receipt")).isEqualTo(receipts);
        assertThat(count("notify_message_read")).isEqualTo(reads);
    }

    private void run(String name, List<Map<String, Object>> cases, int successes, int errors) throws Exception {
        Path plan = file(name + "-plan.json", Map.of("version", 1, "cases", cases));
        Path log = file(name + "-result.log", Map.of());
        var builder = new ProcessBuilder("make", "-f", "Makefile", "-f", "scripts/contracts/schema-tools.mk",
                "contract-schema-runtime", "PYTHON=" + System.getenv().getOrDefault("CSP_SCHEMA_PYTHON", "python3"))
                .directory(repo.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("CONTRACT_SCHEMA_RUNTIME_PLAN", plan.toString());
        var process = builder.start();
        boolean finished = process.waitFor(Duration.ofSeconds(60).toSeconds(), TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        assertThat(finished).as("schema runtime timeout; inspect %s", log).isTrue();
        String output = Files.readString(log);
        assertThat(process.exitValue()).as("schema runtime %s: %s", name, output).isZero();
        String line = output.lines().filter(value -> value.startsWith("{")).reduce((a, b) -> b).orElseThrow();
        JsonNode report = json.readTree(line);
        assertThat(report.path("successBodies").asInt()).isEqualTo(successes);
        assertThat(report.path("errorBodies").asInt()).isEqualTo(errors);
        assertThat(report.path("cases").size()).isEqualTo(cases.size());
        for (var result : report.path("cases")) {
            assertThat(result.path("errors")).isEmpty();
            assertThat(result.path("unsupported")).isEmpty();
            assertThat(result.path("classification").asText()).isIn("success_body", "error_body");
        }
    }
    private Map<String, Object> read(String id, String path, Path headers, Map<String, Object> params,
            Map<String, Object> query, int status) {
        var value = entry(id, "GET", path, headers, status);
        value.put("pathParams", params); value.put("query", query);
        return value;
    }
    private Map<String, Object> write(String id, String method, String path, Path headers, Object body, int status) {
        var value = entry(id, method, path, headers, status);
        value.put("allowWrite", true);
        if (body != null) value.put("body", body);
        return value;
    }
    private Map<String, Object> entry(String id, String method, String path, Path headers, int status) {
        var value = new LinkedHashMap<String, Object>();
        value.put("id", id); value.put("method", method); value.put("path", path);
        value.put("headersFile", headers.toString()); value.put("expectStatus", List.of(status));
        value.put("contract", contract.toString()); value.put("baseUrl", "http://127.0.0.1:" + port + API);
        return value;
    }
    private Map<String, Object> path(Map<String, Object> value, String key, String id) {
        value.put("pathParams", Map.of(key, id)); return value;
    }
    private Path headers(String name, long user, String caller) throws Exception {
        var headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer " + ID.token(user, caller));
        headers.put("X-Request-Id", UUID.randomUUID().toString());
        if (caller != null) headers.put("X-Caller-Service", caller);
        return file(name + ".json", headers);
    }
    private Path intent(Path source, String key) throws Exception {
        var headers = json.readValue(Files.readString(source), Map.class);
        headers.put("Idempotency-Key", key);
        return file("intent-" + UUID.randomUUID() + ".json", headers);
    }
    private Path file(String name, Object value) throws Exception {
        Path path = folder.resolve(name);
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(path, json.writeValueAsString(value));
        return path;
    }
    private String create(String key, boolean future) {
        var result = http.exchange(API + "/messages", HttpMethod.POST,
                new HttpEntity<>(body(key, future), auth(71, "m1-seat", key)), Map.class);
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        return result.getBody().get("messageId").toString();
    }
    private Map<String, Object> body(String key, boolean future) {
        var body = new LinkedHashMap<String, Object>(Map.of("bizKey", key, "templateCode", "SCHEMA_RUNTIME",
                "channel", "LOG", "recipients", List.of(Map.of("userId", 12)), "variables", Map.of()));
        if (future) body.put("scheduledAt", "2099-01-01T00:00:00Z");
        return body;
    }
    private void createTemplate(String code) {
        var response = http.exchange(API + "/templates", HttpMethod.POST,
                new HttpEntity<>(Map.of("code", code, "name", "schema", "subject", "schema",
                        "body", "runtime body", "variables", List.of()), auth(90, null, "schema-template")), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
    }
    private HttpHeaders auth(long user, String caller, String key) {
        var headers = new HttpHeaders(); headers.setBearerAuth(ID.token(user, caller));
        headers.setContentType(MediaType.APPLICATION_JSON); headers.set("Idempotency-Key", key);
        if (caller != null) headers.set("X-Caller-Service", caller);
        return headers;
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }
}
