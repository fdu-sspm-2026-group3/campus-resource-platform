package com.fudan.csp.m2room.application;

import com.fudan.csp.m2room.infrastructure.RoomAvailabilityClient;
import com.fudan.csp.m2room.infrastructure.SubmissionReferenceClient;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** REQ-M2-002/006：认证及实时提交权限由前置过滤器验证，外部校验不占用本地写事务。 */
@Service
public class RoomBookingSubmissionService {
    private final SubmissionReferenceClient references;
    private final RoomAvailabilityClient availability;
    private final SubmissionTransactions transactions;
    private final ZoneId campusZone;

    public RoomBookingSubmissionService(SubmissionReferenceClient references, RoomAvailabilityClient availability,
            SubmissionTransactions transactions, @Value("${spring.jackson.time-zone}") String campusZone) {
        this.references = references;
        this.availability = availability;
        this.transactions = transactions;
        this.campusZone = ZoneId.of(campusZone);
    }

    public SubmissionTransactions.Result submit(SubmissionCommand command, String applicantToken, String traceId) {
        validate(command);
        var saved = transactions.replay(command);
        if (saved.isPresent()) return saved.get();
        try {
            references.readRoom(command.roomId(), applicantToken, traceId);
            var config = references.readDuration(command.roomId(), applicantToken, traceId);
            if (Duration.between(command.timeFrom().toInstant(), command.timeTo().toInstant())
                    .compareTo(Duration.ofMinutes(config.maxBookingMinutes())) > 0) throw new SubmissionInputException();
            transactions.requireConfiguredFlow(command.roomId());
            availability.requireBookable(command.roomId(), command.timeFrom(), command.timeTo(), traceId);
            return transactions.create(command, config, traceId);
        } catch (SubmissionReadException | SubmissionConflictException | SubmissionInputException failure) {
            // 另一并发请求可能在本次外部校验期间已提交；成功回执优先于新的配置/依赖故障。
            return transactions.replay(command).orElseThrow(() -> failure);
        }
    }

    private void validate(SubmissionCommand command) {
        if (command.idempotencyKey() == null || command.idempotencyKey().isBlank()
                || blankText(command.purpose()) || blankText(command.contactPhone())) throw new SubmissionInputException();
        var from = command.timeFrom().atZoneSameInstant(campusZone);
        var to = command.timeTo().atZoneSameInstant(campusZone);
        if (!onHour(from) || !onHour(to) || !from.toInstant().isBefore(to.toInstant())
                || !command.date().equals(from.toLocalDate())) throw new SubmissionInputException();
    }

    private static boolean onHour(ZonedDateTime time) {
        return time.getMinute() == 0 && time.getSecond() == 0 && time.getNano() == 0;
    }

    private static boolean blankText(String value) {
        return value.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0xfeff);
    }
}
