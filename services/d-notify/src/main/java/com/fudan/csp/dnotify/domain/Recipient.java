package com.fudan.csp.dnotify.domain;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;

/**
 * 通知接收人（契约 components.schemas.Recipient）。
 *
 * <p>作为 JSONB 存储在 {@code notify_message.recipients} 中。</p>
 *
 * @param userId       接收人用户 ID（来自 d-identity）
 * @param email        邮件地址，EMAIL 渠道必填
 * @param wechatOpenId 微信 openId，WECHAT 渠道必填
 */
public record Recipient(@NotNull Long userId, @Email String email, String wechatOpenId) {

    /** 用于渠道投递时取地址：优先 email，其次 wechatOpenId，最后退化为 userId。 */
    public String address() {
        if (email != null && !email.isBlank()) {
            return email;
        }
        if (wechatOpenId != null && !wechatOpenId.isBlank()) {
            return wechatOpenId;
        }
        return "user:" + userId;
    }
}
