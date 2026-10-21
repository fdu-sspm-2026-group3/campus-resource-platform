#!/usr/bin/env bash
# ==============================================================================
#  空库重建：验证「从空库到最新版本可一次性重放」（REQ-P-022）
#
#  步骤：删卷 → 起 PostgreSQL → 建库 → 各服务执行 Flyway 迁移与幂等种子
#        → 连续执行两次种子，比对行数（验证幂等性 REQ-P-023）
#
#  用法：bash scripts/db-reset.sh [dev|test|prod]
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

ENV="${1:-dev}"

if [ "${ENV}" = "prod" ]; then
  fail "拒绝执行：AGENTS.md R-35 禁止对 prod 清库"
  summary "db-reset"
fi

COMPOSE_DIR="infra/compose"
ENV_FILE="${COMPOSE_DIR}/.env.${ENV}"
COMPOSE="docker compose --env-file ${ENV_FILE} -p csp-${ENV} \
  -f ${COMPOSE_DIR}/docker-compose.base.yml -f ${COMPOSE_DIR}/docker-compose.${ENV}.yml"

section "空库重建（ENV=${ENV}）"

if [ ! -f "${ENV_FILE}" ]; then
  info "生成 ${ENV_FILE}"
  make --no-print-directory env-init >/dev/null
fi

# ---- 1. 删除数据卷 -----------------------------------------------------------
info "1/5 删除数据卷（这会清空 ${ENV} 环境的全部数据）"
${COMPOSE} down -v >/dev/null 2>&1 || true
pass "数据卷已清除"

DBS="db_m1 db_m2 db_m3 db_d_identity db_d_space db_d_notify"

# ---- 2. 起 PostgreSQL --------------------------------------------------------
info "2/5 启动 PostgreSQL"
${COMPOSE} up -d postgres >/dev/null

# ★ pg_isready 只说明「进程能接受连接」，不等于「初始化脚本已跑完」。
#   官方镜像首次初始化时会先起一个临时实例执行 /docker-entrypoint-initdb.d/*.sh
#   （建 6 个业务库），此时 pg_isready 已经返回 0，但目标库还不存在。
#   若据此判定「数据库就绪」并立刻检查库，会稳定误报 0/6。
#   因此这里只把 pg_isready 当作「容器起来了」的初判，真正的就绪以库存在为准。
for i in $(seq 1 30); do
  ${COMPOSE} exec -T postgres pg_isready -U csp >/dev/null 2>&1 && break
  sleep 1
done

if ${COMPOSE} exec -T postgres pg_isready -U csp >/dev/null 2>&1; then
  pass "PostgreSQL 进程已接受连接"
else
  fail "PostgreSQL 未在 30 秒内启动 —— 查看 \`make logs SVC=postgres\`"
  summary "db-reset"
fi

# ---- 3. 等 6 个库建完（初始化脚本可能仍在执行）--------------------------------
info "3/5 等待 6 个 database 创建完成"

db_list=""
for db in ${DBS}; do
  db_list="${db_list}${db_list:+,}'${db}_${ENV}'"
done

expected=0
for i in $(seq 1 90); do
  expected="$(${COMPOSE} exec -T postgres psql -U csp -d postgres -tAc \
              "SELECT count(*) FROM pg_database WHERE datname IN (${db_list})" 2>/dev/null \
              | tr -d ' \r')"
  [ "${expected:-0}" -eq 6 ] && break
  sleep 1
done

if [ "${expected:-0}" -eq 6 ]; then
  pass "6 个 database 全部就绪（*_${ENV}）"
else
  fail "90 秒内仅 ${expected:-0}/6 个 database 就绪"
  for db in ${DBS}; do
    full="${db}_${ENV}"
    cnt="$(${COMPOSE} exec -T postgres psql -U csp -d postgres -tAc \
           "SELECT 1 FROM pg_database WHERE datname='${full}'" 2>/dev/null | tr -d ' \r')"
    [ "${cnt:-0}" = "1" ] || detail "缺失：${full}"
  done
  detail "检查 infra/docker/postgres/init/01-create-databases.sh 与 \`make logs SVC=postgres\`"
fi

# ---- 4. 执行迁移与种子 -------------------------------------------------------
info "4/5 执行迁移与幂等种子（通过各服务启动触发 Flyway）"
${COMPOSE} up -d >/dev/null

ready=0
for svc in d-identity d-space d-notify m1-seat m2-room m3-ticket; do
  for i in $(seq 1 90); do
    if ${COMPOSE} exec -T "${svc}" sh -c \
         'wget -qO- http://localhost:8080/actuator/health 2>/dev/null | grep -q "UP"' >/dev/null 2>&1; then
      ready=$((ready + 1))
      break
    fi
    sleep 1
  done
done

if [ "${ready}" -eq 6 ]; then
  pass "6 个服务全部启动并通过健康检查"
else
  fail "仅 ${ready}/6 个服务就绪 —— 查看 \`make logs\`"
fi

# 校验 Flyway 迁移记录存在
flyway_ok=0
for db in db_m1 db_m2 db_m3 db_d_identity db_d_space db_d_notify; do
  cnt="$(${COMPOSE} exec -T postgres psql -U csp -d "${db}_${ENV}" -tAc \
          "SELECT count(*) FROM information_schema.tables WHERE table_name='flyway_schema_history'" 2>/dev/null | tr -d ' \r')"
  [ "${cnt:-0}" = "1" ] && flyway_ok=$((flyway_ok + 1))
done

if [ "${flyway_ok}" -eq 6 ]; then
  pass "6 个库均存在 flyway_schema_history（迁移已执行）"
else
  warn "${flyway_ok}/6 个库存在 flyway_schema_history —— 可能尚无迁移脚本（属正常）"
fi

# ---- 5. 幂等性验证 -----------------------------------------------------------
info "5/5 验证种子数据幂等性（重启一次服务，观察数据行数是否变化）"
snapshot_before=""
snapshot_after=""

snapshot() {
  local total=0
  for db in db_m1 db_m2 db_m3 db_d_identity db_d_space db_d_notify; do
    n="$(${COMPOSE} exec -T postgres psql -U csp -d "${db}_${ENV}" -tAc \
          "SELECT coalesce(sum(n_live_tup),0) FROM pg_stat_user_tables" 2>/dev/null | tr -d ' \r')"
    total=$((total + ${n:-0}))
  done
  printf '%s' "${total}"
}

snapshot_before="$(snapshot)"
${COMPOSE} restart >/dev/null 2>&1
sleep 12
snapshot_after="$(snapshot)"

if [ "${snapshot_before}" = "${snapshot_after}" ]; then
  pass "种子数据幂等（重启前后行数一致：${snapshot_before}）"
else
  fail "种子数据非幂等（重启前 ${snapshot_before} → 重启后 ${snapshot_after}）"
  detail "检查 R__seed_*.sql 是否使用了 ON CONFLICT DO NOTHING（AGENTS.md R-04）"
fi

summary "db-reset"
