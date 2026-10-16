package com.fudan.csp.didentity;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 骨架冒烟测试：验证「从空库启动 → Flyway 迁移执行 → 应用上下文可用」。
 *
 * <p>对应 REQ-P-022（从空库到最新版本可一次性重放）。</p>
 *
 * <p>硬性约定：</p>
 * <ul>
 *   <li>必须用 Testcontainers 起真实 PostgreSQL，<b>禁止 H2</b>（AGENTS.md R-18）</li>
 *   <li>测试方法名必须含需求编号 <code>req_xxx_nnn_*</code>（AGENTS.md R-19）</li>
 *   <li>时间相关逻辑必须注入 {@code Clock}（AGENTS.md R-21）</li>
 * </ul>
 */
@SpringBootTest
@Testcontainers
class DIdentityApplicationTests {

    @Autowired
    private ApplicationContext context;

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void req_p_022_contextLoadsFromEmptyDatabase() {
        // 上下文能起来即说明 Flyway 在空库上成功执行了迁移
        assertNotNull(context, "Application context should load");
    }
}
