package com.fudan.csp.m3ticket.application;

import com.fudan.csp.m3ticket.domain.InvalidArgumentException;
import com.fudan.csp.m3ticket.domain.ticket.TicketAccessDeniedException;
import com.fudan.csp.m3ticket.domain.ticket.TicketNotFoundException;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.DetailRow;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.Page;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.SummaryRow;
import com.fudan.csp.m3ticket.infrastructure.TicketQueryRepository.TimelineRow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 工单查询用例：列表、详情、时间线（REQ-M3-009 / 010）。
 *
 * <p>三件事都在这一层收口，而不是散在控制器里：</p>
 * <ul>
 *   <li><b>可见范围</b>：列表按角色裁剪，详情与时间线要求"相关方"</li>
 *   <li><b>脱敏</b>：联系方式按 R-07 转成 {@code 138****0000}，原文不出库</li>
 *   <li><b>管理员判定</b>：仅认令牌里已签发的权限码，不认请求参数 ——
 *       否则任何人加个 {@code ?assigneeId=} 就能看到别人的工单</li>
 * </ul>
 *
 * <p>管理员当前靠 {@code permissions} 声明里的 {@code TICKET_MANAGE} 识别。
 * 该码尚未在 d-identity 登记（GAP-003 / docs/16 §5.1），因此<b>还没有人</b>是管理员：
 * 所有用户都只看到与自己相关的工单。这是有意选择的最小暴露 ——
 * 在权限码落地前放宽，等于把越权口子写进代码。</p>
 */
@Service
public class TicketQueryService {

    /** 管理员能力码：需 G2 在 d-identity 登记后才可能出现在令牌里。 */
    public static final String ADMIN_PERMISSION = "TICKET_MANAGE";

    private final TicketQueryRepository repository;
    private final com.fudan.csp.m3ticket.infrastructure.TicketRatingRepository ratings;

    public TicketQueryService(TicketQueryRepository repository, com.fudan.csp.m3ticket.infrastructure.TicketRatingRepository ratings) {
        this.repository = repository;
        this.ratings = ratings;
    }

    @Transactional(readOnly = true)
    public PageView list(long viewerId, boolean admin, List<String> statuses, String category,
            Long assigneeId, Long reporterId, Instant from, Instant to, int page, int size) {
        if (page < 0) {
            throw new InvalidArgumentException("page 必须大于等于 0", Map.of("field", "page"));
        }
        if (size < 1 || size > 100) {
            throw new InvalidArgumentException("size 必须在 1～100 之间", Map.of("field", "size"));
        }
        Page result = repository.list(viewerId, admin, statuses, category, assigneeId, reporterId,
                from, to, (long) page * size, size);
        return new PageView(result.items(), page, size, result.total());
    }

    @Transactional(readOnly = true)
    public DetailView detail(long ticketId, long viewerId, boolean admin) {
        DetailRow row = repository.findDetail(ticketId)
                .orElseThrow(() -> new TicketNotFoundException(ticketId));
        if (!admin && row.reporterId() != viewerId
                && (row.assigneeId() == null || row.assigneeId() != viewerId)) {
            throw new TicketAccessDeniedException(ticketId, viewerId);
        }
        return new DetailView(row, maskPhone(row.contactPhone()), ratings.findByTicket(ticketId).orElse(null));
    }

    @Transactional(readOnly = true)
    public TimelineView timeline(long ticketId, long viewerId, boolean admin) {
        DetailRow row = repository.findDetail(ticketId)
                .orElseThrow(() -> new TicketNotFoundException(ticketId));
        if (!admin && row.reporterId() != viewerId
                && (row.assigneeId() == null || row.assigneeId() != viewerId)) {
            throw new TicketAccessDeniedException(ticketId, viewerId);
        }
        return new TimelineView(row.ticketId(), row.ticketNo(), row.status(), repository.timeline(ticketId));
    }

    /**
     * 联系方式脱敏（R-07）：保留前 3 位与后 4 位。
     *
     * <p>长度不足 7 位时整体打码，而不是"原样返回" —— 短号码一样是个人数据。</p>
     */
    static String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }
        if (phone.length() < 7) {
            return "****";
        }
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    /** 列表一页。 */
    public record PageView(List<SummaryRow> items, int page, int size, long total) {
    }

    /** 详情；{@code maskedPhone} 是唯一对外可见的联系方式形式。 */
    public record DetailView(DetailRow row, String maskedPhone,
            com.fudan.csp.m3ticket.infrastructure.TicketRatingRepository.StoredRating rating) {
    }

    /** 时间线。 */
    public record TimelineView(long ticketId, String ticketNo, String status, List<TimelineRow> records) {
    }
}
