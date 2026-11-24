package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.domain.IdentityException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.TreeSet;

final class AdminInputs {
    private AdminInputs() {}
    static void fields(JsonNode body,Set<String> allowed) {
        if(body==null || !body.isObject()) throw invalid();
        var names=body.fieldNames();
        while(names.hasNext()) if(!allowed.contains(names.next())) throw invalid();
    }
    static String text(JsonNode body,String key,int max) {
        JsonNode value=body.path(key);
        if(!value.isTextual() || value.textValue().isBlank()
                || value.textValue().codePointCount(0,value.textValue().length())>max) throw invalid();
        return value.textValue();
    }
    static String password(JsonNode body) {
        String value=text(body,"password",72);
        if(value.codePointCount(0,value.length())<12 || value.getBytes(StandardCharsets.UTF_8).length>72) throw invalid();
        return value;
    }
    static boolean enabled(JsonNode body,boolean optional) {
        if(optional && !body.has("enabled")) return true;
        if(!body.path("enabled").isBoolean()) throw invalid();
        return body.path("enabled").booleanValue();
    }
    static Long department(JsonNode body) {
        if(!body.has("departmentId")) throw invalid();
        JsonNode value=body.path("departmentId");
        if(value.isNull()) return null;
        if(!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue()<1) throw invalid();
        return value.longValue();
    }
    static Set<Long> ids(JsonNode values) {
        if(values==null || !values.isArray() || values.size()>200) throw invalid();
        Set<Long> result=new TreeSet<>();
        for(JsonNode value:values) {
            if(!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue()<1
                    || !result.add(value.longValue())) throw invalid();
        }
        return result;
    }
    static void page(int page,int size) { if(page<0 || size<1 || size>100) throw invalid(); }
    static void id(long id) { if(id<1) throw invalid(); }
    static IdentityException invalid() { return IdentityException.invalidArgument("身份管理字段、引用或分页参数无效"); }
}
