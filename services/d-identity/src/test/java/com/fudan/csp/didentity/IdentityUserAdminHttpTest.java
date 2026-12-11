package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
class IdentityUserAdminHttpTest {
    private static final String ROOT="/api/d/identity/v1";
    private static final String PASSWORD="User-Test#2026";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;

    @BeforeEach
    void resetOwnedContainer() {
        Flyway fixture=Flyway.configure().dataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())
                .locations("classpath:db/migration").placeholders(Map.of("m2DemoRoomId","0")).cleanDisabled(false).load();
        fixture.clean(); fixture.migrate();
    }

    @Test
    void req_d_006_createUserWithRolesReplaysWithoutExposingCredentials() throws Exception {
        String admin=admin();
        Map<String,Object> body=user("admin.test.user",List.of(role("STUDENT")));
        String first=create(admin,"create-user",body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        JsonNode account=json.readTree(first);
        assertThat(account.path("departmentId").isNull()).isTrue();
        assertThat(account.path("roles").get(0).asText()).isEqualTo("STUDENT");
        assertThat(first).doesNotContain(PASSWORD,"password","passwordHash");
        assertThat(create(admin,"create-user",body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).isEqualTo(first);
        String hash=jdbc.queryForObject("SELECT password_hash FROM app_user WHERE id=?",String.class,account.path("id").asLong());
        assertThat(hash).isNotEqualTo(PASSWORD);
        assertThat(passwords.matches(PASSWORD,hash)).isTrue();
        String token=login("admin.test.user",PASSWORD);
        mvc.perform(get(ROOT+"/me").header("Authorization",token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions").value(org.hamcrest.Matchers.hasItem("SEAT_BOOK")));
        assertSecretsAbsent();
    }
    @Test void req_d_006_user_directory_filters_before_counting_and_paging() throws Exception {
        String admin=admin();
        long first=created(admin,"directory.first",List.of());
        long second=created(admin,"directory.second",List.of());
        long other=created(admin,"directory.third",List.of());
        write("PUT","/admin/users/"+first,admin,"set-first",update("组员%甲",false)).andExpect(status().isOk());
        write("PUT","/admin/users/"+second,admin,"set-second",update("组员%乙",false)).andExpect(status().isOk());
        write("PUT","/admin/users/"+other,admin,"set-other",update("组员乙",false)).andExpect(status().isOk());
        mvc.perform(get(ROOT+"/admin/users").header("Authorization",admin)
                .param("q"," % ").param("unassigned","true").param("enabled","false")
                .param("size","1").param("page","1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items[0].id").value(second));
        mvc.perform(get(ROOT+"/admin/users").header("Authorization",admin)
                .param("q","DIRECTORY.SECOND")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value(second));
        mvc.perform(get(ROOT+"/admin/users").header("Authorization",admin)
                .param("unassigned","true").param("departmentId","1")).andExpect(status().isBadRequest());
    }

    @Test void req_d_006_eligiblePeopleExposeOnlyCurrentNamesAndPurposeScopedAccess() throws Exception {
        String admin=admin();
        long id=created(admin,"eligible.approver",List.of(role("SYSTEM_ADMIN")));
        String path=ROOT+"/people/eligible";
        String response=mvc.perform(get(path).header("Authorization",admin)
                .param("permission","ROOM_BOOKING_APPROVE").param("size","100"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode page=json.readTree(response);
        assertThat(page.path("total").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(response).doesNotContain("password","username","roleIds","permissions","phone","email");
        assertThat(page.path("items")).anySatisfy(row -> assertThat(row.path("id").asLong()).isEqualTo(id));
        String selected=mvc.perform(get(path).header("Authorization",admin)
                .param("permission","ROOM_BOOKING_APPROVE").param("personId",String.valueOf(id)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(selected).path("total").asInt()).isEqualTo(1);
        assertThat(json.readTree(selected).path("items").get(0).path("id").asLong()).isEqualTo(id);
        mvc.perform(get(path).header("Authorization",login("demo.student","Demo#2026"))
                .param("permission","ROOM_BOOKING_APPROVE")).andExpect(status().isForbidden());
        mvc.perform(get(path).header("Authorization",admin).param("permission","IDENTITY_MANAGE"))
                .andExpect(status().isBadRequest());
        write("PUT","/admin/users/"+id,admin,"disable-eligible",update("停用审批人",false)).andExpect(status().isOk());
        String after=mvc.perform(get(path).header("Authorization",admin).param("permission","ROOM_BOOKING_APPROVE")
                .param("q","停用审批人")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(after).path("total").asInt()).isZero();
    }

    @Test
    void req_d_006_updateProfilePasswordAndEnabledStateUsesCurrentData() throws Exception {
        String admin=admin();
        long id=created(admin,"profile.user",List.of(role("STUDENT")));
        String old=login("profile.user",PASSWORD);
        Map<String,Object> body=update("新名称",true);
        body.put("password","Changed-Test#2026");
        body.put("departmentId",jdbc.queryForObject("SELECT id FROM department WHERE code='CS'",Long.class));
        write("PUT","/admin/users/"+id,admin,"profile-update",body).andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("新名称"));
        rawLogin("profile.user",PASSWORD).andExpect(status().isUnauthorized());
        login("profile.user","Changed-Test#2026");
        mvc.perform(get(ROOT+"/me").header("Authorization",old)).andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("新名称"));
        write("PUT","/admin/users/"+id,admin,"disable-user",update("新名称",false)).andExpect(status().isOk());
        mvc.perform(get(ROOT+"/me").header("Authorization",old)).andExpect(status().isForbidden());
        assertSecretsAbsent();
    }

    @Test
    void req_d_006_deleteSoftDeletesBindingsAndOldTokenCannotReadMe() throws Exception {
        String admin=admin();
        long id=created(admin,"deleted.user",List.of(role("STUDENT")));
        String token=login("deleted.user",PASSWORD);
        for(int i=0;i<2;i++) write("DELETE","/admin/users/"+id,admin,"delete-user",null).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM app_user WHERE id=?",Boolean.class,id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_role WHERE user_id=? AND deleted_at IS NULL",Long.class,id)).isZero();
        mvc.perform(get(ROOT+"/me").header("Authorization",token)).andExpect(status().isUnauthorized());
        mvc.perform(get(ROOT+"/admin/users/"+id).header("Authorization",admin)).andExpect(status().isNotFound());
        mvc.perform(get(ROOT+"/admin/users").header("Authorization",admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));
    }

    @Test
    void req_d_006_invalidReferencesTypesAndLongUtf8PasswordsLeaveNoSideEffects() throws Exception {
        String admin=admin();
        for(String kind:List.of("DEPARTMENT","ROLE","DUPLICATE","PASSWORD","UTF8","EXTRA")) {
            Map<String,Object> body=user("invalid.user",List.of());
            if(kind.equals("DEPARTMENT")) body.put("departmentId",Long.MAX_VALUE);
            if(kind.equals("ROLE")) body.put("roleIds",List.of(Long.MAX_VALUE));
            if(kind.equals("DUPLICATE")) body.put("roleIds",List.of(role("STUDENT"),role("STUDENT")));
            if(kind.equals("PASSWORD")) body.put("password","short");
            if(kind.equals("UTF8")) body.put("password","密".repeat(25));
            if(kind.equals("EXTRA")) body.put("service","m2-room");
            create(admin,"reusable-invalid",body).andExpect(status().isBadRequest());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isZero();
        create(admin,"reusable-invalid",user("invalid.user",List.of())).andExpect(status().isCreated());
        create(admin,"duplicate-username",user("invalid.user",List.of())).andExpect(status().isConflict());
    }

    @Test
    void req_d_001_currentManagePermissionControlsUsersBindingsAndHistory() throws Exception {
        String student=login("demo.student","Demo#2026");
        create(student,"denied",user("denied.user",List.of())).andExpect(status().isForbidden());
        for(String path:List.of("/admin/users","/admin/changes","/admin/roles/"+role("STUDENT")+"/permissions")) {
            mvc.perform(get(ROOT+path).header("Authorization",student)).andExpect(status().isForbidden());
        }
        String admin=admin();
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE permission_id="
                +"(SELECT id FROM rbac_permission WHERE code='IDENTITY_MANAGE')");
        create(admin,"revoked",user("revoked.user",List.of())).andExpect(status().isForbidden());
        mvc.perform(get(ROOT+"/admin/users").header("Authorization",admin)).andExpect(status().isForbidden());
    }

    @Test
    void req_d_001_lastManagerCannotBeDisabledDeletedOrLoseItsGrant() throws Exception {
        String admin=admin();
        long id=userId("demo.admin");
        write("PUT","/admin/users/"+id,admin,"last-disable",update("管理员",false)).andExpect(status().isConflict());
        write("DELETE","/admin/users/"+id,admin,"last-delete",null).andExpect(status().isConflict());
        write("PUT","/admin/users/"+id+"/roles",admin,"last-role",Map.of("roleIds",List.of())).andExpect(status().isConflict());
        write("PUT","/admin/roles/"+role("SYSTEM_ADMIN")+"/permissions",admin,"last-permission",Map.of("permissionIds",List.of()))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT enabled AND deleted_at IS NULL FROM app_user WHERE id=?",Boolean.class,id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change",Long.class)).isZero();
        mvc.perform(get(ROOT+"/admin/users").header("Authorization",admin)).andExpect(status().isOk());
    }

    @Test
    void req_d_001_replaceUserRolesPreservesUnchangedBindingsAndRevokesRemovedPaths() throws Exception {
        String admin=admin();
        long student=role("STUDENT"),teacher=role("TEACHER");
        long id=created(admin,"binding.user",List.of(student,teacher));
        String token=login("binding.user",PASSWORD);
        long binding=jdbc.queryForObject("SELECT id FROM user_role WHERE user_id=? AND role_id=? AND deleted_at IS NULL",Long.class,id,student);
        decide(token,id,"ROOM_BOOKING_APPROVE",true);
        for(int i=0;i<2;i++) write("PUT","/admin/users/"+id+"/roles",admin,"replace-roles",Map.of("roleIds",List.of(student)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roles[0]").value("STUDENT"));
        decide(token,id,"ROOM_BOOKING_APPROVE",false);
        decide(token,id,"SEAT_BOOK",true);
        assertThat(jdbc.queryForObject("SELECT id FROM user_role WHERE user_id=? AND role_id=? AND deleted_at IS NULL",Long.class,id,student)).isEqualTo(binding);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM user_role WHERE user_id=? AND role_id=?",Boolean.class,id,teacher)).isTrue();
    }

    @Test
    void req_d_001_replaceRolePermissionsChangesExistingUserTokenWithoutRelogin() throws Exception {
        String admin=admin();
        JsonNode custom=json.readTree(write("POST","/admin/roles",admin,"custom-role",Map.of("code","CUSTOM_AUTH","name","自定义"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        long role=custom.path("id").asLong(),id=created(admin,"custom.user",List.of(role));
        String token=login("custom.user",PASSWORD);
        decide(token,id,"SEAT_BOOK",false);
        long permission=permission("SEAT_BOOK");
        write("PUT","/admin/roles/"+role+"/permissions",admin,"grant",Map.of("permissionIds",List.of(permission))).andExpect(status().isOk());
        decide(token,id,"SEAT_BOOK",true);
        mvc.perform(get(ROOT+"/admin/roles/"+role+"/permissions").header("Authorization",admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.permissionIds[0]").value(permission));
        write("PUT","/admin/roles/"+role+"/permissions",admin,"revoke",Map.of("permissionIds",List.of())).andExpect(status().isOk());
        decide(token,id,"SEAT_BOOK",false);
    }

    @Test
    void req_d_001_serviceAccountsAndTheirRolesCannotBypassTheDedicatedIssuerPolicy() throws Exception {
        String admin=admin();
        JsonNode service=json.readTree(write("POST","/admin/service-accounts",admin,"service",
                Map.of("username","svc.managed.test","password",PASSWORD,"service","m2-room","permissions",List.of("AUDIT_SUBMIT")))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        long id=service.path("id").asLong();
        mvc.perform(get(ROOT+"/admin/users/"+id).header("Authorization",admin)).andExpect(status().isNotFound());
        write("PUT","/admin/users/"+id,admin,"ordinary-update",update("服务",true)).andExpect(status().isNotFound());
        long ownedRole=jdbc.queryForObject("SELECT role_id FROM user_role WHERE user_id=? AND deleted_at IS NULL",Long.class,id);
        write("PUT","/admin/roles/"+ownedRole+"/permissions",admin,"escalate-service",
                Map.of("permissionIds",List.of(permission("IDENTITY_MANAGE")))).andExpect(status().isBadRequest());
        write("PUT","/admin/users/"+userId("demo.student")+"/roles",admin,"reuse-service-role",
                Map.of("roleIds",List.of(ownedRole))).andExpect(status().isBadRequest());
    }

    @Test
    void req_d_006_historyIsFilteredBoundedAndNeverContainsPlainPasswords() throws Exception {
        String admin=admin();
        long id=created(admin,"history.user",List.of());
        write("PUT","/admin/users/"+id,admin,"rename-history",update("更名",true)).andExpect(status().isOk());
        mvc.perform(get(ROOT+"/admin/changes").header("Authorization",admin).param("resourceKind","users")
                .param("resourceId",Long.toString(id)).param("size","1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].action").value("UPDATE"));
        mvc.perform(get(ROOT+"/admin/changes").header("Authorization",admin).param("size","101")).andExpect(status().isBadRequest());
        assertSecretsAbsent();
    }

    @Test
    void req_d_001_concurrentSelfDisableKeepsExactlyOneOrdinaryManager() throws Exception {
        String first=admin();
        long secondId=created(first,"second.manager",List.of(role("SYSTEM_ADMIN")));
        String second=login("second.manager",PASSWORD);
        long firstId=userId("demo.admin");
        var executor=Executors.newFixedThreadPool(2);
        try {
            var a=executor.submit(()->write("PUT","/admin/users/"+firstId,first,"self-disable-a",update("管理员一",false))
                    .andReturn().getResponse().getStatus());
            var b=executor.submit(()->write("PUT","/admin/users/"+secondId,second,"self-disable-b",update("管理员二",false))
                    .andReturn().getResponse().getStatus());
            assertThat(List.of(a.get(),b.get())).containsExactlyInAnyOrder(200,409);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE id IN (?,?) AND enabled AND deleted_at IS NULL",
                    Long.class,firstId,secondId)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }

    @Test
    void req_d_004_serviceIssuanceAndRevocationKeepOperatorHistoryWithoutSecrets() throws Exception {
        String admin=admin();
        JsonNode account=json.readTree(write("POST","/admin/service-accounts",admin,"service-history",
                Map.of("username","svc.history.test","password",PASSWORD,"service","m2-room","permissions",List.of("AUDIT_SUBMIT")))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        long id=account.path("id").asLong();
        for(int n=0;n<2;n++) write("DELETE","/admin/service-accounts/"+id,admin,"revoke-history",null)
                .andExpect(status().isNoContent());
        mvc.perform(get(ROOT+"/admin/changes").header("Authorization",admin).param("resourceKind","service-accounts")
                .param("resourceId",Long.toString(id))).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].action").value("REVOKE"))
                .andExpect(jsonPath("$.items[0].actorId").value(userId("demo.admin")));
        assertSecretsAbsent();
    }

    @Test
    void req_d_005_concurrentIdenticalConfigWritesHaveOneVersionAndHistory() throws Exception {
        String admin=admin();
        String key="m1.booking.max-hours";
        int before=jdbc.queryForObject("SELECT version FROM system_config WHERE config_key=?",Integer.class,key);
        var executor=Executors.newFixedThreadPool(2);
        try(var lock=Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            lock.setAutoCommit(false);
            try(var statement=lock.prepareStatement("SELECT config_key FROM system_config WHERE config_key=? FOR UPDATE")) {
                statement.setString(1,key);
                try(var result=statement.executeQuery()) { assertThat(result.next()).isTrue(); }
            }
            var first=executor.submit(()->write("PUT","/configs/"+key,admin,"concurrent-config",Map.of("value",3))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            var second=executor.submit(()->write("PUT","/configs/"+key,admin,"concurrent-config",Map.of("value",3))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            try {
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(()->
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                                +"AND wait_event_type='Lock' AND (query LIKE '%FROM system_config%FOR UPDATE%' "
                                +"OR query LIKE '%pg_advisory_xact_lock%')",Long.class)).isGreaterThanOrEqualTo(2));
            } finally { lock.commit(); }
            assertThat(first.get()).isEqualTo(second.get());
            assertThat(jdbc.queryForObject("SELECT version FROM system_config WHERE config_key=?",Integer.class,key)).isEqualTo(before+1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM system_config_history WHERE config_key=?",Long.class,key)).isEqualTo(1);
        } finally {
            executor.shutdown();
            if(!executor.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)) executor.shutdownNow();
        }
    }

    private void assertSecretsAbsent() {
        assertThat(jdbc.queryForList("SELECT COALESCE(before_value::text,'')||COALESCE(after_value::text,'') FROM identity_change",String.class))
                .allSatisfy(s->assertThat(s).doesNotContain(PASSWORD,"Changed-Test#2026","password_hash","passwordHash"));
        assertThat(jdbc.queryForList("SELECT response::text FROM login_receipt WHERE scope LIKE 'admin:%'",String.class))
                .allSatisfy(s->assertThat(s).doesNotContain(PASSWORD,"passwordHash"));
    }
    private long role(String code) { return jdbc.queryForObject("SELECT id FROM rbac_role WHERE code=?",Long.class,code); }
    private long permission(String code) { return jdbc.queryForObject("SELECT id FROM rbac_permission WHERE code=?",Long.class,code); }
    private long userId(String name) { return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?",Long.class,name); }
    private Map<String,Object> user(String name,List<Long> roles) {
        var result=new HashMap<String,Object>();
        result.put("username",name); result.put("password",PASSWORD); result.put("displayName","测试用户");
        result.put("departmentId",null); result.put("roleIds",roles); return result;
    }
    private Map<String,Object> update(String name,boolean enabled) {
        var result=new HashMap<String,Object>(); result.put("displayName",name); result.put("enabled",enabled);
        result.put("departmentId",null); return result;
    }
    private long created(String admin,String name,List<Long> roles) throws Exception {
        return json.readTree(create(admin,"create-"+name,user(name,roles)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("id").asLong();
    }
    private ResultActions create(String admin,String key,Map<String,Object> body) throws Exception { return write("POST","/admin/users",admin,key,body); }
    private String admin() throws Exception { return login("demo.admin","Admin#2026"); }
    private String login(String user,String password) throws Exception {
        return "Bearer "+json.readTree(rawLogin(user,password).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("accessToken").asText();
    }
    private ResultActions rawLogin(String user,String password) throws Exception {
        return write("POST","/auth/login",null,UUID.randomUUID().toString(),Map.of("username",user,"password",password,"channel","WEB"));
    }
    private void decide(String token,long id,String permission,boolean expected) throws Exception {
        write("POST","/authorize",token,UUID.randomUUID().toString(),Map.of("subjectId",id,"permission",permission))
                .andExpect(status().isOk()).andExpect(jsonPath("$.allowed").value(expected));
    }
    private ResultActions write(String method,String path,String token,String key,Object body) throws Exception {
        var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                org.springframework.http.HttpMethod.valueOf(method),ROOT+path).header("Idempotency-Key",key);
        if(token!=null) req.header("Authorization",token);
        // The application's non-null response default must not remove required null fields from test requests.
        if(body!=null) req.contentType(MediaType.APPLICATION_JSON).content(json.copy()
                .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS).writeValueAsString(body));
        return mvc.perform(req);
    }
}
