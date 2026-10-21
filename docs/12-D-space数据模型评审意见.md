# D-space 数据模型设计评审意见

## 评审依据

- `campus-resource-platform/12-D-space数据模型设计.md`
- `campus-resource-platform/contracts/d-space.v1.yaml`
- `campus-resource-platform/contracts/m1-seat.v1.yaml`
- `campus-resource-platform/docs/02-跨模块接口契约.md`
- `AGENTS.md` 中的 R-05、R-06、R-08、R-09、R-11

本文只记录评审意见，不直接修改 D-space 或 M1 契约、数据库迁移和服务实现。

## 逐项评审结论

| 编号 | 建议 | 结论 | 对 M1 的影响与处理建议 |
|---|---|---|---|
| 1 | 采用五表结构，日内时段使用分钟数，`1440` 表示结束时间 `24:00` | **同意** | M1 只通过 D-space HTTP 接口获取开放窗口，不直接访问 D-space 数据库。M1 需要接受 `00:00`～`24:00` 的窗口表达，并正确理解结束端点 `1440`。开放时间计算仍由 D-space 负责。 |
| 2 | 座位编号全局唯一，注销后不复用 | **修改建议** | 业务上建议采用，但当前 D-space 契约明确为“同一房间内必须唯一”。应先由 D-space owner 更新契约并完成评审，之后再实施全局唯一约束。M1 内部始终使用 `seatId`，不能用 `seatNo` 作为预约关联键。 |
| 3 | `department_id=NULL` 表示校级教室，不建立跨服务数据库外键 | **同意数据模型，修改接口契约** | 不建立跨服务数据库外键符合 R-05/R-09。当前 D-space 契约将 `departmentId` 定义为必填正整数，与 `NULL=校级教室` 冲突。应允许请求和响应中的 `departmentId` 为 `null`，并明确其含义。M1 查询教室时必须允许 `departmentId=null`。 |
| 4 | 容量统一大于 0 | **同意** | 当前创建和修改请求已使用 `minimum: 1`，但 `Room` 响应仍使用 `minimum: 0`。应将响应约束同步为 `minimum: 1`。M1 的 `availability-check.totalSeats` 可以为 `0`，它不等同于 D-space 的房间容量字段。 |
| 5 | `active=false` 表示临时停用；`deleted_at` 非空表示注销并保留历史数据 | **同意** | M1 必须区分主数据停用与注销。`room.active=false` 或 `seat.active=false` 时，M1 的可预约判定必须拒绝。M1 不复制 `deleted_at`，也不直接访问 D-space 数据库，而是通过 D-space HTTP 响应感知资源状态。 |
| 6 | 同一教室修改开放规则时串行执行，并检查时段不能重叠 | **同意** | D-space 应在同一事务中锁定教室、检查重叠、替换规则并提交。M1 不自行修复、合并或重新计算开放规则，只按 D-space 返回的窗口判断预约区间是否完全包含在开放窗口内。 |

## 需要同步处理的契约差异

### 1. 座位编号唯一性

当前契约路径：

```text
contracts/d-space.v1.yaml
Seat.properties.seatNo.description
```

当前语义是“座位编号在同一房间内必须唯一”，与设计草案中的“全局唯一”冲突。

建议处理顺序：

1. 由 D-space owner 确认最终唯一性范围。
2. 如果确认全局唯一，更新 D-space 契约中的描述、错误说明和唯一性测试。
3. 评估该语义变化是否构成 R-11 所说的破坏性契约变更。
4. 契约冻结后，再在 D-space 迁移中建立全局唯一约束。
5. M1 始终使用 `seatId` 关联预约、状态和阻断，不使用可修改的 `seatNo`。

在评审完成前，不能直接按全局唯一实现数据库约束。

### 2. `departmentId` 空值语义

当前 D-space 契约中：

- `CreateRoomRequest.departmentId`：必填、整数、`minimum: 1`；
- `UpdateRoomRequest.departmentId`：必填、整数、`minimum: 1`；
- `Room.departmentId`：必填、整数。

这与“`NULL` 表示校级教室”冲突。

建议统一为：

```yaml
departmentId:
  type: [integer, "null"]
  format: int64
  minimum: 1
  description: 所属院系 ID；null 表示校级教室
```

请求字段是否允许省略仍需单独确认：

- 如果创建时必须明确选择“校级或某院系”，字段可以必填但允许 `null`；
- 如果省略表示保留原值或采用默认值，则必须另行定义，M1 不应自行推断。

### 3. 容量约束

当前 D-space 契约存在不一致：

- 创建请求：`minimum: 1`；
- 修改请求：`minimum: 1`；
- `Room` 响应：`minimum: 0`。

如果团队确认“容量统一大于 0”，应将响应 schema 同步为：

```yaml
minimum: 1
```

如果需要支持容量为 0 的占位教室，则应保留 `minimum: 0`，并重新评审设计草案。当前草案与请求约束均支持大于 0，因此推荐统一为 `minimum: 1`。

## 对 M1 可预约判定的影响

M1 的唯一可预约判定应继续遵循：

```text
seat.active = true
AND room.active = true
AND 预约区间完全位于 D-space 返回的开放窗口内
AND 不存在重叠的有效 room_block
AND 不存在重叠的有效 seat_reservation
```

M1 不得：

- 直接访问 D-space 数据库；
- 自行读取或计算 D-space 周规则和日期例外；
- 使用 `seatNo` 替代 `seatId`；
- 将 `departmentId=null` 当作非法数据；
- 在 M1 数据库中复制 D-space 的 `deleted_at` 主数据。

### `24:00` 处理

- `24:00` 只能作为开放窗口结束时间；
- `[22:00,24:00)` 是合法的左闭右开区间；
- M1 不能把 `24:00` 错误解析成同一天的 `00:00`，导致空区间；
- M1 的预约请求仍使用带时区的完整时间戳；
- D-space 负责 Asia/Shanghai 日历日、周规则和日期例外的解析。

### 容量与可用座位

D-space 的 `capacity` 是房间主数据属性；M1 的 `availability-check.totalSeats` 是 M1 根据座位主数据得到的统计值。两者不应默认强制相等，除非团队另行确认“座位数量必须等于房间容量”的业务约束。

## 最终结论

逐项结论如下：

1. **同意**：五表结构、分钟数存储和 `1440` 表示 `24:00`；
2. **修改建议**：全局唯一和注销后不复用应先完成 D-space 契约评审；
3. **同意数据模型，修改接口契约**：`departmentId=null` 表示校级教室；
4. **同意**：容量统一大于 0，并同步修正 D-space 响应 schema；
5. **同意**：停用使用 `active`，注销使用 `deleted_at`，保留历史数据；
6. **同意**：同一教室开放规则更新串行化，并禁止重叠时段。

这些差异主要属于 D-space owner 的契约和迁移范围，不建议 M1 直接修改 `contracts/m1-seat.v1.yaml`。M1 后续实现和测试应重点确认：

- D-space 返回的 `room.active`、`seat.active` 能被正确消费；
- 开放窗口支持 `24:00`；
- `departmentId=null` 不导致 M1 请求失败；
- M1 使用稳定的 `seatId` 和 `roomId`；
- D-space 契约变更通过正式评审后再同步 M1。
