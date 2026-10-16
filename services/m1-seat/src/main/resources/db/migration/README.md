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

## 当前状态

**尚未添加迁移脚本。** 第一个迁移脚本的提交块见 `docs/10-实施序列与提交剧本.md`：

- `d-identity` → `G2-02`（RBAC 五表 + 用户院系表）
- `d-space` → `G1-02`（教室、座位、开放时间规则表）
- `d-notify` → `G3-02`（消息、模板、渠道表）
- `m1-seat` → `G1-11`（座位预约表、教室阻断表、状态变更日志表）
- `m2-room` → `G2-13`（申请、审批链、审批记录表）
- `m3-ticket` → `G3-13`（工单、流转日志、评价表）
