package com.fudan.csp.dnotify.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.Recipient;

/**
 * 创建通知的入参（application 层命令对象，避免依赖 api 层 DTO）。
 */
public record CreateMessageCommand(
        String bizKey,
        String templateCode,
        Channel channel,
        List<Recipient> recipients,
        Map<String, String> variables,
        Instant scheduledAt) {
}
