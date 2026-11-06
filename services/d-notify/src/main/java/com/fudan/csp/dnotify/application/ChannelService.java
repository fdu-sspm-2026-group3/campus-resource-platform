package com.fudan.csp.dnotify.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.infrastructure.NotifyChannelConfigEntity;
import com.fudan.csp.dnotify.infrastructure.NotifyChannelConfigRepository;
import com.fudan.csp.dnotify.infrastructure.channel.ChannelRouter;

/**
 * 渠道查询（REQ-D-013）。
 *
 * <p><b>为什么 enabled 要取交集</b>：配置表里的 {@code enabled} 只表达运维意图，
 * 某个渠道是否真能用还取决于它有没有实现。若只回显配置，调用方可能选一个
 * {@code enabled=TRUE} 但必然返回 {@code CHANNEL_UNAVAILABLE} 的渠道——
 * 那正是 REQ-D-017「降级不阻断」要避免的坑。</p>
 *
 * <p>契约的 {@code Channel} 枚举里 {@code AUTO} 不是真实渠道（它表示路由），
 * 因此不出现在列表里。</p>
 */
@Service
public class ChannelService {

    private final NotifyChannelConfigRepository configs;
    private final ChannelRouter router;

    public ChannelService(NotifyChannelConfigRepository configs, ChannelRouter router) {
        this.configs = configs;
        this.router = router;
    }

    @Transactional(readOnly = true)
    public List<ChannelInfoView> list() {
        List<Channel> implemented = router.available();

        Map<String, NotifyChannelConfigEntity> byCode = configs.findAllByOrderByPriorityAsc()
                .stream()
                .collect(Collectors.toMap(NotifyChannelConfigEntity::getCode,
                        Function.identity(), (a, b) -> a));

        List<ChannelInfoView> result = new ArrayList<>();

        // 配置表里登记过的渠道：enabled = 配置开关 && 有实现
        for (NotifyChannelConfigEntity row : byCode.values()) {
            Channel channel = parse(row.getCode());
            if (channel == null || channel == Channel.AUTO) {
                continue;   // 未知或非真实渠道的配置行直接忽略，不暴露给调用方
            }
            result.add(new ChannelInfoView(channel,
                    row.isEnabled() && implemented.contains(channel),
                    row.getPriority()));
        }

        // 有实现但配置表漏登记的渠道：必须出现，否则调用方看不到它。
        // 用最大优先级 +100 排在已知渠道之后，并记为启用。
        int fallback = result.stream().mapToInt(ChannelInfoView::priority).max().orElse(0) + 100;
        for (Channel channel : implemented) {
            boolean listed = result.stream().anyMatch(v -> v.channel() == channel);
            if (!listed) {
                result.add(new ChannelInfoView(channel, true, fallback));
            }
        }

        result.sort((a, b) -> Integer.compare(a.priority(), b.priority()));
        return result;
    }

    private static Channel parse(String code) {
        try {
            return Channel.valueOf(code);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
