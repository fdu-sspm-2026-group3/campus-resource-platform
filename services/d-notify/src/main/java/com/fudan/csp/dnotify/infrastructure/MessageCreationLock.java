package com.fudan.csp.dnotify.infrastructure;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class MessageCreationLock {
    private final JdbcTemplate jdbc;

    public MessageCreationLock(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void acquire(String bizKey) {
        // 行尚不存在时也要协调同键创建；事务结束自动释放，跨实例有效。
        // 哈希碰撞只会额外串行等待，唯一键及完整指纹仍独立校验请求。
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                (rs, row) -> null, bizKey);
    }
}
