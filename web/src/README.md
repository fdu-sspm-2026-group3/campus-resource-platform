# web/src 目录所有权

> 与仓库根目录的 [`CODEOWNERS`](../../CODEOWNERS) 保持一致。变更本目录下的页面时请确认归属。

## 学生端 `/student/*`

| 目录 | 路由 | 页面 | Owner |
|---|---|---|---|
| `student/seat/` | `/student/seat` | 座位搜索与预约 | **G1（P1）** |
| `student/booking/` | `/student/booking` | 历史预约与复用 | **G1（P1）** |
| `student/checkin/` | ` /student/checkin` | 签到（录入教室动态编码） | **G1（P1）** |
| `student/room-booking/` | `/student/room-booking` | 提交整教室申请 | **G2（P3）** |
| `student/repair/` | `/student/repair` | 上报故障 | **G3（P6）** |

## 管理端 `/admin/*`

| 目录 | 路由 | 页面 | Owner |
|---|---|---|---|
| `admin/seat/` | `/admin/seat` | 教室与座位管理 | **G1（P2）** |
| `admin/room/` | `/admin/room` | 整教室申请审批 | **G2（P3）** |
| `admin/identity/` | `/admin/identity` | RBAC 角色权限管理 | **G2（P4）** |
| `admin/ticket/` | `/admin/ticket` | 工单管理与派单 | **G3（P5）** |
| `admin/notify/` | `/admin/notify` | 通知发送记录 | **G3（P6）** |

## 全组共同维护（变更需任意 2 人 approve）

| 目录 / 文件 | 内容 |
|---|---|
| `shared/api/` | 请求封装（含 `Idempotency-Key` 与统一错误结构） |
| `shared/styles/` | 全局样式与 CSS 变量 |
| `shared/components/` | 跨模块共用组件（尚为空，按需添加） |
| `router/index.ts` | 路由表与权限守卫 |
| `App.vue`、`main.ts` | 应用外壳与入口 |

## 约定

1. **新增页面必须放在对应组的目录下**，不得把业务页面放进 `shared/`（docs/03 B-06）。
2. 学生端页面**必须响应式**，在 375px 宽度下可用（REQ-M1-013）。
3. 所有后端调用走 `shared/api/http.ts`，不要直接 `fetch`——它已统一处理 `X-Request-Id`、`Idempotency-Key` 与错误结构（docs/02 §1.2 ~ §1.4）。
4. 调用路径必须以 `/api/<服务>/v1/...` 开头，与 `docs/02 §1.1` 的基础路径一致。
