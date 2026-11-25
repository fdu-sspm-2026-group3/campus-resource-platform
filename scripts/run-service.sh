#!/usr/bin/env bash
# ==============================================================================
#  在宿主机运行单个服务（快速迭代，支持 IDE 断点调试）
#
#  前提：PostgreSQL 已在目标环境启动（make up ENV=dev 会起全部；也可只起 postgres）
#
#  用法：bash scripts/run-service.sh <服务名> [dev|test]
#        make run-svc SVC=m1-seat
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

SVC="${1:-}"
ENV="${2:-dev}"
case "$ENV" in
  prod) echo "PRODUCTION_REQUIRES_TAG_IMAGES" >&2; exit 1 ;;
  dev|test) ;;
  *) echo "INVALID_ENVIRONMENT" >&2; exit 1 ;;
esac


if [ -z "${SVC}" ]; then
  echo "用法：make run-svc SVC=<服务名> [ENV=dev|test]"
  echo "可用服务：d-identity d-space d-notify m1-seat m2-room m3-ticket"
  exit 1
fi

if [ ! -d "services/${SVC}" ]; then
  echo "错误：services/${SVC} 不存在"
  exit 1
fi

# 宿主机端口段（ADR-0007）
declare -A PORT_BASE=([dev]=1 [test]=2 [prod]=3)
declare -A SVC_OFFSET=(
  ["m1-seat"]=81 ["m2-room"]=82 ["m3-ticket"]=83
  ["d-identity"]=84 ["d-space"]=85 ["d-notify"]=86
)
declare -A DB_PORT=([dev]=15432 [test]=25432 [prod]=35432)
declare -A DB_NAME=(
  ["m1-seat"]=db_m1 ["m2-room"]=db_m2 ["m3-ticket"]=db_m3
  ["d-identity"]=db_d_identity ["d-space"]=db_d_space ["d-notify"]=db_d_notify
)

HOST_PORT="$(( PORT_BASE[$ENV] * 10000 + 8000 + SVC_OFFSET[$SVC] ))"

export SPRING_PROFILES_ACTIVE="${ENV}"
export SERVER_PORT="${HOST_PORT}"
export DB_HOST="localhost"
export DB_PORT="${DB_PORT[$ENV]}"
export DB_NAME="${DB_NAME[$SVC]}_${ENV}"
export DB_USER="csp"
export DB_PASSWORD="csp"

section "启动 ${SVC}（ENV=${ENV}）"
info "profile : ${SPRING_PROFILES_ACTIVE}"
info "端口    : http://localhost:${HOST_PORT}"
info "数据库  : ${DB_NAME} @ ${DB_HOST}:${DB_PORT}"
info "健康检查: http://localhost:${HOST_PORT}/actuator/health"
info "接口文档: http://localhost:${HOST_PORT}/swagger-ui.html"
echo

MVN="./mvnw"
[ -x ./mvnw ] || MVN="mvn"

exec ${MVN} -B -ntp -pl "services/${SVC}" spring-boot:run \
  -Dspring-boot.run.jvmArguments="-Duser.timezone=Asia/Shanghai"
