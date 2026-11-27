package com.fudan.csp.m3ticket.infrastructure;

import java.sql.Array;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 工单查询（列表 / 详情 / 时间线），对应契约 {@code listTickets} / {@code getTicket} /
 * {@code getTicketTimeline} 三个只读操作。
 *
 * <p>与写侧仓储分开：查询要拼动态筛选条件、要按角色加可见范围，
 * 混进写侧会让"这条 SQL 到底会不会改数据"变得需要逐行确认。</p>
 *
 * <p><b>可见范围在 SQL 里收口</b>，不由调用方传参决定：契约 {@code listTickets}
 * 写明"服务端强制，不接受前端传入的越权过滤"。因此 {@code assigneeId} /
 * {@code reporterId} 这类筛选只在管理员视角生效，普通用户始终叠加自己的范围条件。</p>
 */
@Repository
public class TicketQueryRepository {

    private final NamedParameterJdbcTemplate named;

    public TicketQueryRepository(NamedParameterJdbcTemplate named) {
        this.named = named;
    }

    /**
     * 分页查询。
     *
     * @param viewerId    当前用户，非管理员时用于收口
     * @param admin       是否管理员视角（可看全部、可用 assigneeId/reporterId 筛选）
     * @param statuses    状态筛选，空表示不限
     * @param category    类别筛选，null 表示不限
     * @param assigneeId  处理人筛选（仅管理员生效）
     * @param reporterId  上报人筛选（仅管理员生效）
     * @param from        创建时间下界（含）
     * @param to          创建时间上界（不含）
     * @param limit       页大小，已由服务层校验在 1~100
     */
    public Page list(long viewerId, boolean admin, List<String> statuses, String category,
            Long assigneeId, Long reporterId, Instant from, Instant to, long offset, int limit) {
        return list(viewerId, admin, statuses, category, assigneeId, reporterId, from, to, offset, limit, "related");
    }
    public Page list(long viewerId, boolean admin, List<String> statuses, String category,
            Long assigneeId, Long reporterId, Instant from, Instant to, long offset, int limit, String ownScope) {

        StringBuilder where = new StringBuilder(" WHERE deleted_at IS NULL");
        MapSqlParameterSource params = new MapSqlParameterSource();
        if (!"related".equals(ownScope)) {
            where.append(" AND ").append("assigned".equals(ownScope) ? "assignee_id" : "reporter_id").append(" = :viewerId");
            params.addValue("viewerId",viewerId);
        }

        if (!admin) {
            // 上报人看自己报的，维修人员看派给自己的：一个 OR 覆盖两种角色，
            // 比"先判角色再选分支"少一次身份查询，也不会因为角色缺失而漏掉自己的单
            where.append(" AND (reporter_id = :viewerId OR assignee_id = :viewerId)");
            params.addValue("viewerId", viewerId);
        }
        if (statuses != null && !statuses.isEmpty()) {
            where.append(" AND status IN (:statuses)");
            params.addValue("statuses", statuses);
        }
        if (category != null && !category.isBlank()) {
            where.append(" AND category = :category");
            params.addValue("category", category);
        }
        if (admin && assigneeId != null) {
            where.append(" AND assignee_id = :assigneeId");
            params.addValue("assigneeId", assigneeId);
        }
        if (admin && reporterId != null) {
            where.append(" AND reporter_id = :reporterId");
            params.addValue("reporterId", reporterId);
        }
        if (from != null) {
            where.append(" AND created_at >= :from");
            params.addValue("from", from.atOffset(java.time.ZoneOffset.UTC));
        }
        if (to != null) {
            where.append(" AND created_at < :to");
            params.addValue("to", to.atOffset(java.time.ZoneOffset.UTC));
        }

        RowMapper<SummaryRow> mapper = (rs, index) -> new SummaryRow(
                rs.getLong("id"),
                rs.getString("ticket_no"),
                rs.getString("status"),
                rs.getLong("room_id"),
                rs.getObject("seat_id", Long.class),
                rs.getString("category"),
                rs.getString("description"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

        MapSqlParameterSource pageParams = new MapSqlParameterSource(params.getValues())
                .addValue("limit", limit)
                .addValue("offset", offset);
        List<SummaryRow> items = named.query(
                "SELECT id, ticket_no, status, room_id, seat_id, category, description,"
                        + " created_at, updated_at FROM tickets" + where
                        + " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset",
                pageParams, mapper);

        Long total = named.queryForObject("SELECT count(*) FROM tickets" + where, params, Long.class);
        return new Page(items, total == null ? 0L : total);
    }

    /** 详情：相关方可见性由服务层判定，这里只取一行。 */
    public Optional<DetailRow> findDetail(long ticketId) {
        RowMapper<DetailRow> mapper = (rs, index) -> new DetailRow(
                rs.getLong("id"),
                rs.getString("ticket_no"),
                rs.getString("status"),
                rs.getLong("room_id"),
                rs.getObject("seat_id", Long.class),
                rs.getString("category"),
                rs.getString("description"),
                strings(rs.getArray("images")),
                rs.getLong("reporter_id"),
                rs.getString("contact_phone"),
                rs.getObject("assignee_id", Long.class),
                rs.getString("repair_note"),
                rs.getBoolean("room_block_active"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("dispatched_at", OffsetDateTime.class)),
                toInstant(rs.getObject("started_at", OffsetDateTime.class)),
                toInstant(rs.getObject("completed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("accepted_at", OffsetDateTime.class)),
                toInstant(rs.getObject("cancelled_at", OffsetDateTime.class)));
        List<DetailRow> rows = named.query(
                "SELECT id, ticket_no, status, room_id, seat_id, category, description, images,"
                        + " reporter_id, contact_phone, assignee_id, repair_note, room_block_active,"
                        + " created_at, dispatched_at, started_at, completed_at, accepted_at, cancelled_at"
                        + " FROM tickets WHERE id = :id AND deleted_at IS NULL",
                new MapSqlParameterSource("id", ticketId), mapper);
        return rows.stream().findFirst();
    }

    /** 时间线：按发生顺序返回全部流转记录（REQ-M3-009）。 */
    public List<TimelineRow> timeline(long ticketId) {
        RowMapper<TimelineRow> mapper = (rs, index) -> new TimelineRow(
                toInstant(rs.getObject("occurred_at", OffsetDateTime.class)),
                rs.getString("from_status"),
                rs.getString("to_status"),
                rs.getString("action"),
                rs.getString("source"),
                rs.getObject("operator_id", Long.class),
                rs.getString("note"));
        return named.query(
                "SELECT occurred_at, from_status, to_status, action, source, operator_id, note"
                        + " FROM ticket_transitions WHERE ticket_id = :id ORDER BY occurred_at, id",
                new MapSqlParameterSource("id", ticketId), mapper);
    }

    private static List<String> strings(Array array) {
        try {
            if (array == null) {
                return List.of();
            }
            String[] values = (String[]) array.getArray();
            return values == null ? List.of() : new ArrayList<>(List.of(values));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("无法读取 images 数组", e);
        }
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    /** 列表项。 */
    public record SummaryRow(long ticketId, String ticketNo, String status, long roomId, Long seatId,
            String category, String description, Instant createdAt, Instant updatedAt) {
    }

    /** 详情行。 */
    public record DetailRow(long ticketId, String ticketNo, String status, long roomId, Long seatId,
            String category, String description, List<String> images, long reporterId, String contactPhone,
            Long assigneeId, String repairNote, boolean roomBlockActive, Instant createdAt,
            Instant dispatchedAt, Instant startedAt, Instant completedAt, Instant acceptedAt,
            Instant cancelledAt) {
    }

    /** 时间线记录。 */
    public record TimelineRow(Instant occurredAt, String fromStatus, String toStatus, String action,
            String source, Long operatorId, String note) {
    }

    /** 一页结果。 */
    public record Page(List<SummaryRow> items, long total) {
    }
}
