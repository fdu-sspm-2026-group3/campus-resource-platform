package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.Size;

/**
 * 开工请求体（契约 {@code StartRepairRequest}，{@code additionalProperties: false}）。
 *
 * <p>请求体整个可选：接单不需要必填内容，备注最多 500 字。</p>
 */
public record StartRepairRequest(
        @Size(max = 500, message = "note 最长 500 字")
        String note) {
}
