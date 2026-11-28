package com.fudan.csp.m3ticket.infrastructure;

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

/** 仅解析当前可见工单相关方，身份故障不隐藏工单详情。 */
@Component
public class ParticipantNamesClient {
    private final String base,token;
    private final RestTemplate rest;
    public ParticipantNamesClient(@Value("${m3.identity.base-url:}") String base,
            @Value("${m3.identity.service-token:}") String token) {
        this.base=base.replaceAll("/+$","");this.token=token;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(3000);rest=new RestTemplate(factory);
    }
    public Map<String,Object> names(Set<Long> ids,String trace) {
        if(base.isBlank() || token.isBlank()) return unavailable();
        var headers=new HttpHeaders();headers.setBearerAuth(token);
        headers.set("X-Caller-Service","m3-ticket");headers.set("X-Request-Id",trace);
        try {
            String selected=String.join(",",ids.stream().map(String::valueOf).toList());
            JsonNode body=rest.exchange(base+"/people/labels?ids="+selected,HttpMethod.GET,
                    new HttpEntity<>(headers),JsonNode.class).getBody();
            if(body==null || !body.isObject() || body.size()!=1 || !body.path("items").isArray()
                    || body.path("items").size()>ids.size()) return unavailable();
            var seen=new java.util.HashSet<Long>();
            var labels=new ArrayList<Map<String,Object>>();
            for(var item:body.path("items")) {
                if(!item.isObject() || item.size()!=2 || !item.path("id").isIntegralNumber()
                        || !item.path("id").canConvertToLong() || !ids.contains(item.path("id").asLong())
                        || !seen.add(item.path("id").asLong()) || !item.path("displayName").isTextual()
                        || item.path("displayName").asText().isBlank()) return unavailable();
                labels.add(Map.of("id",item.path("id").asLong(),"displayName",item.path("displayName").asText()));
            }
            return Map.of("items",labels,"namesAvailable",true);
        } catch(RestClientException failure) { return unavailable(); }
    }
    private Map<String,Object> unavailable(){return Map.of("items",List.of(),"namesAvailable",false);}
}
