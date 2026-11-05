package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class ReminderNotifyClient {
    public record Remote(String id,String status) {}
    private final RestTemplate rest;
    private final ObjectMapper json;
    private final String base,token;
    public ReminderNotifyClient(ObjectMapper json,@Value("${m1.d-notify.base-url}") String base,@Value("${m1.checkin.notify-token:}") String token) {
        this.json=json; this.base=base.replaceAll("/+$",""); this.token=token;
        var factory=new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(1000); factory.setReadTimeout(3000); rest=new RestTemplate(factory);
    }
    public boolean enabled() {return !token.isBlank();}
    public String key(String payload) {
        try {return json.readTree(payload).path("bizKey").asText();}
        catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new IllegalArgumentException("提醒载荷损坏");}
    }
    public Remote post(String payload) {
        String key=key(payload); var headers=headers(); headers.set("Idempotency-Key",key);
        var response=exchange(URI.create(base+"/messages"),HttpMethod.POST,new HttpEntity<>(payload,headers));
        if(response.getStatusCode().value()!=200 && response.getStatusCode().value()!=202) throw new IllegalArgumentException("通知未受理");
        return remote(response.getBody(),key);
    }
    public Optional<Remote> find(String key) {
        URI uri=UriComponentsBuilder.fromHttpUrl(base+"/messages").queryParam("bizKey",key).queryParam("page",0).queryParam("size",20).build().encode().toUri();
        JsonNode body=exchange(uri,HttpMethod.GET,new HttpEntity<>(headers())).getBody();
        if(body==null || !body.path("items").isArray() || !body.path("total").canConvertToInt()) throw new IllegalArgumentException("通知查询不完整");
        if(body.path("items").isEmpty() && body.path("total").asInt()==0) return Optional.empty();
        if(body.path("items").size()!=1 || body.path("total").asInt()!=1) throw new IllegalArgumentException("通知查询不唯一");
        return Optional.of(remote(body.path("items").get(0),key));
    }
    public Remote cancel(String id,String key) {
        URI uri=UriComponentsBuilder.fromHttpUrl(base).pathSegment("messages",id).build().encode().toUri();
        try {return remote(exchange(uri,HttpMethod.DELETE,new HttpEntity<>(headers())).getBody(),key);}
        catch(RestClientResponseException e) {
            if(e.getStatusCode().value()!=409) throw e;
            return remote(exchange(uri,HttpMethod.GET,new HttpEntity<>(headers())).getBody(),key);
        }
    }
    private Remote remote(JsonNode node,String key) {
        if(node==null || !key.equals(node.path("bizKey").asText()) || node.path("messageId").asText().isBlank()
                || node.path("messageId").asText().length()>200 || !List.of("SCHEDULED","SENT","FAILED","CANCELLED").contains(node.path("status").asText()))
            throw new IllegalArgumentException("通知响应不完整");
        return new Remote(node.path("messageId").asText(),node.path("status").asText());
    }
    private ResponseEntity<JsonNode> exchange(URI uri,HttpMethod method,HttpEntity<?> request) {
        for(int attempt=0;;attempt++) {
            try {return rest.exchange(uri,method,request,JsonNode.class);}
            catch(RestClientResponseException e) {if(attempt>=2 || !e.getStatusCode().is5xxServerError()) throw e;}
            catch(RestClientException e) {if(attempt>=2) throw e;}
        }
    }
    private HttpHeaders headers() {
        var headers=new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON); headers.setBearerAuth(token);
        headers.set("X-Caller-Service","m1-seat"); headers.set("X-Request-Id",UUID.randomUUID().toString()); return headers;
    }
}
