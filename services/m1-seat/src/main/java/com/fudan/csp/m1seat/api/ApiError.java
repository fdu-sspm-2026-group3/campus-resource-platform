package com.fudan.csp.m1seat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;

public record ApiError(String code, String message, String traceId, Map<String,Object> details) {
    public static ApiError of(String code, String message, HttpServletRequest request) {
        return new ApiError(code,message,(String)request.getAttribute("traceId"),Map.of());
    }
    public static void write(ObjectMapper json,HttpServletRequest request,HttpServletResponse response,
            int status,String code,String message) throws IOException {
        response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
        if(status==401) response.setHeader("WWW-Authenticate","Bearer");
        json.writeValue(response.getOutputStream(),of(code,message,request));
    }
}
