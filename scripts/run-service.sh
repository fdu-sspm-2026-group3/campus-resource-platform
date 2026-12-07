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
set -e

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

# 使用 Bash 3 也支持的分支，避免 macOS 默认 shell 静默丢失数据库配置。
case "$ENV" in
  dev) PORT_PREFIX=18000; SERVICE_DB_PORT=15432 ;;
  test) PORT_PREFIX=28000; SERVICE_DB_PORT=25432 ;;
esac
case "$SVC" in
  m1-seat) SVC_OFFSET=81; SERVICE_DB_NAME=db_m1 ;;
  m2-room) SVC_OFFSET=82; SERVICE_DB_NAME=db_m2 ;;
  m3-ticket) SVC_OFFSET=83; SERVICE_DB_NAME=db_m3 ;;
  d-identity) SVC_OFFSET=84; SERVICE_DB_NAME=db_d_identity ;;
  d-space) SVC_OFFSET=85; SERVICE_DB_NAME=db_d_space ;;
  d-notify) SVC_OFFSET=86; SERVICE_DB_NAME=db_d_notify ;;
  *) echo "INVALID_SERVICE" >&2; exit 1 ;;
esac

HOST_PORT="$(( PORT_PREFIX + SVC_OFFSET ))"

export SPRING_PROFILES_ACTIVE="${ENV}"
export SERVER_PORT="${HOST_PORT}"
export DB_HOST="localhost"
export DB_PORT="${SERVICE_DB_PORT}"
export DB_NAME="${SERVICE_DB_NAME}_${ENV}"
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
