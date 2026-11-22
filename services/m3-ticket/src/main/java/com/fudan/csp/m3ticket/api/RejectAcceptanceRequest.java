package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 验收不通过请求体（契约 {@code RejectAcceptanceRequest}）。
 *
 * <p>{@code reason} 必填且 ≥5 字：退回必须让维修人员知道哪里没修好，
 * 只说"不行"的工单在时间线上等于没有信息（REQ-M3-009 要求过程可还原）。</p>
 */
public record RejectAcceptanceRequest(
        @NotBlank(message = "退回原因必填")
        @Size(min = 5, max = 500, message = "退回原因长度必须在 5~500 字之间")
        String reason) {
}
