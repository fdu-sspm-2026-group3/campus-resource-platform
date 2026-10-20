package com.fudan.csp.dnotify.domain;

/**
 * 投递渠道（契约 components.schemas.Channel）。
 *
 * <p>{@link #AUTO} 表示由服务按渠道优先级与可用性路由（REQ-D-013）。</p>
 */
public enum Channel {
    /** 按优先级自动路由 */
    AUTO,
    /** 写入应用日志（测试与 CI 使用，G3-04 首先交付） */
    LOG,
    /** SMTP 邮件 */
    EMAIL,
    /** 微信服务号（可选，见 ADR-0003） */
    WECHAT
}
