package com.fudan.csp.dnotify.application;

import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Component;

/**
 * 投递失败的退避策略（REQ-D-017 / GAP-021）。
 *
 * <p><b>为什么退避而不是立刻重试</b>：渠道故障通常是外部依赖（SMTP 连不上、
 * 微信接口限流）或配置错误，几毫秒内重试只会把同一个失败重复 5 次，
 * 既救不回来，又在对方恢复的瞬间打出 5 倍的请求量。
 * 拉长间隔让"临时抖动"有机会自愈，"持续性故障"也不会被反复冲击。</p>
 *
 * <p>间隔按 5 倍递增：30s → 2min → 10min → 30min → 2h。
 * 上限 5 次重投，加上首次投递共 6 次尝试，覆盖约 2.7 小时的窗口——
 * 足以跨越常见的渠道维护窗口，又不会让一条彻底发不出去的消息
 * 无限期占着队列、让管理端误以为"还在恢复中"。</p>
 *
 * <p>为什么不用配置项：退避曲线是本服务的内部实现细节，
 * 调用方只依赖契约里的 {@code nextRetryAt}（有值=会恢复，无值=需人工）。
 * 把它做成配置会让"同一个部署为什么行为不同"变得难以排查，
 * 而真正可配置的是是否需要重试（见 {@code notify.retry.enabled}）。</p>
 */
@Component
public class RetryPolicy {

    /** 最多重投次数（不含首次投递）。 */
    public static final int MAX_RETRIES = 5;

    /** 第 n 次重投前的等待时长；n 从 1 开始。 */
    private static final Duration[] BACKOFF = {
            Duration.ofSeconds(30),
            Duration.ofMinutes(2),
            Duration.ofMinutes(10),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
    };

    /**
     * 计算下一次重试时刻。
     *
     * @param attemptCount 已尝试次数（含首次投递）
     * @param now          当前时刻，来自注入的 {@code Clock}（R-21）
     * @return 下次重试时刻；重试次数已耗尽时返回 {@code null}，
     *         表示不再自动恢复、需要人工介入
     */
    public Instant nextAttempt(int attemptCount, Instant now) {
        // attemptCount=1 表示首次刚失败，对应 BACKOFF[0]
        int index = attemptCount - 1;
        if (index < 0) {
            index = 0;
        }
        if (index >= BACKOFF.length) {
            return null;
        }
        return now.plus(BACKOFF[index]);
    }

    /** 该次失败之后，是否还值得重试。 */
    public boolean shouldRetry(int attemptCount) {
        return nextAttempt(attemptCount, Instant.EPOCH) != null;
    }
}
