package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 完工请求体（契约 {@code CompleteRepairRequest}）。
 *
 * <p>{@code repairNote} 必填且 5~2000 字。这里用 {@code @NotBlank} 而不是
 * {@code @NotNull}：只有空格、制表符的"维修说明"等于没写，
 * 而 DB 的 {@code ck_tickets_repair_note_len} 只数长度，不会替我们拦。</p>
 */
public record CompleteRepairRequest(
        @NotBlank(message = "维修说明必填")
        @Size(min = 5, max = 2000, message = "维修说明长度必须在 5~2000 字之间")
        String repairNote) {
}
