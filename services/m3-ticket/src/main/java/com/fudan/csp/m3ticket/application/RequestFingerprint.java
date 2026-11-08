package com.fudan.csp.m3ticket.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * 请求体指纹（R-12 / 契约 §3）：判定"同键重放"还是"同键改体"的依据。
 *
 * <p>先把请求体解析成树、按字段名递归排序，再序列化取 SHA-256。
 * 直接哈希原始字节会把"语义相同、字段顺序不同"判成不同体 ——
 * 客户端换个序列化器、或 JSON 库重排了键，就会撞上 409，
 * 而调用方看到的是"我明明发了同样的请求"。</p>
 *
 * <p>上报与派单共用同一实现：两处各写一份迟早会漂移，
 * 一旦漂移，同一套客户端重试在创建与流转两步上会得到两种判定。</p>
 */
@Component
public class RequestFingerprint {

    private final ObjectMapper json;

    public RequestFingerprint(ObjectMapper json) {
        this.json = json;
    }

    public String of(String rawBody) {
        try {
            Object parsed = json.readValue(rawBody, Object.class);
            byte[] canonical = json.writeValueAsBytes(canonicalize(parsed));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算请求体指纹", e);
        }
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, nested) -> sorted.put(String.valueOf(key), canonicalize(nested)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> ordered = new ArrayList<>(list.size());
            list.forEach(item -> ordered.add(canonicalize(item)));
            return ordered;
        }
        return value;
    }
}
