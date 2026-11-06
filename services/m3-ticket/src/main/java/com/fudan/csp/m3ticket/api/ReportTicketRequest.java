package com.fudan.csp.m3ticket.api;

import com.fudan.csp.m3ticket.domain.ticket.FaultCategory;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 上报请求体（契约 {@code ReportTicketRequest}，{@code additionalProperties: false}）。
 *
 * <p>约束逐条对应契约：{@code roomId} ≥ 1、{@code description} 5–2000、
 * {@code images} ≤ 3、{@code contactPhone} 为 11 位手机号且必填。
 * 与 {@code V1__ticket_core.sql} 的 CHECK 也保持一致 —— 接口层先拒，
 * 数据库是最后一道防线，两处不一致会导致 400 变 500。</p>
 */
public record ReportTicketRequest(

        @NotNull(message = "roomId 必填")
        @Min(value = 1, message = "roomId 必须大于 0")
        Long roomId,

        @Min(value = 1, message = "seatId 必须大于 0")
        Long seatId,

        @NotNull(message = "category 必填")
        FaultCategory category,

        @NotNull(message = "description 必填")
        @Size(min = 5, max = 2000, message = "description 长度必须在 5~2000 之间")
        String description,

        @Size(max = 3, message = "images 最多 3 张")
        List<String> images,

        @NotNull(message = "contactPhone 必填")
        @Pattern(regexp = "^1[3-9]\\d{9}$", message = "contactPhone 必须是 11 位手机号")
        String contactPhone) {
}
