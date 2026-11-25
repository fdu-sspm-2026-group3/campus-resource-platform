package com.fudan.csp.dnotify.infrastructure.channel;

import java.util.EnumMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import com.fudan.csp.dnotify.domain.ChannelConfiguration;
import com.fudan.csp.dnotify.infrastructure.NotifyChannelConfigRepository;

/**
 * 渠道路由与渠道查询共用配置快照（REQ-D-013）。
 *
 * <p>未实现的渠道（如 EMAIL）在 {@link #resolve} 中返回 {@code null}，
 * 由调用方转为 {@code CHANNEL_UNAVAILABLE}，不抛异常。</p>
 */
@Component
public class ChannelRouter {

    private final Map<Channel, NotificationChannel> implementations = new EnumMap<>(Channel.class);
    private final NotifyChannelConfigRepository configs;

    public ChannelRouter(List<NotificationChannel> channels, NotifyChannelConfigRepository configs) {
        channels.forEach(c -> implementations.put(c.channel(), c));
        this.configs = configs;
    }

    /**
     * 解析出实际要用的渠道实现。
     *
     * @param requested 请求指定的渠道（可能是 AUTO）
     * @return 渠道实现；无可用实现时返回 {@code null}
     */
    public NotificationChannel resolve(Channel requested) {
        return configuration().stream()
                .filter(ChannelConfiguration::enabled)
                .filter(c -> requested == null || requested == Channel.AUTO || c.channel() == requested)
                .map(c -> implementations.get(c.channel()))
                .findFirst().orElse(null);
    }

    public List<ChannelConfiguration> configuration() {
        var rows = configs.findAllByOrderByPriorityAsc();
        List<ChannelConfiguration> result = new ArrayList<>();
        for (var row : rows) {
            Channel code;
            try {
                code = Channel.valueOf(row.getCode());
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (code == Channel.AUTO) continue;
            result.add(new ChannelConfiguration(code,
                    row.isEnabled() && implementations.containsKey(code)
                            && implementations.get(code).available(), row.getPriority()));
        }
        int fallback = (int) Math.min(Integer.MAX_VALUE,
                (long) result.stream().mapToInt(ChannelConfiguration::priority).max().orElse(0) + 100);
        // 兼容已注册但尚无配置行的渠道，保持查询接口已有的启用及末位优先级语义。
        for (Channel code : available()) {
            if (result.stream().noneMatch(c -> c.channel() == code)) {
                result.add(new ChannelConfiguration(code, true, fallback));
            }
        }
        result.sort(Comparator.comparingInt(ChannelConfiguration::priority)
                .thenComparing(c -> c.channel().name()));
        return result;
    }

    /** 当前已注册的真实渠道，不包含路由指令 AUTO。 */
    public List<Channel> available() {
        return implementations.keySet().stream()
                .filter(c -> c != Channel.AUTO && implementations.get(c).available()).sorted().toList();
    }
}
