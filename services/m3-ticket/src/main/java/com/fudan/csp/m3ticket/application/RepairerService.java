package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import com.fudan.csp.m3ticket.domain.ManagementException;
import com.fudan.csp.m3ticket.domain.ticket.FaultCategory;
import com.fudan.csp.m3ticket.domain.ticket.TicketNotFoundException;
import com.fudan.csp.m3ticket.infrastructure.M3ManagementRepository;
import com.fudan.csp.m3ticket.infrastructure.M3ManagementRepository.Coverage;
import com.fudan.csp.m3ticket.infrastructure.TicketPermissionClient;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RepairerService {
    private final M3ManagementRepository repository;
    private final TicketPermissionClient identity;
    private final TicketQueryRepository tickets;
    private final RequestFingerprint fingerprints;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final String token;
    private final TicketAuditService audit;
    public RepairerService(M3ManagementRepository repository, TicketPermissionClient identity,
            TicketQueryRepository tickets, RequestFingerprint fingerprints, TransactionTemplate transactions,
            Clock clock, @Value("${m3.identity.service-token:}") String token, TicketAuditService audit) {
        this.repository = repository; this.identity = identity; this.tickets = tickets;
        this.fingerprints = fingerprints; this.transactions = transactions; this.clock = clock; this.token = token;
        this.audit = audit;
    }
    public List<Coverage> list() { return repository.coverages(); }

    public Coverage configure(long actor, long user, boolean enabled, List<String> categories,
            List<Long> rooms, String key, String trace) {
        if (user < 1 || categories == null || categories.isEmpty() || categories.size() > 8
                || rooms == null || rooms.isEmpty() || rooms.size() > 200
                || rooms.stream().anyMatch(id -> id == null || id < 1)
                || rooms.stream().distinct().count() != rooms.size()
                || categories.stream().distinct().count() != categories.size()) {
            throw new InvalidArgumentException("维修覆盖需要合法且不重复的类别和教室集合");
        }
        try { categories.forEach(FaultCategory::valueOf); }
        catch (RuntimeException invalid) { throw new InvalidArgumentException("故障类别不合法"); }
        var row = new Coverage(user, enabled, categories.stream().sorted().toList(), rooms.stream().sorted().toList());
        String fingerprint = fingerprints.of(repository.encode(java.util.Map.of("operation", "coverage", "coverage", row)));
        // Replays do not revalidate or overwrite a configuration that has since changed.
        var stored = repository.receipt(actor, key, fingerprint);
        if (stored.isPresent()) return repository.decode(stored.get().response(), Coverage.class);
        if (enabled) requireEligible(user, trace);
        return transactions.execute(status -> {
            repository.lockActor(actor);
            var replay = repository.receipt(actor, key, fingerprint);
            if (replay.isPresent()) return repository.decode(replay.get().response(), Coverage.class);
            repository.saveCoverage(row, clock.instant());
            long receipt = repository.saveReceipt(actor, key, fingerprint, row, clock.instant());
            audit.management(receipt, actor, "REPAIRER_CONFIGURED", "REPAIRER", String.valueOf(user),
                    java.util.Map.of("enabled", enabled, "categories", row.categories(), "roomIds", row.roomIds()), clock.instant());
            return row;
        });
    }
    public List<Coverage> candidates(long ticketId, String trace) {
        var ticket = tickets.findDetail(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        List<Coverage> candidates = new ArrayList<>();
        for (var row : repository.coverages()) {
            if (!row.enabled() || !row.categories().contains(ticket.category()) || !row.roomIds().contains(ticket.roomId())) continue;
            var decision = identity.authorizeSubject(token, row.userId(), "TICKET_REPAIR", trace);
            if (decision == TicketPermissionClient.Decision.ALLOW) candidates.add(row);
            else if (decision != TicketPermissionClient.Decision.DENY) unavailable();
        }
        return List.copyOf(candidates);
    }
    private void requireEligible(long user, String trace) {
        var decision = identity.authorizeSubject(token, user, "TICKET_REPAIR", trace);
        if (decision == TicketPermissionClient.Decision.DENY) {
            throw new ManagementException(ErrorCode.FORBIDDEN_MISSING_PERMISSION, 403, "维修主体当前没有 TICKET_REPAIR");
        }
        if (decision != TicketPermissionClient.Decision.ALLOW) unavailable();
    }
    private static void unavailable() {
        throw new ManagementException(ErrorCode.UPSTREAM_UNAVAILABLE, 503, "维修主体当前资格暂无法确认");
    }
}
