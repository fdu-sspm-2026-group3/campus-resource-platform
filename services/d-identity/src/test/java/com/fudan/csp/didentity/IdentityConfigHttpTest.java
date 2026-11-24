package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * G2-08：配置中心读写、版本与变更留痕（REQ-D-005）。
 *
 * <p>M1 在创建预约时动态读取 m1.booking.max-hours 与 m1.checkin.window-minutes，
 * 因此这里的响应结构必须与 BookingConfigClient 的解析严格一致：
 * key / value（整数）/ version（≥1）。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Transactional
class IdentityConfigHttpTest {

    private static final String BASE = "/api/d/identity/v1";
    private static final String KEY = "m1.booking.max-hours";
    // 此编号只用于 Testcontainers 内的配置夹具，与演示环境教室编号无关。
    private static final String ROOM_DURATION_KEY = "m2.room.73001.max-booking-minutes";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private String login(String username, String password, String key) throws Exception {
        String body = mvc.perform(post(BASE + "/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", key)
                        .content(JSON.writeValueAsString(
                                Map.of("username", username, "password", password, "channel", "WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer " + JSON.readTree(body).path("accessToken").asText();
    }

    private String admin() throws Exception {
        return login("demo.admin", "Admin#2026", "cfg-admin");
    }

    private ResultActions read(String key, String authorization) throws Exception {
        return mvc.perform(get(BASE + "/configs/" + key).header("Authorization", authorization));
    }

    private ResultActions update(String key, Object value, String authorization, String idempotencyKey)
            throws Exception {
        return mvc.perform(put(BASE + "/configs/" + key)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", authorization)
                .header("Idempotency-Key", idempotencyKey)
                .content(JSON.writeValueAsString(Map.of("value", value))));
    }

    // ---------------- 读取 ----------------

    @Test
    void req_d_005_configReturnsValueVersionAndQuotedEtag() throws Exception {
        read(KEY, admin())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key", is(KEY)))
                .andExpect(jsonPath("$.value", is(4)))
                .andExpect(jsonPath("$.version", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.updatedAt", notNullValue()))
                .andExpect(jsonPath("$.updatedBy", nullValue()))
                // 契约：ETag 是带双引号的十进制 version
                .andExpect(header().string("ETag", matchesPattern("\"[1-9][0-9]*\"")));
    }

    @Test
    void req_d_005_configShapeMatchesWhatM1Consumes() throws Exception {
        // m1-seat 的 BookingConfigClient 要求 value 与 version 都是整数且 version ≥ 1
        String body = read("m1.checkin.window-minutes", admin()).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var node = JSON.readTree(body);
        assertThat(node.path("key").asText()).isEqualTo("m1.checkin.window-minutes");
        assertThat(node.path("value").isIntegralNumber()).as("value 必须是整数").isTrue();
        assertThat(node.path("value").asInt()).isEqualTo(15);
        assertThat(node.path("version").isIntegralNumber()).isTrue();
        assertThat(node.path("version").asLong()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void req_m1_008_banDaysIsSeededReadableAndUpdatable() throws Exception {
        String key="m1.violation.ban-days";
        String student=login("demo.student","Demo#2026","cfg-ban-student");
        read(key,student).andExpect(status().isOk()).andExpect(jsonPath("$.value",is(7)));
        update(key,5,admin(),"cfg-ban-update").andExpect(status().isOk());
        read(key,student).andExpect(status().isOk()).andExpect(jsonPath("$.value",is(5)));
    }

    @Test
    void req_d_005_unknownConfigKeyReturns404() throws Exception {
        read("m1.no.such.key", admin())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("CONFIG_KEY_NOT_FOUND")));
    }

    @Test
    void req_d_005_configRequiresAuthentication() throws Exception {
        mvc.perform(get(BASE + "/configs/" + KEY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is("UNAUTHENTICATED")));
    }

    @Test
    void req_d_005_configListFiltersByPrefix() throws Exception {
        mvc.perform(get(BASE + "/configs").param("prefix", "m1.").header("Authorization", admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(greaterThanOrEqualTo(5))))
                .andExpect(jsonPath("$.items[*].key", everyItem(startsWith("m1."))));
    }

    @Test
    void req_d_005_configListWithoutPrefixReturnsAllVisible() throws Exception {
        mvc.perform(get(BASE + "/configs").header("Authorization", admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].key", hasItems(KEY, "m1.checkin.window-minutes",
                        "m2.approval.timeout-minutes", "m3.dispatch.timeout-minutes")));
    }

    @Test
    void req_d_005_unmatchedPrefixReturnsEmptyListNot404() throws Exception {
        mvc.perform(get(BASE + "/configs").param("prefix", "no.such.")
                        .header("Authorization", admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
    }

    // ---------------- 修改 ----------------

    @Test
    void req_d_005_configUpdateBumpsVersionAndRecordsHistory() throws Exception {
        String auth = admin();
        int before = jdbc.queryForObject(
                "SELECT version FROM system_config WHERE config_key = ?", Integer.class, KEY);

        update(KEY, 3, auth, "cfg-write-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value", is(3)))
                .andExpect(jsonPath("$.version", is(before + 1)));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history "
                        + "WHERE config_key = ? AND version = ? AND old_value::text = '4' "
                        + "AND new_value::text = '3'", Integer.class, KEY, before + 1))
                .as("变更历史必须保留旧值与新值，否则无法回答谁改过什么").isEqualTo(1);
    }

    @Test
    void req_d_005_configChangeTakesEffectWithoutRedeploy() throws Exception {
        String auth = admin();
        // 配置改为 3 后立即读到 3：M1 无需重新部署即可生效（REQ-M1-003 ③）
        update(KEY, 3, auth, "cfg-live").andExpect(status().isOk());
        read(KEY, auth).andExpect(status().isOk()).andExpect(jsonPath("$.value", is(3)));
    }

    @Test
    void req_d_005_configUpdateRequiresSystemConfigWritePermission() throws Exception {
        String student = login("demo.student", "Demo#2026", "cfg-student");
        update(KEY, 3, student, "cfg-forbidden")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_MISSING_PERMISSION")));
        // 权限不足时不得产生任何副作用
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history WHERE config_key = ?",
                Integer.class, KEY)).isZero();
    }

    @Test
    void req_d_005_updateRequiresIdempotencyKey() throws Exception {
        mvc.perform(put(BASE + "/configs/" + KEY).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", admin()).content("{\"value\":3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("INVALID_ARGUMENT")));
    }

    @Test
    void req_d_005_updateOfUnknownKeyReturns404AndDoesNotCreateIt() throws Exception {
        String auth = admin();
        update("m1.not.configured", 1, auth, "cfg-create")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("CONFIG_KEY_NOT_FOUND")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config WHERE config_key = ?",
                Integer.class, "m1.not.configured")).isZero();
    }

    @Test
    void req_d_005_sameKeyAndSameBodyReplaysWithoutBumpingVersionAgain() throws Exception {
        String auth = admin();
        int before = jdbc.queryForObject(
                "SELECT version FROM system_config WHERE config_key = ?", Integer.class, KEY);

        String first = update(KEY, 3, auth, "cfg-replay").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String second = update(KEY, 3, auth, "cfg-replay").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(second).as("同键同体重放必须返回首次结果").isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT version FROM system_config WHERE config_key = ?",
                Integer.class, KEY)).as("重放不得再次递增版本").isEqualTo(before + 1);
    }

    @Test
    void req_d_005_sameKeyWithDifferentValueReturns409() throws Exception {
        String auth = admin();
        update(KEY, 3, auth, "cfg-conflict").andExpect(status().isOk());
        update(KEY, 2, auth, "cfg-conflict")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY")));
    }

    @ParameterizedTest
    @ValueSource(longs = {60, 90, 120, 2147483647L})
    void req_d_005_roomDurationAcceptsIntegerRangeAndReplays(long minutes) throws Exception {
        seedRoomDuration();
        String auth = admin();
        String first = update(ROOM_DURATION_KEY, minutes, auth, "room-duration-valid")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var response = JSON.readTree(first);
        assertThat(response.path("value").isIntegralNumber()).isTrue();
        assertThat(response.path("value").asLong()).isEqualTo(minutes);
        assertThat(response.path("version").asLong()).isEqualTo(8);

        String replay = update(ROOM_DURATION_KEY, minutes, auth, "room-duration-valid")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        read(ROOM_DURATION_KEY, auth)
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"8\""));
        assertThat(jdbc.queryForObject("SELECT config_value::text FROM system_config WHERE config_key = ?",
                String.class, ROOM_DURATION_KEY)).isEqualTo(Long.toString(minutes));
        assertThat(jdbc.queryForObject("SELECT version FROM system_config WHERE config_key = ?",
                Long.class, ROOM_DURATION_KEY)).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history WHERE config_key = ?",
                Integer.class, ROOM_DURATION_KEY)).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT old_value::text AS old_value, new_value::text AS new_value, version "
                        + "FROM system_config_history WHERE config_key = ?", ROOM_DURATION_KEY))
                .containsEntry("old_value", "120")
                .containsEntry("new_value", Long.toString(minutes))
                .containsEntry("version", 8L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE idempotency_key = ?",
                Integer.class, "room-duration-valid")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"59", "-1", "2147483648", "9223372036854775808", "60.5",
            "\"60\"", "null", "true", "{}", "[]"})
    void req_d_005_roomDurationRejectsInvalidValueWithoutChangingState(String valueJson) throws Exception {
        seedRoomDuration();
        String auth = admin();
        Map<String, Object> before = jdbc.queryForMap(
                "SELECT * FROM system_config WHERE config_key = ?", ROOM_DURATION_KEY);

        var result = mvc.perform(put(BASE + "/configs/" + ROOM_DURATION_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", auth)
                        .header("Idempotency-Key", "room-duration-invalid")
                        .content("{\"value\":" + valueJson + "}"))
                .andReturn().getResponse();
        var error = JSON.readTree(result.getContentAsString());
        // 同时保留响应与数据库的失败证据，防止状态码断言提前终止而漏查副作用。
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(result.getStatus()).as("非法配置应返回 400，value=%s", valueJson).isEqualTo(400);
        softly.assertThat(error.path("code").asText()).isEqualTo("INVALID_ARGUMENT");
        softly.assertThat(error.path("traceId").asText()).isNotBlank();
        softly.assertThat(error.path("message").asText()).isNotBlank();
        softly.assertThat(error.path("details").isObject()).isTrue();
        softly.assertThat(jdbc.queryForMap("SELECT * FROM system_config WHERE config_key = ?", ROOM_DURATION_KEY))
                .as("拒绝写入后值、版本、修改人及时间均保持原值").isEqualTo(before);
        softly.assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history WHERE config_key = ?",
                Integer.class, ROOM_DURATION_KEY)).as("拒绝写入不新增历史").isZero();
        softly.assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE idempotency_key = ?",
                Integer.class, "room-duration-invalid")).as("拒绝写入不保存成功回执").isZero();
        String readBody = read(ROOM_DURATION_KEY, auth).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var current = JSON.readTree(readBody);
        softly.assertThat(current.path("value").asLong()).isEqualTo(120);
        softly.assertThat(current.path("version").asLong()).isEqualTo(7);
        softly.assertAll();
    }

    @Test
    void req_d_005_roomDurationMissingKeyReturns404WithoutCreatingConfig() throws Exception {
        String auth = admin();
        read(ROOM_DURATION_KEY, auth).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("CONFIG_KEY_NOT_FOUND")));
        update(ROOM_DURATION_KEY, 60, auth, "room-duration-missing")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("CONFIG_KEY_NOT_FOUND")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config WHERE config_key = ?",
                Integer.class, ROOM_DURATION_KEY)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history WHERE config_key = ?",
                Integer.class, ROOM_DURATION_KEY)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE idempotency_key = ?",
                Integer.class, "room-duration-missing")).isZero();
    }

    private void seedRoomDuration() {
        jdbc.update("INSERT INTO system_config(config_key, config_value, version) VALUES (?, '120'::jsonb, 7)",
                ROOM_DURATION_KEY);
    }
}
