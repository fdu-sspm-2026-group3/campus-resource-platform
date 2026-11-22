package com.fudan.csp.m3ticket.domain.ticket;

/**
 * 对 M1 的写回调用失败（超时 / 5xx / 服务身份未配置）。
 *
 * <p><b>不继承 {@code TicketException}</b>：它不该直接变成 HTTP 响应。契约要求
 * 本地状态已经提交成功时返回 {@code 202 DOWNSTREAM_SYNC_PENDING}，
 * 由应用层捕获本异常并写 outbox，而不是把 M1 的故障当成 m3 的错误抛给调用方。</p>
 */
public class DownstreamUnavailableException extends RuntimeException {

    public DownstreamUnavailableException(String message) {
        super(message);
    }

    public DownstreamUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
