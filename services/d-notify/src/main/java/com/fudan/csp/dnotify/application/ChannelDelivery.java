package com.fudan.csp.dnotify.application;

import com.fudan.csp.dnotify.domain.NotificationChannel;
import com.fudan.csp.dnotify.domain.NotificationChannel.DeliveryResult;
import com.fudan.csp.dnotify.domain.NotificationChannel.DeliveryTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Keep transport failures inside the durable retry flow for every delivery entry point. */
final class ChannelDelivery {
    private static final Logger log = LoggerFactory.getLogger(ChannelDelivery.class);

    private ChannelDelivery() { }

    static DeliveryResult send(NotificationChannel channel, DeliveryTarget target, String messageId) {
        try {
            var result = channel.send(target);
            return result == null ? DeliveryResult.failure("渠道未返回投递结果") : result;
        } catch (RuntimeException failure) {
            // Exception text can contain recipient addresses or credentials.
            String type = failure.getClass().getSimpleName();
            log.warn("消息 {} 渠道投递异常：{}", messageId, type);
            return DeliveryResult.failure("渠道投递异常：" + type);
        }
    }
}
