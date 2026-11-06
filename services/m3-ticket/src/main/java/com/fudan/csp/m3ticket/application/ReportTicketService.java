package com.fudan.csp.m3ticket.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.domain.ticket.FaultCategory;
import com.fudan.csp.m3ticket.domain.ticket.IdempotencyConflictException;
import com.fudan.csp.m3ticket.domain.ticket.ReportTicketCommand;
import com.fudan.csp.m3ticket.domain.ticket.ReportedTicket;
import com.fudan.csp.m3ticket.domain.ticket.TicketNoPolicy;
import com.fudan.csp.m3ticket.domain.ticket.TicketStatus;
import com.fudan.csp.m3ticket.infrastructure.TicketRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketRepository.StoredTicket;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 故障上报用例（REQ-M3-001）。
 *
 * <p>一个事务内完成三件事：取号、写工单、写首次 REPORT 流转日志。
 * 三者要么全成功要么全失败 —— 否则会出现"有工单但没有创建日志"的时间线缺口
 * （REQ-M3-009 要求按工单还原全部流转）。</p>
 *
 * <p>幂等（R-12）：同键同体返回首次结果且不产生副作用；同键不同体返回 409。
 * 幂等回执就是工单本身（见 {@code V2__ticket_report_idempotency.sql}）。</p>
 */
@Service
public class ReportTicketService {

    private final TicketRepository repository;
    private final ObjectMapper json;
    private final Clock clock;

    public ReportTicketService(TicketRepository repository, ObjectMapper json, Clock clock) {
        this.repository = repository;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public ReportedTicket report(ReportTicketCommand command, String idempotencyKey, String rawBody) {
        String fingerprint = fingerprintOf(rawBody);

        Optional<StoredTicket> existing = repository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), fingerprint, idempotencyKey);
        }

        Instant now = clock.instant();
        String day = TicketNoPolicy.dayOf(now);
        String ticketNo = repository.nextTicketNo(day, "T" + day);
        Optional<Long> insertedId =
                repository.insert(command, ticketNo, idempotencyKey, fingerprint, now);

        if (insertedId.isEmpty()) {
            // 并发下另一个同键请求先落地：唯一索引让本次插入变成空操作，按其指纹判定重放或冲突
            StoredTicket row = repository.findByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("幂等键冲突但回读不到工单"));
            return replay(row, fingerprint, idempotencyKey);
        }

        long ticketId = insertedId.get();
        repository.insertReportTransition(ticketId, command.reporterId(), now);
        return new ReportedTicket(ticketId, ticketNo, TicketStatus.REPORTED, command.roomId(),
                command.seatId(), command.category(), now, false);
    }

    private ReportedTicket replay(StoredTicket row, String fingerprint, String idempotencyKey) {
        if (!fingerprint.equals(row.requestFingerprint())) {
            throw new IdempotencyConflictException(idempotencyKey, row.ticketNo());
        }
        return new ReportedTicket(row.id(), row.ticketNo(), TicketStatus.valueOf(row.status()),
                row.roomId(), row.seatId(), FaultCategory.valueOf(row.category()),
                row.createdAt(), true);
    }

    /**
     * 请求体指纹：解析后按字段名递归排序再序列化，取 SHA-256。
     *
     * <p>直接哈希原始字节会把"同样的语义、不同的字段顺序"判成不同体，
     * 让客户端换个序列化器就撞上 409。</p>
     */
    private String fingerprintOf(String rawBody) {
        try {
            Object parsed = json.readValue(rawBody, Object.class);
            byte[] canonical = json.writeValueAsBytes(canonicalize(parsed));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算请求体指纹", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, nested) -> sorted.put(String.valueOf(key), canonicalize(nested)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> ordered = new ArrayList<>(list.size());
            list.forEach(item -> ordered.add(canonicalize(item)));
            return ordered;
        }
        return value;
    }
}
