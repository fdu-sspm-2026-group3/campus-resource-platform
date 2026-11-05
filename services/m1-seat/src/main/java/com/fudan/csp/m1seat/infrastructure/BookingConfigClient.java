package com.fudan.csp.m1seat.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.m1seat.api.SearchFailure;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

/** No stale fallback: a freshly reduced booking limit must not be bypassed. */
@Component
public class BookingConfigClient {
    private final RestTemplate rest;
    private final String base;
    public BookingConfigClient(@Value("${m1.d-identity.base-url}") String base) {
        this.base=base.replaceAll("/+$","");
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000); factory.setReadTimeout(3000); rest=new RestTemplate(factory);
    }
    public int positiveInteger(String key,Jwt jwt,String trace) {
        return positiveInteger(key,jwt.getTokenValue(),trace);
    }
    public int positiveInteger(String key,String token,String trace) {
        var headers=new HttpHeaders(); headers.setBearerAuth(token);
        headers.set("X-Caller-Service","m1-seat"); headers.set("X-Request-Id",trace);
        for(int attempt=0;attempt<3;attempt++) {
            try {
                JsonNode n=rest.exchange(base+"/configs/"+key,HttpMethod.GET,new HttpEntity<>(headers),JsonNode.class).getBody();
                if(n==null || !key.equals(n.path("key").asText()) || !n.path("value").isIntegralNumber()
                        || !n.path("value").canConvertToInt() || n.path("value").intValue()<1
                        || !n.path("version").isIntegralNumber() || n.path("version").longValue()<1)
                    throw SearchFailure.upstream();
                return n.path("value").intValue();
            } catch(RestClientResponseException e) {
                if(!e.getStatusCode().is5xxServerError() || attempt==2) throw SearchFailure.upstream();
            } catch(RestClientException e) { if(attempt==2) throw SearchFailure.upstream(); }
        }
        throw SearchFailure.upstream();
    }
}
