package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@Testcontainers
@Transactional
class PersonLabelsHttpTest {
    private static final String BASE="/api/d/identity/v1";
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder encoder;
    @Autowired Clock clock;

    @Test void req_d_006_registeredServiceGetsOnlyOrdinaryCurrentNames() throws Exception {
        var account=service();
        String auth=login("svc.labels.test","Service-Test#2026");
        String response=read(auth,student()+","+admin()+","+account.path("id").asLong()+",999999","m2-room")
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        var items=json.readTree(response).path("items");
        for(var item:items) {
            assertThat(item.size()).isEqualTo(2);
            assertThat(item.path("id").asLong()).isIn(student(),admin());
            assertThat(item.path("displayName").asText()).isNotBlank();
        }
        jdbc.update("UPDATE app_user SET enabled=false WHERE id=?",student());
        read(auth,""+student(),"m2-room").andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }
    @Test void req_d_006_serviceProofAndLivePermissionCannotBeForged() throws Exception {
        read(login("demo.admin","Admin#2026"),""+student(),"m2-room").andExpect(status().isForbidden());
        var account=service();
        String auth=login("svc.labels.test","Service-Test#2026");
        read(auth,""+student(),"m3-ticket").andExpect(status().isForbidden());
        read(token(account.path("id").asLong(),null),""+student(),"m2-room").andExpect(status().isForbidden());
        read(auth,""+student(),"m2-room").andExpect(status().isOk());
        jdbc.update("UPDATE role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id IN"
                +" (SELECT role_id FROM user_role WHERE user_id=?)",account.path("id").asLong());
        read(auth,""+student(),"m2-room").andExpect(status().isForbidden());
    }
    @Test void req_d_006_revokedBindingAndDeletedTargetsRemainClosed() throws Exception {
        var account=service();
        String auth=login("svc.labels.test","Service-Test#2026");
        jdbc.update("UPDATE app_user SET deleted_at=CURRENT_TIMESTAMP WHERE id=?",student());
        read(auth,""+student(),"m2-room").andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        jdbc.update("UPDATE service_identity SET deleted_at=CURRENT_TIMESTAMP WHERE user_id=?",account.path("id").asLong());
        read(auth,""+admin(),"m2-room").andExpect(status().isForbidden());
    }
    @Test void req_d_006_labelsValidateBoundedUniquePositiveIds() throws Exception {
        service(); String auth=login("svc.labels.test","Service-Test#2026");
        for(String ids:List.of("0","-1","1,1","9223372036854775808","1,","1 2",
                String.join(",",java.util.stream.IntStream.rangeClosed(1,33).mapToObj(Integer::toString).toList())))
            read(auth,ids,"m2-room").andExpect(status().isBadRequest());
    }
    private long student(){return jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.student'",Long.class);}
    private long admin(){return jdbc.queryForObject("SELECT id FROM app_user WHERE username='demo.admin'",Long.class);}
    private JsonNode service() throws Exception {
        String response=mvc.perform(post(BASE+"/admin/service-accounts").header("Authorization",login("demo.admin","Admin#2026"))
                .header("Idempotency-Key","labels-service").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username","svc.labels.test","password","Service-Test#2026",
                        "service","m2-room","permissions",List.of("IDENTITY_AUTHORIZE_ANY")))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(response);
    }
    private String login(String username,String password) throws Exception {
        String response=mvc.perform(post(BASE+"/auth/login").header("Idempotency-Key","labels-login-"+username)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("username",username,"password",password,"channel","WEB"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer "+json.readTree(response).path("accessToken").asText();
    }
    private String token(long id,String service) {
        var claims=JwtClaimsSet.builder().subject(""+id).expiresAt(clock.instant().plusSeconds(300));
        if(service!=null) claims.claim("service",service);
        return "Bearer "+encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(),
                claims.build())).getTokenValue();
    }
    private ResultActions read(String auth,String ids,String caller) throws Exception {
        return mvc.perform(get(BASE+"/people/labels").param("ids",ids)
                .header("Authorization",auth).header("X-Caller-Service",caller));
    }
}
