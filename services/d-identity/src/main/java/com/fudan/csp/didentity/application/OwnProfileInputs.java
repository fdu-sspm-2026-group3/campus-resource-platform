package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.domain.IdentityException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import javax.imageio.ImageIO;

/** 资料只接受本人字段，头像重新解码而不信任浏览器提供的类型。 */
final class OwnProfileInputs {
    private OwnProfileInputs() {}
    static void profile(JsonNode body) {
        AdminInputs.fields(body,Set.of("expectedVersion","displayName","phone","email","avatar","preferences"));
        if(!body.path("expectedVersion").isIntegralNumber() || !body.path("expectedVersion").canConvertToLong()
                || body.path("expectedVersion").longValue()<0) throw invalid();
        AdminInputs.text(body,"displayName",128);
        String phone=optional(body,"phone",11),email=optional(body,"email",254);
        if(phone!=null && !phone.matches("1[3-9][0-9]{9}")) throw invalid();
        if(email!=null && !email.matches("[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)+")) throw invalid();
        avatar(optional(body,"avatar",140000));
        JsonNode preferences=body.path("preferences");
        AdminInputs.fields(preferences,Set.of("defaultWorkspace","preferredRoomId","powerSocketType","favoriteRoomIds"));
        if(!Set.of("personal","approval","repair","management").contains(
                AdminInputs.text(preferences,"defaultWorkspace",20))) throw invalid();
        JsonNode room=preferences.get("preferredRoomId");
        if(room==null || !room.isNull() && (!room.isIntegralNumber() || !room.canConvertToLong()
                || room.longValue()<1)) throw invalid();
        if(!preferences.path("powerSocketType").isTextual()
                || !Set.of("","FIXED","RAIL","NONE").contains(preferences.path("powerSocketType").asText())) throw invalid();
        if(!preferences.path("favoriteRoomIds").isArray() || preferences.path("favoriteRoomIds").size()>20) throw invalid();
        AdminInputs.ids(preferences.path("favoriteRoomIds"));
    }
    static String optional(JsonNode body,String key,int max) {
        if(!body.has(key)) throw invalid();
        JsonNode value=body.get(key);
        if(value.isNull()) return null;
        if(!value.isTextual() || value.asText().isBlank()
                || value.asText().codePointCount(0,value.asText().length())>max) throw invalid();
        return value.asText();
    }
    static String password(JsonNode body,String key,int min) {
        String value=AdminInputs.text(body,key,72);
        if(value.codePointCount(0,value.length())<min || value.getBytes(StandardCharsets.UTF_8).length>72) throw invalid();
        return value;
    }
    static void avatar(String value) {
        if(value==null) return;
        boolean png=value.startsWith("data:image/png;base64,"),jpeg=value.startsWith("data:image/jpeg;base64,");
        if(!png && !jpeg) throw invalid();
        try {
            byte[] bytes=Base64.getDecoder().decode(value.substring(value.indexOf(',')+1));
            if(bytes.length==0 || bytes.length>102400) throw invalid();
            try(var input=ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers=ImageIO.getImageReaders(input);
                if(!readers.hasNext()) throw invalid();
                var reader=readers.next();
                try {
                    String format=reader.getFormatName();
                    if(png?!format.equalsIgnoreCase("png"):!format.equalsIgnoreCase("jpeg")) throw invalid();
                    reader.setInput(input,true,true);
                    int width=reader.getWidth(0),height=reader.getHeight(0);
                    if(width<1 || height<1 || width>256 || height>256 || reader.read(0)==null) throw invalid();
                } finally { reader.dispose(); }
            }
        } catch(IdentityException e) { throw e; }
        catch(Exception e) { throw invalid(); }
    }
    private static IdentityException invalid() {
        return IdentityException.invalidArgument("请检查资料格式、密码长度或头像大小");
    }
}
