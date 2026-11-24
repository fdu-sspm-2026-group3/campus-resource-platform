package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.Size;

/**
 * 取消请求体（契约 {@code CancelRequest}，整个可选）。
 *
 * <p>取消原因不是必填项：上报人在派单前撤销常常只是"点错了"，
 * 强制填理由会让时间线上堆满无意义的占位字符。</p>
 */
public record CancelRequest(
        @Size(max = 500, message = "reason 最长 500 字")
        String reason) {
}
