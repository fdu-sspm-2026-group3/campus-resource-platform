package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * 接口层共用的入参护栏。
 *
 * <p>放在一处而不是每个 Controller 各写一份：{@code Idempotency-Key} 的长度上下限、
 * "令牌主体必须能解析成用户 ID"这两条规则若在入口之间不一致，
 * 同一个客户端在创建与流转两步上会得到两种判定。</p>
 */
final class ApiGuards {

    /** 契约 IdempotencyKey 参数：8~128 字符。 */
    private static final int KEY_MIN_LENGTH = 8;
    private static final int KEY_MAX_LENGTH = 128;

    private ApiGuards() {
        // 纯工具类
    }

    /**
     * 校验幂等键。
     *
     * <p>缺失由 Spring 抛 {@code MissingRequestHeaderException}（同样落到 400）；
     * 这里管的是"给了但不合规"，不能当成"没给"放过去 —— 否则超时重试会开出第二张单。</p>
     */
    static void requireValidKey(String idempotencyKey) {
        if (idempotencyKey.length() < KEY_MIN_LENGTH || idempotencyKey.length() > KEY_MAX_LENGTH) {
            throw new InvalidArgumentException(
                    "Idempotency-Key 长度必须在 " + KEY_MIN_LENGTH + "~" + KEY_MAX_LENGTH + " 之间",
                    Map.of("length", idempotencyKey.length()));
        }
    }

    /**
     * 从令牌主体取用户 ID。
     *
     * <p>签名有效但 {@code sub} 不是数字时既不能当匿名放行，也不能落到 500：
     * 这是"令牌内容不符合本模块预期"，对调用方是 400。</p>
     */
    static long currentUserId(Jwt jwt) {
        String subject = jwt == null ? null : jwt.getSubject();
        try {
            return Long.parseLong(subject);
        } catch (RuntimeException e) {
            throw new InvalidArgumentException("令牌主体不是合法的用户 ID");
        }
    }

    /** 序列化请求体供幂等指纹使用；失败说明请求体能通过反序列化却写不回去，属内部错误。 */
    static String serialize(ObjectMapper json, Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化请求体用于幂等指纹", e);
        }
    }
}
