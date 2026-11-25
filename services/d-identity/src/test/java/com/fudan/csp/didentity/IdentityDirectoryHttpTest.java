package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.flywaydb.core.Flyway;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
class IdentityDirectoryHttpTest {
    private static final String BASE="/api/d/identity/v1/admin/";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void resetOwnedDisposableDatabase() {
        // HTTP requests must own real transactions; an outer test transaction hides rollback boundaries.
        Flyway fixture=Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId","0"))
                .cleanDisabled(false).load();
        fixture.clean();
        fixture.migrate();
    }


    @ParameterizedTest
    @ValueSource(strings={"departments","roles","permissions"})
    void req_d_006_directoryWritesReplayAndKeepMinimalHistory(String kind) throws Exception {
        String token=admin();
        String body=body("CUSTOM_DIRECTORY","目录");
        String first=create(kind,token,"create-directory",body).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id=json.readTree(first).path("id").asLong();
        assertThat(id).isPositive();
        assertThat(json.readTree(first).path("builtIn").asBoolean()).isFalse();
        assertThat(create(kind,token,"create-directory",body).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).isEqualTo(first);
        create(kind,token,"create-directory",body("DIFFERENT_CODE","其他")).andExpect(status().isConflict());
        create(kind,token,"duplicate-code",body).andExpect(status().isConflict());
        mvc.perform(put(BASE+kind+"/"+id).header("Authorization",token).header("Idempotency-Key","rename")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"新目录\",\"description\":\"说明\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("新目录"))
                .andExpect(jsonPath("$.code").value("CUSTOM_DIRECTORY"));
        mvc.perform(get(BASE+kind).header("Authorization",token).param("size","100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.id == "+id+")].name").value("新目录"));
        for(int n=0;n<2;n++) remove(kind,id,token,"delete-directory").andExpect(status().isNoContent());
        String table=table(kind);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM "+table+" WHERE id=?",Boolean.class,id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change WHERE resource_kind=? AND resource_id=?",
                Long.class,kind,id)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT after_value->>'name' FROM identity_change "
                +"WHERE resource_kind=? AND resource_id=? AND action='UPDATE'",String.class,kind,id)).isEqualTo("新目录");
        create(kind,token,"reuse-deleted-code",body).andExpect(status().isConflict());
    }

    @Test
    void req_d_001_builtinRolesPermissionsAndReferencedDepartmentsCannotBeDeleted() throws Exception {
        String token=admin();
        for(String[] target:new String[][]{{"roles","SYSTEM_ADMIN"},{"permissions","IDENTITY_MANAGE"},{"departments","CS"}}) {
            long id=jdbc.queryForObject("SELECT id FROM "+table(target[0])+" WHERE code=?",Long.class,target[1]);
            remove(target[0],id,token,"protected-"+target[0]).andExpect(status().isConflict());
            assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM "+table(target[0])+" WHERE id=?",Boolean.class,id)).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isZero();
    }

    @Test
    void req_d_006_invalidInputDoesNotConsumeAKeyOrCreateARecord() throws Exception {
        String token=admin();
        for(String invalid:new String[]{"{","{}","{\"code\":\"BAD CODE\",\"name\":\"目录\"}",
                "{\"code\":\"CUSTOM\",\"name\":\" \"}","{\"code\":\"CUSTOM\",\"name\":\"目录\",\"builtIn\":true}"}) {
            create("departments",token,"invalid-reusable",invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        create("departments",token,"invalid-reusable",body("CUSTOM","目录")).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isEqualTo(1);
    }

    @Test
    void req_d_001_currentPermissionControlsReadsAndWritesEvenForAnOldAdminToken() throws Exception {
        String student=login("demo.student","Demo#2026");
        create("roles",student,"student-denied",body("CUSTOM","目录")).andExpect(status().isForbidden());
        mvc.perform(get(BASE+"roles").header("Authorization",student)).andExpect(status().isForbidden());
        String token=admin();
        mvc.perform(get(BASE+"roles").header("Authorization",token)).andExpect(status().isOk());
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                +"(SELECT id FROM rbac_permission WHERE code='IDENTITY_MANAGE')");
        mvc.perform(get(BASE+"roles").header("Authorization",token)).andExpect(status().isForbidden());
        create("roles",token,"old-admin-denied",body("CUSTOM","目录")).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isZero();
    }

    @Test
    void req_d_006_pagingAndUnknownResourcesReturnStableContractErrors() throws Exception {
        String token=admin();
        mvc.perform(get(BASE+"departments").header("Authorization",token).param("page","-1")).andExpect(status().isBadRequest());
        mvc.perform(get(BASE+"departments").header("Authorization",token).param("size","101")).andExpect(status().isBadRequest());
        mvc.perform(get(BASE+"departments").header("Authorization",token).param("size","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.total").value(2));
        remove("roles",Long.MAX_VALUE,token,"missing").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void req_d_001_deletingCustomRoleRevokesItsBindingsWithoutPhysicalDeletion() throws Exception {
        String token=admin();
        long role=json.readTree(create("roles",token,"custom-role",body("CUSTOM","目录")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("id").asLong();
        jdbc.update("INSERT INTO user_role(user_id,role_id) SELECT id,? FROM app_user WHERE username='demo.student'",role);
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT ?,id FROM rbac_permission WHERE code='AUDIT_READ'",role);
        remove("roles",role,token,"delete-custom").andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_role WHERE role_id=? AND deleted_at IS NOT NULL",Long.class,role)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM role_permission WHERE role_id=? AND deleted_at IS NOT NULL",Long.class,role)).isEqualTo(1);
    }

    @Test
    void req_d_001_deletingTheLastCustomAdministratorRoleRollsBackEverything() throws Exception {
        String token=admin();
        long role=json.readTree(create("roles",token,"last-manager",body("CUSTOM_MANAGER","管理员")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("id").asLong();
        long user=jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'",Long.class);
        jdbc.update("UPDATE user_role SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=?",user);
        jdbc.update("INSERT INTO user_role(user_id,role_id) VALUES (?,?)",user,role);
        jdbc.update("INSERT INTO role_permission(role_id,permission_id) SELECT ?,id FROM rbac_permission WHERE code='IDENTITY_MANAGE'",role);
        remove("roles",role,token,"delete-last-manager").andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM rbac_role WHERE id=?",Boolean.class,role)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isEqualTo(1);
        mvc.perform(get(BASE+"roles").header("Authorization",token)).andExpect(status().isOk());
    }

    @Test
    void req_d_001_serviceRoleMetadataUsesRealOwnershipInsteadOfNames() throws Exception {
        String token=admin();
        String payload=json.writeValueAsString(Map.of("username","svc.metadata.test","password","Metadata-Test#2026",
                "service","m2-room","permissions",java.util.List.of("AUDIT_SUBMIT")));
        JsonNode account=json.readTree(mvc.perform(post("/api/d/identity/v1/admin/service-accounts")
                .header("Authorization",token).header("Idempotency-Key","metadata-service")
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        long actual=jdbc.queryForObject("SELECT role_id FROM user_role WHERE user_id=? AND deleted_at IS NULL",
                Long.class,account.path("id").asLong());
        assertThat(account.path("roleId").asLong()).isEqualTo(actual);
        long ordinary=json.readTree(create("roles",token,"metadata-ordinary",body("SVC_ACCOUNT_PRETEND","服务：m2-room"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("id").asLong();
        mvc.perform(get(BASE+"roles").header("Authorization",token).param("size","100")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == "+actual+")].serviceOwned").value(true))
                .andExpect(jsonPath("$.items[?(@.id == "+ordinary+")].serviceOwned").value(false));
    }

    private String table(String kind) { return switch(kind) {
        case "departments" -> "department"; case "roles" -> "rbac_role"; default -> "rbac_permission"; }; }
    private String body(String code,String name) throws Exception { return json.writeValueAsString(Map.of("code",code,"name",name)); }
    private String admin() throws Exception { return login("demo.admin","Admin#2026"); }
    private String login(String user,String password) throws Exception {
        String result=mvc.perform(post("/api/d/identity/v1/auth/login").header("Idempotency-Key","directory-login-"+user)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("username",user,"password",password,"channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer "+json.readTree(result).path("accessToken").asText();
    }
    private ResultActions create(String kind,String token,String key,String body) throws Exception {
        return mvc.perform(post(BASE+kind).header("Authorization",token).header("Idempotency-Key",key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
    private ResultActions remove(String kind,long id,String token,String key) throws Exception {
        return mvc.perform(delete(BASE+kind+"/"+id).header("Authorization",token).header("Idempotency-Key",key));
    }
}
