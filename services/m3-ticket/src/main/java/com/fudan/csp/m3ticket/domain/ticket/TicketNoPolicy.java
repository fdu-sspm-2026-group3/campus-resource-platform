package com.fudan.csp.m3ticket.domain.ticket;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 工单编号规则（契约 {@code TicketCreatedResponse.ticketNo}：形如 {@code T20261020001}）。
 *
 * <p>格式 = {@code T} + 8 位业务日期 + 至少 3 位当日流水。
 * 数据库侧 {@code ck_tickets_ticket_no_format} 只校验 {@code ^T[0-9]{11,}$}，
 * 更严格的"同日递增"语义由本类加仓储的取号查询共同保证。</p>
 *
 * <p>日期取业务时区（Asia/Shanghai），而不是 UTC —— 否则北京时间 00:00–08:00
 * 之间上报的工单会落到前一天的编号里。</p>
 */
public final class TicketNoPolicy {

    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 流水号在编号中的起始下标（跳过前缀 T 与 8 位日期）。 */
    public static final int SEQUENCE_OFFSET = 9;

    private TicketNoPolicy() {
    }

    /** 业务日期段，例如 {@code 20261106}。 */
    public static String dayOf(Instant instant) {
        return DAY.format(instant.atZone(BUSINESS_ZONE));
    }

    /** 由业务日期与当日流水拼出工单编号，流水不足 3 位左补 0。 */
    public static String format(String day, int sequence) {
        return "T" + day + String.format("%03d", sequence);
    }

    /** 从编号中取回当日流水；调用方需保证编号符合 {@code ^T\d{11,}$}。 */
    public static int sequenceOf(String ticketNo) {
        return Integer.parseInt(ticketNo.substring(SEQUENCE_OFFSET));
    }
}
