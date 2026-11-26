package com.fudan.csp.dnotify.domain;

/**
 * 渠道实现契约。每个渠道一个实现，由 {@code ChannelRouter} 按 {@link Channel} 选择。
 *
 * <p>实现必须<b>不抛受检异常</b>：投递失败用 {@link DeliveryResult#failure} 返回，
 * 由上层决定是否重试。这样渠道故障不会冒泡成业务异常（REQ-D-017 降级不阻断）。</p>
 */
public interface NotificationChannel {

    /** 本实现对应的渠道枚举值 */
    Channel channel();

    default boolean available() { return true; }

    /**
     * 投递一条已渲染的消息。
     *
     * @param target  投递目标（收件人、标题、正文）
     * @return 投递结果，成功或失败
     */
    DeliveryResult send(DeliveryTarget target);

    /**
     * 投递目标。用 record 保持不可变，避免渠道实现误改。
     */
    record DeliveryTarget(String subject, String body, java.util.List<String> addresses) {
    }

    /**
     * 投递结果。
     *
     * @param success 是否成功
     * @param error   失败原因（成功时为 null）
     */
    record DeliveryResult(boolean success, String error) {

        public static DeliveryResult ok() {
            return new DeliveryResult(true, null);
        }

        public static DeliveryResult failure(String reason) {
            return new DeliveryResult(false, reason);
        }
    }
}
