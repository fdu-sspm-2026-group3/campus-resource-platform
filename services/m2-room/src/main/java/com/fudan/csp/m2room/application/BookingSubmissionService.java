package com.fudan.csp.m2room.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m2room.infrastructure.BookingSubmissionRepository.Receipt;
import com.fudan.csp.m2room.infrastructure.SubmissionChecksClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

@Service
public class BookingSubmissionService {
    private final BookingSubmissionWriter writer;
    private final SubmissionChecksClient checks;
    private final ObjectMapper json;
    private final ApprovalRuleSelector selector;

    public BookingSubmissionService(BookingSubmissionWriter writer, SubmissionChecksClient checks, ObjectMapper json,
            ApprovalRuleSelector selector) {
        this.writer = writer; this.checks = checks; this.json = json; this.selector = selector;
    }

    /** Authorization filter executes before this service, including successful receipt replay. */
    public Receipt submit(long applicant, String userToken, String key, JsonNode body, String trace) {
        if (key == null || key.isBlank()) throw BookingFailure.invalid();
        BookingRequest request = BookingRequest.parse(body);
        String hash = hash(body);
        var prior = writer.replay(applicant, key, hash);
        if (prior.isPresent()) return prior.get();
        var room = checks.room(request.roomId(), userToken, trace);
        var config = checks.duration(request.roomId(), userToken, trace);
        request.requireDuration(config.minutes());
        selector.select(request, room);
        checks.availability(request, trace);
        return writer.create(applicant, key, hash, request, config, room, trace);
    }

    private String hash(JsonNode body) {
        // Field order is not request intent; all scalar values and types remain significant.
        var ordered = new TreeMap<String, JsonNode>();
        body.fields().forEachRemaining(entry -> ordered.put(entry.getKey(), entry.getValue()));
        try {
            byte[] bytes = json.valueToTree(ordered).toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
