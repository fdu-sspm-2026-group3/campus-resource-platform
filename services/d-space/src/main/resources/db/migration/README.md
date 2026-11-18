# Flyway 迁移脚本

## 命名规则（AGENTS.md R-01 ~ R-04）

| 前缀 | 用途 | 示例 |
|---|---|---|
| `V<n>__<描述>.sql` | 版本化迁移（**只增不改**） | `V1__create_room_table.sql` |
| `R__seed_<描述>.sql` | 可重复执行的种子数据（**必须幂等**） | `R__seed_rooms.sql` |

## 硬性要求

1. **禁止手工改库**（R-01）。所有 DDL 必须写在这里，不允许在 psql / GUI 里执行后不同步脚本。
2. **已合并的脚本不得修改**（R-02）。Flyway 用 checksum 校验，改了会启动失败。需要修正时新增 `V<n+1>__*.sql`。
3. **必须幂等**（R-03）：用 `CREATE TABLE IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS` / `DO $$ ... $$`。
4. **种子数据必须幂等**（R-04）：`INSERT ... ON CONFLICT DO NOTHING`，且不得覆盖业务数据。
5. **从空库必须能一次性重放到最新版本**（REQ-P-022）。验证方式：`make reset`。
6. 时间列统一 `TIMESTAMPTZ`；软删除用 `deleted_at`，不用物理删除（R-06）。

## 当前状态（2026-11-18）

| 脚本 | 用途 |
|---|---|
| [V1__space_master.sql](V1__space_master.sql) | 教室、座位、周开放窗口、日期例外及其窗口五张主数据表 |
| [V2__search_room_metadata.sql](V2__search_room_metadata.sql) | 新增结构化楼层和可见范围，不推测历史楼层 |
| [V3__room_availability_support.sql](V3__room_availability_support.sql) | 可用性幂等回执及审计待发表，只有本库外键 |
| [R__seed_space.sql](R__seed_space.sql) | 示例教室、座位及配套周开放规则，不覆盖既有业务数据 |

本次只刷新说明，没有修改上述 SQL。V3 的隔离空库迁移、启动及重复执行已验证；没有清空现有环境执行完整 `make reset`，不冒称全栈 A-RESET 已通过。
