package com.fudan.csp.dnotify.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.fudan.csp.dnotify.domain.MessageStatus;
import jakarta.persistence.LockModeType;

/**
 * 通知消息仓储。
 */
public interface NotifyMessageRepository extends JpaRepository<NotifyMessageEntity, Long> {

    Optional<NotifyMessageEntity> findByMessageId(String messageId);

    /** Cancellation must decide using the state committed by any active dispatcher. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from NotifyMessageEntity m where m.messageId = :messageId")
    Optional<NotifyMessageEntity> findForUpdateByMessageId(@Param("messageId") String messageId);

    Optional<NotifyMessageEntity> findByBizKey(String bizKey);

    /** 调度器扫描：到点且仍为 SCHEDULED 的消息（REQ-D-015）。 */
    @Query(value = """
            SELECT * FROM notify_message
            WHERE status = :#{#status.name()} AND scheduled_at <= :now
            ORDER BY scheduled_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<NotifyMessageEntity> findTop100ByStatusAndScheduledAtLessThanEqualOrderByScheduledAtAsc(
            @Param("status") MessageStatus status, @Param("now") Instant now);

    /**
     * 重试扫描：到点且仍在重试队列中的失败消息（REQ-D-017 / GAP-021）。
     *
     * <p>{@code nextRetryAt} 为空的 FAILED 消息不会命中——
     * 那表示重试次数已耗尽、需要人工介入，后台不得再自动捞起。</p>
     */
    @Query(value = """
            SELECT * FROM notify_message
            WHERE status = :#{#status.name()} AND next_retry_at <= :now
            ORDER BY next_retry_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<NotifyMessageEntity> findTop100ByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(
            @Param("status") MessageStatus status, @Param("now") Instant now);

    /**
     * 多条件查询（REQ-D-016）。用原生 SQL 是因为需要查询 recipients 这个 JSONB 数组。
     * 参数全部显式 CAST，避免 PostgreSQL 在 NULL 参数时无法推断类型。
     */
    @Query(value = """
            SELECT * FROM notify_message m
            WHERE (CAST(:bizKey AS text) IS NULL OR m.biz_key = CAST(:bizKey AS text))
              AND (CAST(:sourceService AS text) IS NULL OR m.source_service = CAST(:sourceService AS text))
              AND (CAST(:status AS text) IS NULL OR m.status = CAST(:status AS text))
              AND (CAST(:channel AS text) IS NULL OR m.channel = CAST(:channel AS text))
              AND (CAST(:recipientUserId AS bigint) IS NULL
                   OR m.recipients @> jsonb_build_array(
                          jsonb_build_object('userId', CAST(:recipientUserId AS bigint))))
            ORDER BY m.created_at DESC
            """,
            countQuery = """
            SELECT count(*) FROM notify_message m
            WHERE (CAST(:bizKey AS text) IS NULL OR m.biz_key = CAST(:bizKey AS text))
              AND (CAST(:sourceService AS text) IS NULL OR m.source_service = CAST(:sourceService AS text))
              AND (CAST(:status AS text) IS NULL OR m.status = CAST(:status AS text))
              AND (CAST(:channel AS text) IS NULL OR m.channel = CAST(:channel AS text))
              AND (CAST(:recipientUserId AS bigint) IS NULL
                   OR m.recipients @> jsonb_build_array(
                          jsonb_build_object('userId', CAST(:recipientUserId AS bigint))))
            """,
            nativeQuery = true)
    Page<NotifyMessageEntity> search(@Param("bizKey") String bizKey,
                                     @Param("status") String status,
                                     @Param("channel") String channel,
                                     @Param("recipientUserId") Long recipientUserId,
                                     @Param("sourceService") String sourceService,
                                     Pageable pageable);
}
