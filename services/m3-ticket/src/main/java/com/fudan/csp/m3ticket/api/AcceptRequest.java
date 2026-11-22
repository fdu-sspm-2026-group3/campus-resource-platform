package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.Size;

/**
 * 验收通过请求体（契约 {@code AcceptRequest}，整个可选）。
 */
public record AcceptRequest(
        @Size(max = 500, message = "note 最长 500 字")
        String note) {
}
