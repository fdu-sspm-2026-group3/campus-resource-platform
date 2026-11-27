package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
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
class OwnProfileHttpTest {
    static final String BASE="/api/d/identity/v1";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test void req_d_019_profileIsPrivateAndDefaultsAreUsable() throws Exception {
        String student=login("demo.student","Demo#2026");
        read(student).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.phone").isEmpty())
                .andExpect(jsonPath("$.contactsVerified").value(false))
                .andExpect(jsonPath("$.preferences.favoriteRoomIds").isEmpty());
        mvc.perform(get(BASE+"/me/profile")).andExpect(status().isUnauthorized());
        save(student,"private",profile(0,"本人昵称"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        String admin=login("demo.admin","Admin#2026");
        mvc.perform(get(BASE+"/me/profile").header("Authorization","Bearer "+admin)
                .param("userId",Long.toString(id("demo.student"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("demo.admin"))
                .andExpect(jsonPath("$.phone").isEmpty());
        mvc.perform(get(BASE+"/me").header("Authorization","Bearer "+student))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("本人昵称"));
    }

    @Test void req_d_019_originalReceiptDoesNotOverwriteLaterSave() throws Exception {
        String token=login("demo.student","Demo#2026");
        JsonNode first=body(save(token,"first",profile(0,"首次昵称")).andExpect(status().isOk()));
        save(token,"second",profile(1,"后续昵称")).andExpect(status().isOk());
        assertThat(body(save(token,"first",profile(0,"首次昵称")).andExpect(status().isOk()))).isEqualTo(first);
        read(token).andExpect(jsonPath("$.displayName").value("后续昵称"))
                .andExpect(jsonPath("$.version").value(2));
        save(token,"first",profile(0,"异体昵称")).andExpect(status().isConflict());
        save(token,"stale",profile(0,"旧版本")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change WHERE actor_id=? "
                +"AND action='UPDATE_PROFILE'",Long.class,id("demo.student"))).isEqualTo(2);
        String history=jdbc.queryForObject("SELECT string_agg(after_value::text,'') FROM identity_change "
                +"WHERE actor_id=? AND action='UPDATE_PROFILE'",String.class,id("demo.student"));
        assertThat(history).doesNotContain("13800138000","self@example.invalid","本人昵称");
    }

    @Test void req_d_019_rejectsPrivilegeFieldsAndInvalidContactsOrAvatar() throws Exception {
        String token=login("demo.student","Demo#2026");
        for(String field:new String[]{"userId","roles","departmentId","enabled","username"}) {
            var request=profile(0,"本人"); request.put(field,"admin");
            save(token,field,request).andExpect(status().isBadRequest());
        }
        for(String value:new String[]{"data:image/svg+xml;base64,PHN2Zz4=",
                "https://example.invalid/avatar.png","data:image/png;base64,aW52YWxpZA=="}) {
            var request=profile(0,"本人"); request.put("avatar",value);
            save(token,value.substring(0,12),request).andExpect(status().isBadRequest());
        }
        var request=profile(0,"本人"); request.put("phone","123");
        save(token,"phone",request).andExpect(status().isBadRequest());
        request=profile(0,"本人"); request.put("email","wrong");
        save(token,"email",request).andExpect(status().isBadRequest());
        request=profile(0,"本人"); request.withObject("/preferences").putArray("favoriteRoomIds").add(1).add(1);
        save(token,"duplicates",request).andExpect(status().isBadRequest());
        read(token).andExpect(jsonPath("$.version").value(0));
    }

    @Test void req_d_019_disabledIdentityIsCheckedBeforeReplay() throws Exception {
        String token=login("demo.student","Demo#2026");
        save(token,"once",profile(0,"本人")).andExpect(status().isOk());
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE username='demo.student'");
        save(token,"once",profile(0,"本人")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        read(token).andExpect(status().isForbidden());
    }

    @Test void req_d_019_avatarRequiresMatchingDecodedFormatAndLimitedDimensions() throws Exception {
        String token=login("demo.student","Demo#2026");
        var image=new java.awt.image.BufferedImage(64,64,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image,"png",bytes);
        String encoded=java.util.Base64.getEncoder().encodeToString(bytes.toByteArray());
        var request=profile(0,"头像用户"); request.put("avatar","data:image/png;base64,"+encoded);
        save(token,"avatar-ok",request).andExpect(status().isOk())
                .andExpect(jsonPath("$.avatar").value("data:image/png;base64,"+encoded));
        request=profile(1,"头像用户"); request.put("avatar","data:image/jpeg;base64,"+encoded);
        save(token,"mismatch",request).andExpect(status().isBadRequest());
        bytes.reset();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(257,1,
                java.awt.image.BufferedImage.TYPE_INT_RGB),"png",bytes);
        request=profile(1,"头像用户"); request.put("avatar","data:image/png;base64,"+
                java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
        save(token,"too-wide",request).andExpect(status().isBadRequest());
        read(token).andExpect(jsonPath("$.version").value(1));
    }

    @Test
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void req_d_020_passwordChangeRollsBackWhenMinimalEventCannotPersist() throws Exception {
        mvc.perform(post(BASE+"/auth/register").header("Idempotency-Key","rollback-user")
                .contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
                        .put("username","rollback_user").put("password","Original#2026!")
                        .put("displayName","事务验证用户").toString())).andExpect(status().isCreated());
        String token=login("rollback_user","Original#2026!");
        jdbc.execute("ALTER TABLE identity_change ADD CONSTRAINT own_event_failure CHECK(action <> 'CHANGE_PASSWORD')");
        try {
            change(token,"rollback",json.createObjectNode().put("currentPassword","Original#2026!")
                    .put("newPassword","Updated#2026!")).andExpect(status().isServiceUnavailable());
            loginResponse("rollback_user","Original#2026!","still-original").andExpect(status().isOk());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM login_receipt WHERE scope=?",
                    Long.class,"own:"+id("rollback_user")+":password")).isZero();
        } finally { jdbc.execute("ALTER TABLE identity_change DROP CONSTRAINT own_event_failure"); }
    }

    @Test void req_d_020_passwordChecksCurrentSecretAndKeepsReceiptSafe() throws Exception {
        String token=login("demo.student","Demo#2026");
        var request=json.createObjectNode().put("currentPassword","Demo#2026")
                .put("newPassword","Updated#2026!");
        change(token,"wrong",json.createObjectNode().put("currentPassword","wrong")
                .put("newPassword","Updated#2026!")).andExpect(status().isUnauthorized());
        change(token,"short",json.createObjectNode().put("currentPassword","Demo#2026")
                .put("newPassword","short")).andExpect(status().isBadRequest());
        JsonNode first=body(change(token,"change",request).andExpect(status().isOk())
                .andExpect(jsonPath("$.requiresLogin").value(true))
                .andExpect(jsonPath("$.existingSessionsExpireNormally").value(true)));
        assertThat(body(change(token,"change",request).andExpect(status().isOk()))).isEqualTo(first);
        loginResponse("demo.student","Demo#2026","old-login").andExpect(status().isUnauthorized());
        loginResponse("demo.student","Updated#2026!","new-login").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity_change WHERE actor_id=? "
                +"AND action='CHANGE_PASSWORD'",Long.class,id("demo.student"))).isEqualTo(1);
        String stored=jdbc.queryForObject("SELECT response::text FROM login_receipt WHERE scope=? "
                +"AND idempotency_key='change'",String.class,"own:"+id("demo.student")+":password");
        assertThat(stored).doesNotContain("Demo#2026","Updated#2026!");
        var later=json.createObjectNode().put("currentPassword","Updated#2026!")
                .put("newPassword","NextPassword#2026");
        change(token,"later",later).andExpect(status().isOk());
        change(token,"change",request).andExpect(status().isUnauthorized());
        loginResponse("demo.student","NextPassword#2026","latest").andExpect(status().isOk());
    }

    private com.fasterxml.jackson.databind.node.ObjectNode profile(long version,String name) {
        var result=json.createObjectNode().put("expectedVersion",version).put("displayName",name)
                .put("phone","13800138000").put("email","self@example.invalid").putNull("avatar");
        result.putObject("preferences").put("defaultWorkspace","personal").putNull("preferredRoomId")
                .put("powerSocketType","FIXED").putArray("favoriteRoomIds").add(1);
        return result;
    }
    private long id(String username) {
        return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?",Long.class,username);
    }
    private String login(String username,String password) throws Exception {
        return body(loginResponse(username,password,"login-"+username).andExpect(status().isOk()))
                .path("accessToken").asText();
    }
    private ResultActions loginResponse(String username,String password,String key) throws Exception {
        return mvc.perform(post(BASE+"/auth/login").header("Idempotency-Key",key)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("username",username,"password",password,"channel","WEB"))));
    }
    private ResultActions read(String token) throws Exception {
        return mvc.perform(get(BASE+"/me/profile").header("Authorization","Bearer "+token));
    }
    private ResultActions save(String token,String key,JsonNode body) throws Exception {
        return mvc.perform(put(BASE+"/me/profile").header("Authorization","Bearer "+token)
                .header("Idempotency-Key",key).contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }
    private ResultActions change(String token,String key,JsonNode body) throws Exception {
        return mvc.perform(post(BASE+"/me/password").header("Authorization","Bearer "+token)
                .header("Idempotency-Key",key).contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }
    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }
}
