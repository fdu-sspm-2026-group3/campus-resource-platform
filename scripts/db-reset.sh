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
# 初始化临时实例只监听 Unix socket；探测 TCP 避免将临时实例当成正式实例。
# 显式连接已存在的 postgres 库，避免默认尝试不存在的 csp 库。
for i in $(seq 1 30); do
  ${COMPOSE} exec -T postgres pg_isready -h 127.0.0.1 -U csp -d postgres >/dev/null 2>&1 && break
  sleep 1
done

if ${COMPOSE} exec -T postgres pg_isready -h 127.0.0.1 -U csp -d postgres >/dev/null 2>&1; then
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

# 库存在 ≠ 可连接（权限、连接数上限、初始化未完成都可能拒绝连接）
unconnectable=""
for db in ${DBS}; do
  if ! ${COMPOSE} exec -T postgres psql -U csp -d "${db}_${ENV}" -tAc 'SELECT 1' >/dev/null 2>&1; then
    unconnectable="${unconnectable} ${db}_${ENV}"
  fi
done

if [ -z "${unconnectable}" ]; then
  pass "6 个 database 均可连接"
else
  fail "以下 database 无法连接：${unconnectable# }"
  detail "查看 \`make logs SVC=postgres\`；常见原因：初始化脚本失败、权限或连接数问题"
fi

# ---- 4. 执行迁移与种子 -------------------------------------------------------
SERVICES="d-identity d-space d-notify m1-seat m2-room m3-ticket"

# 单个服务是否健康。
# ★ 服务镜像（eclipse-temurin:17-jre-jammy + apt install curl）里**只有 curl，
#   没有 wget**；原先用 wget 探测，健康检查永远失败。这里与镜像的 HEALTHCHECK
#   保持一致优先用 curl，同时保留 wget 回退以兼容换基础镜像的情况。
svc_healthy() {
  local svc="$1"
  ${COMPOSE} exec -T "${svc}" sh -c \
    'curl -fsS --max-time 3 http://localhost:8080/actuator/health 2>/dev/null | grep -q "UP"' \
    >/dev/null 2>&1 && return 0
  ${COMPOSE} exec -T "${svc}" sh -c \
    'wget -qO- --timeout=3 http://localhost:8080/actuator/health 2>/dev/null | grep -q "UP"' \
    >/dev/null 2>&1
}

# 轮询等待全部服务健康；超时后把未就绪的服务写入 MISSING_SERVICES。
# ★ 串行等待 6×90s 最长要 9 分钟且会掩盖「哪个服务慢」；改为按轮并行探测。
MISSING_SERVICES=""
wait_services_ready() {
  local rounds="${1:-90}" i svc ok
  for i in $(seq 1 "${rounds}"); do
    ok=0
    MISSING_SERVICES=""
    for svc in ${SERVICES}; do
      if svc_healthy "${svc}"; then
        ok=$((ok + 1))
      else
        MISSING_SERVICES="${MISSING_SERVICES} ${svc}"
      fi
    done
    [ "${ok}" -eq 6 ] && return 0
    sleep 2
  done
  return 1
}

info "4/5 执行迁移与幂等种子（通过各服务启动触发 Flyway）"
${COMPOSE} up -d >/dev/null

info "     等待 6 个服务通过健康检查（首次启动需等 JVM 与 Flyway，最长约 3 分钟）"
if wait_services_ready 90; then
  pass "6 个服务全部启动且健康状态为 UP"
else
  fail "以下服务未在 180 秒内就绪：${MISSING_SERVICES# }"
  detail "查看 \`make logs SVC=<服务名>\`；常见原因：迁移失败、端口冲突、依赖未就绪"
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
info "5/5 验证种子数据幂等性（重启后等全部服务重新就绪，再比对精确行数）"

# ★ 原先用 pg_stat_user_tables.n_live_tup 求和：那是**统计收集器的估算值**，
#   更新有延迟，重启后立刻读可能读到旧值，造成「非幂等」误报。
#   改为对每张业务表做真实 count(*)（库内小，代价可忽略）。
snapshot() {
  local total=0 n
  for db in ${DBS}; do
    n="$(${COMPOSE} exec -T postgres psql -U csp -d "${db}_${ENV}" -tAc \
      "SELECT coalesce(sum((xpath('/row/c/text()',
                query_to_xml(format('select count(*) as c from %I.%I', table_schema, table_name),
                             false, true, '')))[1]::text::bigint), 0)
         FROM information_schema.tables
        WHERE table_schema = 'public' AND table_type = 'BASE TABLE'" 2>/dev/null | tr -d ' \r')"
    total=$((total + ${n:-0}))
  done
  printf '%s' "${total}"
}

snapshot_before="$(snapshot)"
info "     重启前总行数：${snapshot_before}"

${COMPOSE} restart >/dev/null 2>&1

# ★ 不用固定 sleep：重启后服务要重新跑 Flyway validate 才对外可用，
#   固定等待要么不够（误报非幂等）要么过长。等健康检查全绿再取快照。
if wait_services_ready 90; then
  snapshot_after="$(snapshot)"
  if [ "${snapshot_before}" = "${snapshot_after}" ]; then
    pass "种子数据幂等（重启前后行数一致：${snapshot_before}）"
  else
    fail "种子数据非幂等（重启前 ${snapshot_before} → 重启后 ${snapshot_after}）"
    detail "检查 R__seed_*.sql 是否使用了 ON CONFLICT DO NOTHING（AGENTS.md R-04）"
  fi
else
  fail "重启后服务未在 180 秒内就绪，无法验证幂等性：${MISSING_SERVICES# }"
  detail "查看 \`make logs SVC=<服务名>\`"
fi

summary "db-reset"
