#!/usr/bin/env bash
# ==============================================================================
#  一键演示（给老师看的那条路径）
#
#  用法：
#    bash scripts/demo.sh              # 完整演示（含空库重放，约 1~2 分钟）
#    DEMO_SKIP_RESET=1 bash scripts/demo.sh   # 跳过空库重放（栈已在跑时更快）
#    make demo
#
#  设计原则：
#    - 每一节都打印「要看什么」，避免念代码
#    - 只用仓库里真实存在的接口，不造假数据
#    - 未实现的能力（如 d-space 需要 JWT）如实标注，不粉饰
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

ENV="${ENV:-dev}"
NOTIFY="http://localhost:18086/api/d/notify/v1"
SPACE="http://localhost:18085/api/d/space/v1"
TEMPLATE="SEAT_REMIND_BEFORE"

banner() {
  printf "\n${C_BOLD}━━━ %s ━━━${C_RESET}\n" "$1"
  printf "${C_DIM}%s${C_RESET}\n" "$2"
}

banner "① 环境自检：6 个服务 + 8 个容器" "看：Docker / Java / 端口全部通过，且端口被本项目容器占用属正常"
bash scripts/doctor.sh 2>&1 | tail -6
bash scripts/service-info.sh "${ENV}" 2>&1 | sed -n '/服务版本信息/,/^$/p'

if [ "${DEMO_SKIP_RESET:-0}" != "1" ]; then
  banner "② 数据演进：空库 → 迁移 → 种子 → 幂等" "看：7 项断言全过；4 个服务各有一条 V1 迁移"
  bash scripts/db-reset.sh "${ENV}" 2>&1 | grep -E '^\s+[0-9]/5|\[PASS\]|\[FAIL\]|\[WARN\]|汇总|行数'
fi

banner "③ 业务链路：通知发送 + 业务幂等（REQ-D-012）" "看：首次 202，同一幂等键再来一次 200 且 messageId 不变"
DEMO_KEY="demo:seat:$(date +%H%M%S):remind"
BODY="{\"bizKey\":\"${DEMO_KEY}\",\"templateCode\":\"${TEMPLATE}\",\"channel\":\"LOG\",
  \"recipients\":[{\"userId\":1024,\"email\":\"student@fudan.edu.cn\"}],
  \"variables\":{\"roomName\":\"三号楼201\",\"seatNo\":\"A-101-03\",\"timeFrom\":\"14:00\",\"timeTo\":\"16:00\"}}"

first="$(curl -s -X POST "${NOTIFY}/messages" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: ${DEMO_KEY}" -H 'X-Caller-Service: m1-seat' -d "${BODY}" \
  -w '\n%{http_code}')"
