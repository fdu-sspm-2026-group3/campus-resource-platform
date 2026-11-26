package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;

/** 已完成输入和身份校验的申请意图；HTTP 编排负责从可信主体填写 applicantId。 */
public record SubmissionCommand(long applicantId, String idempotencyKey, long roomId,
        LocalDate date, OffsetDateTime timeFrom, OffsetDateTime timeTo, String purpose,
        int expectedAttendees, String contactPhone) {
    public String fingerprint(ObjectMapper json) {
        try {
            // 固定字段顺序且包含联系方式，避免 JSON 属性顺序影响重放或漏检异体请求。
            String canonical = json.writeValueAsString(List.of(roomId, date.toString(), timeFrom.toString(),
                    timeTo.toString(), purpose, expectedAttendees, contactPhone));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法生成申请摘要");
        }
    }

    @Override
    public String toString() { return "SubmissionCommand[redacted]"; }
}
