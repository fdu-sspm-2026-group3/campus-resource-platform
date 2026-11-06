package com.fudan.csp.dnotify.application;

import com.fudan.csp.dnotify.domain.Channel;

/**
 * 渠道视图（对外返回，对应契约 components.schemas.ChannelInfo）。
 *
 * <p>{@code enabled} 是"配置打开 且 有实现"的交集，{@code priority} 数值越小越优先。</p>
 */
public record ChannelInfoView(
        Channel channel,
        boolean enabled,
        int priority) {
}
