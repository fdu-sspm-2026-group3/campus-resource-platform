package com.fudan.csp.m3ticket.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.application.TicketQueryService;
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

    /**
     * 是否管理员视角：只认令牌里已签发的权限码。
     *
     * <p>不看请求参数，也不看"他能不能改这张单"——否则任何人加个
     * {@code ?assigneeId=} 就能翻别人的工单（契约 {@code listTickets} 明文要求服务端强制）。
     * 该码（{@code TICKET_MANAGE}）尚未在 d-identity 登记，因此当前<b>没有</b>管理员：
     * 所有人都只看得到与自己相关的工单。这是刻意的 fail-closed。</p>
     */
    static boolean isAdmin(Jwt jwt) {
        if (jwt == null) {
            return false;
        }
        Object permissions = jwt.getClaim("permissions");
        if (permissions instanceof java.util.Collection<?> values) {
            return values.stream().anyMatch(value -> TicketQueryService.ADMIN_PERMISSION.equals(value));
        }
        return false;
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
