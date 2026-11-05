package com.fudan.csp.dspace;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * G1-05：示例教室与座位种子（R__seed_space.sql）。
 *
 * <p>依据 REQ-D-007/008/009/010、REQ-P-022/023 与 AGENTS.md R-04。
 * 真实 PostgreSQL（R-18），不 mock；种子随 Flyway 在空库上自动应用，
 * 因此本测试同时证明"开箱即有可搜索数据"这一前提成立。</p>
 */
@SpringBootTest
@Testcontainers
@Transactional
class SpaceSeedTest {

    private static final String SEED = "db/migration/R__seed_space.sql";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired JdbcTemplate jdbc;

    @Test
    void req_d_007_seedProvidesSearchableCampusAndDepartmentRooms() {
        List<Map<String, Object>> rooms = jdbc.queryForList(
                "SELECT name, location, department_id, capacity, floor, visibility, active, deleted_at "
                        + "FROM room ORDER BY name");

        assertThat(rooms).as("种子必须提供示例教室，否则前端与 M1 无数据可搜").isNotEmpty();

        // 至少一间校级自习室：M1 的可见性判定依赖 visibility=CAMPUS
        assertThat(rooms).anySatisfy(r -> {
            assertThat(r.get("visibility")).isEqualTo("CAMPUS");
            assertThat(r.get("active")).isEqualTo(true);
            assertThat(r.get("deleted_at")).isNull();
        });
        // 至少一间院系专属自习室：REQ-M1-001 要求只对本院系开放
        assertThat(rooms).anySatisfy(r -> assertThat(r.get("visibility")).isEqualTo("DEPARTMENT"));

        // 楼层必须显式给出：M1 搜索在 floor 为空时返回 503，不从 location 猜测（GAP-034）
        assertThat(rooms).allSatisfy(r -> assertThat(r.get("floor")).as("种子教室必须有真实楼层")
                .isNotNull());
        assertThat(rooms).allSatisfy(r -> assertThat((Integer) r.get("capacity")).isPositive());
    }

    @Test
    void req_d_009_seedProvidesSeatsWithSocketMarkers() {
        List<String> sockets = jdbc.queryForList(
                "SELECT power_socket_type FROM seat WHERE deleted_at IS NULL", String.class);

        assertThat(sockets).as("种子必须提供座位").isNotEmpty();
        // REQ-D-009 / REQ-M1-012：三种标记都要有，否则前端的插座筛选没有可验证的样本
        assertThat(sockets).contains("FIXED", "RAIL", "NONE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat WHERE deleted_at IS NULL",
                Integer.class)).isGreaterThanOrEqualTo(6);
    }

    @Test
    void req_d_010_seedProvidesWeeklyOpenWindowsForEveryDay() {
        Integer roomsWithWindows = jdbc.queryForObject(
                "SELECT count(DISTINCT room_id) FROM room_weekly_open_window WHERE deleted_at IS NULL",
                Integer.class);
        Integer liveRooms = jdbc.queryForObject(
                "SELECT count(*) FROM room WHERE deleted_at IS NULL", Integer.class);

        assertThat(roomsWithWindows).as("每间种子教室都要有开放时段，否则预约必然 409 SEAT_OUT_OF_OPEN_WINDOW")
                .isEqualTo(liveRooms);

        // 7 天都要开放：否则演示时挑到的日期可能正好关门
        Integer days = jdbc.queryForObject("SELECT count(DISTINCT day_of_week) "
                + "FROM room_weekly_open_window WHERE deleted_at IS NULL", Integer.class);
        assertThat(days).isEqualTo(7);
    }

    @Test
    void req_p_023_seedIsIdempotentWhenReplayed() {
        int rooms = count("room");
        int seats = count("seat");
        int windows = count("room_weekly_open_window");

        // 模拟迁移重复执行（R__ 是可重复迁移，Flyway 在 checksum 变化时会重放）
        replay(SEED);
        replay(SEED);

        assertThat(count("room")).as("重复执行不得产生重复教室").isEqualTo(rooms);
        assertThat(count("seat")).as("重复执行不得产生重复座位").isEqualTo(seats);
        assertThat(count("room_weekly_open_window")).as("重复执行不得产生重复开放时段").isEqualTo(windows);
    }

    @Test
    void req_p_023_seedDoesNotOverwriteBusinessChanges() throws Exception {
        long roomId = jdbc.queryForObject("SELECT id FROM room WHERE visibility = 'DEPARTMENT' LIMIT 1",
                Long.class);
        // 管理员把示例教室停用并改了容量
        jdbc.update("UPDATE room SET active = FALSE, capacity = 999 WHERE id = ?", roomId);

        replay(SEED);

        Map<String, Object> after = jdbc.queryForMap(
                "SELECT active, capacity FROM room WHERE id = ?", roomId);
        assertThat(after.get("active")).as("种子不得把管理员停用的教室重新启用").isEqualTo(false);
        assertThat(after.get("capacity")).as("种子不得覆盖管理员修改过的容量").isEqualTo(999);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /**
     * 重放种子脚本，模拟 Flyway 的 repeatable migration 行为。
     *
     * <p>必须显式指定 UTF-8：{@code ScriptUtils} 默认用 JVM 平台编码（Windows 中文环境是 GBK），
     * 会把脚本里的中文读成乱码，导致 {@code NOT EXISTS} 匹配不上而重复插入——
     * 那是测试的编码缺陷，不是种子不幂等。Flyway 自身固定按 UTF-8 解析脚本。</p>
     */
    private void replay(String script) {
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            ScriptUtils.executeSqlScript(connection,
                    new EncodedResource(new ClassPathResource(script), StandardCharsets.UTF_8));
            return null;
        });
    }
}
