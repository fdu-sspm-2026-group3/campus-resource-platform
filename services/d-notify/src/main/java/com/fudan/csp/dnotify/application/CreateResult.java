package com.fudan.csp.dnotify.application;

/**
 * 创建通知的结果。
 *
 * @param view          消息视图
 * @param idempotentHit true 表示命中已有 bizKey（应返回 200），
 *                      false 表示新建（应返回 202）
 */
public record CreateResult(MessageView view, boolean idempotentHit) {
}
