package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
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

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Testcontainers
@Transactional
class RoomDurationConfigHttpTest {

    private static final String BASE = "/api/d/identity/v1";
    // Isolated database fixture, not a real classroom ID or production seed.
    private static final String KEY = "m2.room.7.max-booking-minutes";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void req_d_005_prepareIsolatedRoomConfig() {
        jdbc.update("INSERT INTO system_config(config_key,config_value) VALUES (?,'60'::jsonb)", KEY);
        jdbc.update("INSERT INTO system_config(config_key,config_value) VALUES ('deploy.window','\"20:00-22:00\"'::jsonb) "
                + "ON CONFLICT (config_key) DO NOTHING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"59", "-1", "0", "60.5", "60.0", "2147483648", "9223372036854775808",
            "\"120\"", "true", "null", "[]", "{}"})
    void req_d_005_invalidDurationDoesNotChangeValueVersionHistoryOrReceipt(String value) throws Exception {
        String auth = login("demo.admin", "Admin#2026");
        long receipts = count("SELECT count(*) FROM login_receipt");
        update(KEY, value, auth, "duration-invalid").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        assertThat(jdbc.queryForMap("SELECT config_value::text AS value,version,updated_by "
                + "FROM system_config WHERE config_key=?", KEY))
                .containsEntry("value", "60").containsEntry("version", 1L).containsEntry("updated_by", null);
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isZero();
        assertThat(count("SELECT count(*) FROM login_receipt")).isEqualTo(receipts);
        // A rejected request must not reserve the key or block its valid correction.
        update(KEY, "120", auth, "duration-invalid").andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(120)).andExpect(jsonPath("$.version").value(2));
    }

    @ParameterizedTest
    @ValueSource(ints = {60, 120, 2147483647})
    void req_d_005_inclusiveRangeIsSavedAndReadableWithVersionAndHistory(int value) throws Exception {
        String auth = login("demo.admin", "Admin#2026");
        update(KEY, Integer.toString(value), auth, "duration-boundary")
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value(value))
                .andExpect(jsonPath("$.version").value(2));
        mvc.perform(get(BASE + "/configs/" + KEY).header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value(value))
                .andExpect(jsonPath("$.version").value(2));
        assertThat(jdbc.queryForObject("SELECT new_value::text FROM system_config_history "
                + "WHERE config_key=? AND version=2", String.class, KEY)).isEqualTo(Integer.toString(value));
    }

    @Test
    void req_d_005_repeatedValidUpdateReturnsFirstResultWithoutExtraSideEffects() throws Exception {
        String auth = login("demo.admin", "Admin#2026");
        String first = update(KEY, "120", auth, "duration-replay").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String replay = update(KEY, "120", auth, "duration-replay").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isEqualTo(1);
        update(KEY, "180", auth, "duration-replay").andExpect(status().isConflict());
    }

    @Test
    void req_d_005_nonexistentRoomConfigStays404AndIsNotCreated() throws Exception {
        String missing = "m2.room.888.max-booking-minutes";
        update(missing, "120", login("demo.admin", "Admin#2026"), "duration-missing")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CONFIG_KEY_NOT_FOUND"));
        assertThat(count("SELECT count(*) FROM system_config WHERE config_key=?", missing)).isZero();
    }

    @Test
    void req_d_005_otherConfigurationTypesKeepTheirContract() throws Exception {
        String auth = login("demo.admin", "Admin#2026");
        update("deploy.window", "\"19:00-21:00\"", auth, "duration-unrelated")
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value("19:00-21:00"));
    }

    @Test
    void req_d_005_studentCannotChangeRoomConfiguration() throws Exception {
        update(KEY, "120", login("demo.student", "Demo#2026"), "duration-forbidden")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_MISSING_PERMISSION"));
        assertThat(count("SELECT count(*) FROM system_config_history WHERE config_key=?", KEY)).isZero();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String login(String name, String password) throws Exception {
        String response = mvc.perform(post(BASE + "/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "duration-login-"+name)
                        .content(json.writeValueAsString(Map.of("username",name,"password",password,"channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer " + json.readTree(response).path("accessToken").asText();
    }

    private ResultActions update(String key, String rawValue, String auth, String idempotencyKey) throws Exception {
        return mvc.perform(put(BASE + "/configs/" + key).header("Authorization",auth)
                .header("Idempotency-Key",idempotencyKey).contentType(MediaType.APPLICATION_JSON)
                .content("{\"value\":" + rawValue + "}"));
    }
}
