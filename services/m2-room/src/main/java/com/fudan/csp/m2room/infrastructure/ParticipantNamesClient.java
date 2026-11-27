package com.fudan.csp.m2room.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/** 姓名只作为已授权业务详情的辅助信息，不参与资格判定。 */
@Component
public class ParticipantNamesClient {
    private final String base,token;
    private final RestTemplate rest;
    public ParticipantNamesClient(@Value("${csp.identity.base-url}") String base,
            @Value("${csp.room.service-token:}") String token) {
        this.base=base.replaceAll("/+$","");this.token=token;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000);rest=new RestTemplate(factory);
    }
    public Map<String,Object> names(Set<Long> ids,String trace) {
        if(base.isBlank() || token.isBlank()) return unavailable();
        var labels=new ArrayList<Map<String,Object>>();
        var all=new ArrayList<>(ids);
        try {
            for(int start=0;start<all.size();start+=32) {
                var batch=all.subList(start,Math.min(start+32,all.size()));
                String selected=String.join(",",batch.stream().map(String::valueOf).toList());
                var headers=new HttpHeaders();headers.setBearerAuth(token);
                headers.set("X-Caller-Service","m2-room");headers.set("X-Request-Id",trace);
                JsonNode body=rest.exchange(base+"/people/labels?ids="+selected,HttpMethod.GET,
                        new HttpEntity<>(headers),JsonNode.class).getBody();
                if(body==null || !body.isObject() || body.size()!=1 || !body.path("items").isArray()
                        || body.path("items").size()>batch.size()) return unavailable();
                var seen=new java.util.HashSet<Long>();
                for(var item:body.path("items")) {
                    if(!item.isObject() || item.size()!=2 || !item.path("id").isIntegralNumber()
                            || !item.path("id").canConvertToLong() || !batch.contains(item.path("id").asLong())
                            || !seen.add(item.path("id").asLong()) || !item.path("displayName").isTextual()
                            || item.path("displayName").asText().isBlank()) return unavailable();
                    labels.add(Map.of("id",item.path("id").asLong(),"displayName",item.path("displayName").asText()));
                }
            }
            return Map.of("items",labels,"namesAvailable",true);
        } catch(RestClientException failure) { return unavailable(); }
    }
    private Map<String,Object> unavailable(){return Map.of("items",List.of(),"namesAvailable",false);}
}
