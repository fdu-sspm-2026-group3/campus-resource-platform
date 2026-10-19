package com.fudan.csp.dnotify.infrastructure.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;

/**
 * LOG 渠道：把消息写进应用日志，不真正投递。
 *
 * <p><b>为什么最先交付</b>：M1 的提醒、M2 的审批通知、M3 的派单通知都依赖通知能力。
 * 真实邮件渠道需要 SMTP 配置与网络，会拖住全组联调。LOG 渠道让下游立刻可以
 * 打通链路，后续再替换为 EMAIL（REQ-D-013）。</p>
 *
 * <p>在 CI 与测试中也使用本渠道，避免外部依赖。</p>
 */
@Component
public class LogNotificationChannel implements NotificationChannel {

    private static final Logger log = LoggerFactory.getLogger(LogNotificationChannel.class);

    @Override
    public Channel channel() {
        return Channel.LOG;
    }

    @Override
    public DeliveryResult send(DeliveryTarget target) {
        log.info("[NOTIFY][LOG] to={} subject={} body={}",
                target.addresses(), target.subject(), target.body());
        return DeliveryResult.ok();
    }
}
