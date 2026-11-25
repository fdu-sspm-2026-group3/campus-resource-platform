package com.fudan.csp.m3ticket.domain.ticket;

import java.util.Map;

/**
 * 通知外发端口（REQ-X-010）。
 *
 * <p>只暴露"发一条按模板渲染的通知"这一件事：模板内容、渠道、用户偏好都在
 * d-notify 侧，M3 不该关心。M3 只需要保证<b>哪个业务事实、发给谁、带哪些变量</b>。</p>
 *
 * <p>失败一律抛 {@link DownstreamUnavailableException}，由调用方落 outbox 补偿 ——
 * 通知失败不能回滚工单状态（R-33：通知是旁路，不是业务前置条件）。</p>
 */
public interface NotifyPort {

    /**
     * 发一条通知。
     *
     * @param bizKey       业务幂等键，同时作为 d-notify 的 {@code Idempotency-Key} 与
     *                     {@code bizKey}（契约要求两者相等，REQ-D-012）
     * @param templateCode d-notify 已登记的模板码（docs/02 §5.3）
     * @param recipientId  收件人用户 ID
     * @param variables    模板变量；必须覆盖模板声明的全部变量，否则会被拒绝
     */
    void send(String bizKey, String templateCode, long recipientId, Map<String, String> variables);
}
