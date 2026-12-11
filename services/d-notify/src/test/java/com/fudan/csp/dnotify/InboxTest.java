package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "notify.scheduling.enabled=false")
@Testcontainers
class InboxTest {
    static final NotifyIdentityFixture ID = new NotifyIdentityFixture();
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) { ID.properties(r); }
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    static final String API = "/api/d/notify/v1";
    @BeforeEach void prepare() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        ID.admin.set(true); ID.serviceEnabled.set(true); ID.identityStatus.set(200);
    }
    @Test void req_d_013_inboxOnlyOwnVisibleMessagesEvenForAdministrator() {
        String own = create("inbox-admin", List.of(90, 12), false);
        create("inbox-other", List.of(13), false);
        create("inbox-future", List.of(90), true);
        var response = call(HttpMethod.GET, "/inbox", 90, null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("total")).isEqualTo(1);
        assertThat(response.getBody().get("unreadCount")).isEqualTo(1);
        List<Map> items = (List<Map>) response.getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("messageId")).isEqualTo(own);
        assertThat(items.get(0)).doesNotContainKeys("recipients", "variables", "bizKey", "sourceService");
        assertThat(items.get(0).get("subject")).isEqualTo("提醒");
    }
    @Test void req_d_013_readIsConcurrentIdempotentAndIndependentForEachRecipient() throws Exception {
        String id = create("inbox-read", List.of(21, 22), false);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> call(HttpMethod.PUT, "/inbox/" + id + "/read", 21, null));
            var second = pool.submit(() -> call(HttpMethod.PUT, "/inbox/" + id + "/read", 21, null));
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(a.getStatusCode().value()).isEqualTo(200);
            assertThat(b.getBody()).isEqualTo(a.getBody());
            assertThat(a.getBody().get("readAt")).isNotNull();
            assertThat(call(HttpMethod.PUT, "/inbox/" + id + "/read", 21, null).getBody()).isEqualTo(a.getBody());
            assertThat(call(HttpMethod.GET, "/inbox?unreadOnly=true", 21, null).getBody().get("total")).isEqualTo(0);
            assertThat(call(HttpMethod.GET, "/inbox", 22, null).getBody().get("unreadCount")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notify_message_read WHERE message_id=?",
                    Integer.class, id)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }
    @Test void req_d_013_ownershipAndCurrentIdentityFailClosedForRead() {
        String id = create("inbox-boundary", List.of(31), false);
        assertThat(call(HttpMethod.PUT, "/inbox/" + id + "/read", 90, null).getStatusCode().value()).isEqualTo(404);
        assertThat(call(HttpMethod.GET, "/inbox", 71, "m1-seat").getStatusCode().value()).isEqualTo(403);
        assertThat(call(HttpMethod.GET, "/inbox?size=0", 31, null).getStatusCode().value()).isEqualTo(400);
        ID.identityStatus.set(403);
        assertThat(call(HttpMethod.PUT, "/inbox/" + id + "/read", 31, null).getStatusCode().value()).isEqualTo(403);
        ID.identityStatus.set(503);
        assertThat(call(HttpMethod.GET, "/inbox", 31, null).getStatusCode().value()).isEqualTo(503);
    }
    @Test void req_d_013_businessTargetUsesTrustedSourceAndKnownKeyWithoutParsingBody() {
        String id=create("m1:reservation:901:remind-before",List.of(41),false);
        jdbc.update("UPDATE notify_message SET template_code='SEAT_REMIND_BEFORE_DEADLINE' WHERE message_id=?",id);
        var items=(List<Map>)call(HttpMethod.GET,"/inbox",41,null).getBody().get("items");
        assertThat(items.get(0).get("businessTarget")).isEqualTo(Map.of("kind","reservation","id",901));
        jdbc.update("UPDATE notify_message SET source_service='m3-ticket' WHERE message_id=?",id);
        items=(List<Map>)call(HttpMethod.GET,"/inbox",41,null).getBody().get("items");
        assertThat(items.get(0).get("businessTarget")).isNull();
        jdbc.update("UPDATE notify_message SET source_service='m1-seat',biz_key='m1:reservation:0:remind-before' WHERE message_id=?",id);
        items=(List<Map>)call(HttpMethod.GET,"/inbox",41,null).getBody().get("items");
        assertThat(items.get(0).get("businessTarget")).isNull();
    }
    @Test void req_d_013_roomAndTicketTargetsRejectWrongSourceUnknownKeyAndOverflow() {
        String room=create("m2-room:record:17:user:42",List.of(42),false);
        jdbc.update("UPDATE notify_message SET source_service='m2-room',template_code='M2_WORKFLOW_EVENT',variables=CAST(? AS jsonb) WHERE message_id=?",
                "{\"bookingId\":\"19\",\"url\":\"https://example.invalid\"}",room);
        assertThat(target(42)).isEqualTo(Map.of("kind","room-booking","id",19));
        jdbc.update("UPDATE notify_message SET variables='{\"bookingId\":\"9223372036854775808\"}'::jsonb WHERE message_id=?",room);
        assertThat(target(42)).isNull();
        jdbc.update("UPDATE notify_message SET variables='{\"bookingId\":\"19\"}'::jsonb,source_service='m3-ticket' WHERE message_id=?",room);
        assertThat(target(42)).isNull();
        String ticket=create("M3_NOTIFY:21:acceptance-result:5",List.of(43),false);
        jdbc.update("UPDATE notify_message SET source_service='m3-ticket',template_code='TICKET_ACCEPTANCE_RESULT' WHERE message_id=?",ticket);
        assertThat(target(43)).isEqualTo(Map.of("kind","ticket","id",21));
        jdbc.update("UPDATE notify_message SET biz_key='M3_NOTIFY:21:unknown-action' WHERE message_id=?",ticket);
        assertThat(target(43)).isNull();
        jdbc.update("UPDATE notify_message SET biz_key='M3_NOTIFY:21:accepted',source_service='m1-seat' WHERE message_id=?",ticket);
        assertThat(target(43)).isNull();
    }
    @Test void req_d_016_businessQueryMatchesAllKnownEventsBeforePagingAndRejectsOtherSources() {
        String old = associated("M3_NOTIFY:51:dispatched", "m3-ticket", "TICKET_DISPATCHED", 61);
        String latest = associated("M3_NOTIFY:51:acceptance-result:999", "m3-ticket", "TICKET_ACCEPTANCE_RESULT", 62);
        associated("M3_NOTIFY:51:assigned:998", "m1-seat", "TICKET_ASSIGNED", 63);
        associated("M3_NOTIFY:51:assigned:997", "m3-ticket", "TICKET_ACCEPTED", 64);
        associated("M3_NOTIFY:510:assigned:1", "m3-ticket", "TICKET_ASSIGNED", 65);
        String path="/messages?businessKind=ticket&businessId=51&size=1";
        var first=call(HttpMethod.GET,path,90,null);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().get("total")).isEqualTo(2);
        assertThat(((List<Map>)first.getBody().get("items")).get(0).get("messageId")).isEqualTo(latest);
        var second=call(HttpMethod.GET,path+"&page=1",90,null);
        assertThat(((List<Map>)second.getBody().get("items")).get(0).get("messageId")).isEqualTo(old);
        assertThat(call(HttpMethod.GET,"/messages?businessKind=ticket",90,null).getStatusCode().value()).isEqualTo(400);
        assertThat(call(HttpMethod.GET,path,71,"m1-seat").getStatusCode().value()).isEqualTo(403);
        ID.admin.set(false);
        assertThat(call(HttpMethod.GET,path,90,null).getStatusCode().value()).isEqualTo(403);
    }
    @Test void req_d_013_maintenanceAndViolationNotificationsOpenOnlyTheirOwnReservation() {
        associated("m1:reservation:912:maintenance-cancelled","m1-seat","SEAT_MAINTENANCE_CANCELLED",45);
        associated("m1:reservation:913:violated","m1-seat","SEAT_VIOLATED",46);
        associated("m1:reservation:914:violated","m1-seat","SEAT_MAINTENANCE_CANCELLED",47);
        assertThat(target(45)).isEqualTo(Map.of("kind","reservation","id",912));
        assertThat(target(46)).isEqualTo(Map.of("kind","reservation","id",913));
        assertThat(target(47)).isNull();
    }
    private String associated(String key, String service, String template, int user) {
        String id=create(key,List.of(user),false);
        jdbc.update("UPDATE notify_message SET source_service=?,template_code=? WHERE message_id=?",service,template,id);
        return id;
    }
    private Object target(long user) {
        var items=(List<Map>)call(HttpMethod.GET,"/inbox",user,null).getBody().get("items");
        assertThat(items).hasSize(1);
        return items.get(0).get("businessTarget");
    }
    private String create(String key, List<Integer> recipients, boolean scheduled) {
        jdbc.update("INSERT INTO notify_template(code,name,subject,body,variables) "
                + "VALUES ('INBOX_TEST','测试','提醒','通知正文','[]') ON CONFLICT (code) DO NOTHING");
        var body = new java.util.HashMap<String, Object>(Map.of("bizKey", key, "templateCode", "INBOX_TEST",
                "channel", "LOG", "recipients", recipients.stream()
                    .map(id -> Map.of("userId", id, "email", "recipient" + id + "@example.invalid")).toList(),
                "variables", Map.of()));
        if (scheduled) body.put("scheduledAt", "2099-01-01T00:00:00Z");
        var headers = headers(71, "m1-seat"); headers.set("Idempotency-Key", key);
        var result = http.exchange(API + "/messages", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
        assertThat(result.getStatusCode().value()).isEqualTo(202);
        return (String) result.getBody().get("messageId");
    }
    private HttpHeaders headers(long user, String service) {
        var h = new HttpHeaders(); h.setBearerAuth(ID.token(user, service));
        if (service != null) h.set("X-Caller-Service", service);
        return h;
    }
    private ResponseEntity<Map> call(HttpMethod method, String path, long user, String service) {
        return http.exchange(API + path, method, new HttpEntity<>(headers(user, service)), Map.class);
    }
}
