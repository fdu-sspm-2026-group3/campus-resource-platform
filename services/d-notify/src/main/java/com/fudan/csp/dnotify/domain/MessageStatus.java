package com.fudan.csp.dnotify.domain;

/**
 * 消息状态（契约 components.schemas.MessageStatus）。
 */
public enum MessageStatus {
    /** 已排期，等待到点投递（REQ-D-015） */
    SCHEDULED,
    /** 已投递成功 */
    SENT,
    /** 投递失败，已进入重试队列；调用方不应回滚业务（REQ-D-017） */
    FAILED,
    /** 未发送即被取消（REQ-D-015） */
    CANCELLED
}