printf "  首次提交      → HTTP %s\n" "$(printf '%s' "${first}" | tail -1)"
printf "  messageId     → %s\n" "$(printf '%s' "${first}" | sed -nE 's/.*"messageId":"([^"]+)".*/\1/p')"
printf "  渲染后的正文  → %s\n" "$(printf '%s' "${first}" | sed -nE 's/.*"body":"([^"]+)".*/\1/p')"

second="$(curl -s -X POST "${NOTIFY}/messages" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: ${DEMO_KEY}" -H 'X-Caller-Service: m1-seat' -d "${BODY}" \
  -w '\n%{http_code}')"
printf "  重复提交      → HTTP %s（复用首次结果，不重复发送）\n" "$(printf '%s' "${second}" | tail -1)"

banner "④ 边界与拒绝：同键不同体 / 模板变量缺失" "看：409 与 400，且被拒的消息不落库"
CONFLICT_BODY="{\"bizKey\":\"${DEMO_KEY}\",\"templateCode\":\"${TEMPLATE}\",\"channel\":\"LOG\",\"recipients\":[{\"userId\":1024}],\"variables\":{\"roomName\":\"三号楼201\",\"seatNo\":\"B-202-01\",\"timeFrom\":\"14:00\",\"timeTo\":\"16:00\"}}"
conflict_code="$(curl -s -o /dev/null -w '%{http_code}' -X POST "${NOTIFY}/messages" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: ${DEMO_KEY}" -d "${CONFLICT_BODY}")"
printf "  同键不同体    → HTTP %s\n" "${conflict_code}"
missing="$(curl -s -X POST "${NOTIFY}/messages" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: demo:missing:$(date +%H%M%S)" \
  -d "{\"bizKey\":\"demo:missing\",\"templateCode\":\"${TEMPLATE}\",\"channel\":\"LOG\",\"recipients\":[{\"userId\":1024}],\"variables\":{\"roomName\":\"三号楼201\"}}" \
  -w '\n%{http_code}')"
printf "  变量缺失      → HTTP %s，缺失项 %s（不发送半成品消息）\n" \
  "$(printf '%s' "${missing}" | tail -1)" \
  "$(printf '%s' "${missing}" | sed -nE 's/.*"missing":\[([^]]*)\].*/\1/p')"

banner "⑤ 定时与取消（REQ-D-015）" "看：未来时间只落库不投递，取消后状态变 CANCELLED"
SCHED_AT="$(date -u -v+10M '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || date -u -d '+10 minutes' '+%Y-%m-%dT%H:%M:%SZ')"
# bizKey 必须每次唯一：幂等判定只比对「模板/渠道/收件人/变量」，
# 不含 scheduledAt，复用旧 bizKey 会直接返回上一次（已取消）的记录。
SCHED_KEY="demo:sched:$(date +%H%M%S)"
sched="$(curl -s -X POST "${NOTIFY}/messages" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: ${SCHED_KEY}" \
  -d "{\"bizKey\":\"${SCHED_KEY}\",\"templateCode\":\"${TEMPLATE}\",\"channel\":\"LOG\",\"scheduledAt\":\"${SCHED_AT}\",
       \"recipients\":[{\"userId\":1024,\"email\":\"student@fudan.edu.cn\"}],
       \"variables\":{\"roomName\":\"三号楼201\",\"seatNo\":\"C-303-05\",\"timeFrom\":\"18:00\",\"timeTo\":\"20:00\"}}")"
sid="$(printf '%s' "${sched}" | sed -nE 's/.*"messageId":"([^"]+)".*/\1/p')"
printf "  创建定时通知  → 状态 %s（sentAt 为空）\n" "$(printf '%s' "${sched}" | sed -nE 's/.*"status":"([^"]+)".*/\1/p')"
printf "  取消该通知    → 状态 %s\n" "$(curl -s -X DELETE "${NOTIFY}/messages/${sid}" | sed -nE 's/.*"status":"([^"]+)".*/\1/p')"

banner "⑥ 鉴权生效但签发方未实现（如实说明）" "看：d-space 返回 401 统一错误体；数据层已就绪"
printf "  GET /rooms    → HTTP %s %s\n" \
  "$(curl -s -o /dev/null -w '%{http_code}' "${SPACE}/rooms")" \
  "$(curl -s "${SPACE}/rooms")"
printf "  d-space 表    → %s\n" \
  "$(docker exec csp-dev-postgres-1 psql -U csp -d db_d_space_dev -tAc \
     "SELECT string_agg(table_name, ', ' ORDER BY table_name) FROM information_schema.tables WHERE table_schema='public' AND table_name<>'flyway_schema_history'" 2>/dev/null || echo '（psql 不可用）')"

banner "⑦ 契约冒烟（REQ-X-013）" "看：4 个接口真实可达，38 个按阶段记 PENDING，不计入通过"
bash scripts/check-contract.sh --runtime 2>&1 | grep -E '\[PASS\]|\[FAIL\]|\[WARN\]|契约登记|未验证|汇总'

banner "⑧ 质量门禁" "看：88 个测试 + 契约 + 跨库 + 伪测试 + 提交规范"
if [ "${DEMO_SKIP_VERIFY:-0}" = "1" ]; then
  printf "  （DEMO_SKIP_VERIFY=1，已跳过）\n"
  printf "  需要时单独执行：make verify\n"
else
printf "  执行 make verify（约 1 分钟）…\n"
if make --no-print-directory verify >/tmp/csp-demo-verify.log 2>&1; then
  printf "  ${C_GREEN}✅ make verify 全部通过${C_RESET}\n"
  grep -E 'Tests run:.*Failures' /tmp/csp-demo-verify.log | tail -3 | sed 's/^/  /'
else
  printf "  ${C_RED}❌ make verify 未通过，详见 /tmp/csp-demo-verify.log${C_RESET}\n"
fi
fi

banner "演示结束" "过程证据：git log --graph --oneline -30 ｜ 需求状态：docs/00 ｜ 缺口：docs/05"
