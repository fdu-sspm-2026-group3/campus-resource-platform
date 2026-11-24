package com.fudan.csp.m3ticket.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 评价请求体（契约 {@code RatingRequest}）。
 *
 * <p>{@code score} 用 {@code Integer} 而不是 {@code int}：字段缺失要报"评分必填"，
 * 而不是被自动装箱成 0 之后报一个"必须在 1~5 之间"的误导性消息。</p>
 */
public record RatingRequest(
        @NotNull(message = "评分必填")
        @Min(value = 1, message = "评分必须在 1~5 之间")
        @Max(value = 5, message = "评分必须在 1~5 之间")
        Integer score,

        @Size(max = 500, message = "评价内容最长 500 字")
        String comment) {
}
