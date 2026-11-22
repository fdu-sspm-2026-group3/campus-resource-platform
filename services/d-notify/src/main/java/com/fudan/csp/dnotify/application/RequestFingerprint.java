package com.fudan.csp.dnotify.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

@Component
public class RequestFingerprint {
    private final ObjectMapper json;

    public RequestFingerprint(ObjectMapper json) {
        this.json = json;
    }

    public String current(CreateMessageCommand cmd) {
        var recipients = cmd.recipients().stream()
                .map(r -> encode(Arrays.asList(r.userId(), r.email(), r.wechatOpenId())))
                .sorted().toList();
        // JSON 保留字段边界与 null，避免变量值中的 &、= 等制造指纹碰撞。
        String raw = encode(Arrays.asList(cmd.templateCode(), channel(cmd), recipients,
                new TreeMap<>(cmd.variables()),
                cmd.scheduledAt() == null ? null : cmd.scheduledAt().toString()));
        return "v2:" + digest(raw);
    }

    public String legacy(CreateMessageCommand cmd) {
        // 保留升级前算法，不能把历史回执当成新算法算出的结果。
        String recipients = cmd.recipients().stream()
                .sorted(java.util.Comparator.comparing(r -> r.userId() == null ? 0L : r.userId()))
                .map(r -> r.userId() + ":" + r.email() + ":" + r.wechatOpenId())
                .collect(java.util.stream.Collectors.joining(","));
        String vars = cmd.variables().entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining("&"));
        return digest(cmd.templateCode() + "|" + channel(cmd) + "|" + recipients + "|" + vars);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("请求指纹序列化失败", e);
        }
    }

    private static String channel(CreateMessageCommand cmd) {
        return cmd.channel() == null ? "AUTO" : cmd.channel().name();
    }

    private static String digest(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
