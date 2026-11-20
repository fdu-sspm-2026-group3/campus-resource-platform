package com.fudan.csp.dnotify.application;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    private final ChannelRouter router;

    public ChannelService(ChannelRouter router) {
        this.router = router;
    }

    @Transactional(readOnly = true)
    public List<ChannelInfoView> list() {
        return router.configuration().stream()
                .map(c -> new ChannelInfoView(c.channel(), c.enabled(), c.priority()))
                .toList();
    }
}
