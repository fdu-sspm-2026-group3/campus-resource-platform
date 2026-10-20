package com.fudan.csp.dnotify.infrastructure.channel;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;

/**
 * 渠道路由：按请求渠道选择实现，{@link Channel#AUTO} 时按固定优先级降级。
 *
 * <p>优先级：LOG → EMAIL → WECHAT。LOG 排第一是因为它在任何环境都可用，
 * 保证"通知能力始终存在"（REQ-D-013 / REQ-D-017）。</p>
 *
 * <p>未实现的渠道（如 EMAIL）在 {@link #resolve} 中返回 {@code null}，
 * 由调用方转为 {@code CHANNEL_UNAVAILABLE}，不抛异常。</p>
 */
@Component
public class ChannelRouter {

    /** AUTO 模式下的降级顺序 */
    private static final List<Channel> AUTO_PRIORITY = List.of(Channel.LOG, Channel.EMAIL, Channel.WECHAT);

    private final Map<Channel, NotificationChannel> implementations = new EnumMap<>(Channel.class);

    public ChannelRouter(List<NotificationChannel> channels) {
        channels.forEach(c -> implementations.put(c.channel(), c));
    }

    /**
     * 解析出实际要用的渠道实现。
     *
     * @param requested 请求指定的渠道（可能是 AUTO）
     * @return 渠道实现；无可用实现时返回 {@code null}
     */
    public NotificationChannel resolve(Channel requested) {
        if (requested == null || requested == Channel.AUTO) {
            for (Channel candidate : AUTO_PRIORITY) {
                NotificationChannel impl = implementations.get(candidate);
                if (impl != null) {
                    return impl;
                }
            }
            return null;
        }
        return implementations.get(requested);
    }

    /** 当前已注册的渠道（供 GET /channels 使用）。 */
    public List<Channel> available() {
        return implementations.keySet().stream().sorted().toList();
    }
}
