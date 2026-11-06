package com.fudan.csp.dnotify.api.dto;

import com.fudan.csp.dnotify.application.ChannelInfoView;
import com.fudan.csp.dnotify.domain.Channel;

/**
 * 渠道响应体（契约 components.schemas.ChannelInfo）。
 */
public record ChannelInfoResponse(
        Channel channel,
        boolean enabled,
        int priority) {

    public static ChannelInfoResponse from(ChannelInfoView v) {
        return new ChannelInfoResponse(v.channel(), v.enabled(), v.priority());
    }
}
