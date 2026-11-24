package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 派单 / 改派请求体（契约 {@code DispatchRequest}，{@code additionalProperties: false}）。
 *
 * <p>字段名与契约逐字一致；未知字段由 {@code fail-on-unknown-properties} 拒绝，
 * 不在这里手工白名单 —— 否则契约新增字段时会出现"契约收了、服务拒了"。</p>
 *
 * @param assigneeId 维修人员用户 ID，契约 {@code minimum: 1}
 * @param note       派单备注，契约 {@code maxLength: 500}
 * @param reassign   是否改派，契约默认 {@code false}
 */
public record DispatchTicketRequest(
        @NotNull(message = "assigneeId 必填")
        @Min(value = 1, message = "assigneeId 必须为正整数")
        Long assigneeId,

        @Size(max = 500, message = "note 最长 500 字")
        String note,

        Boolean reassign) {

    /** 契约 {@code default: false}：缺省视为首次派单，而不是改派。 */
    public boolean reassignRequested() {
        return Boolean.TRUE.equals(reassign);
    }
}
