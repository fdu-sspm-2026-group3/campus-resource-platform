package com.fudan.csp.dnotify.api.dto;

import java.util.List;

/**
 * 分页响应（契约 components.schemas.MessagePage）。
 */
public record MessagePageResponse(List<MessageResponse> items, long total, int page, int size) {
}
