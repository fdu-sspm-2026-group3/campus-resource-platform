#!/bin/bash
# ==============================================================================
#  PostgreSQL 初始化：为 6 个服务各建一个 database
#
#  依据：AGENTS.md R-05（禁止跨服务访问数据库）
#        一个服务 = 一个 database
#
#  ★ 本脚本只在数据卷为空时执行一次（PostgreSQL 官方镜像的 entrypoint 行为）。
#    修改后需要 `make reset` 才能重新生效。
#
#  数据库后缀由 DB_SUFFIX 环境变量决定（dev | test | prod），
#  使三套环境即使误连同一实例也不会互相污染（ADR-0007 的四重隔离之一）。
# ==============================================================================

set -euo pipefail

SUFFIX="${DB_SUFFIX:-dev}"
OWNER="${POSTGRES_USER:-csp}"

BASES=(
  db_m1
  db_m2
  db_m3
  db_d_identity
  db_d_space
  db_d_notify
)

echo "== 初始化 database（后缀：_${SUFFIX}，owner：${OWNER}）"

for base in "${BASES[@]}"; do
  db="${base}_${SUFFIX}"

  exists="$(psql -v ON_ERROR_STOP=1 --username "${OWNER}" --dbname postgres -tAc \
    "SELECT 1 FROM pg_database WHERE datname = '${db}'")"

  if [ "${exists}" = "1" ]; then
    echo "   [skip] ${db} 已存在"
    continue
  fi

  psql -v ON_ERROR_STOP=1 --username "${OWNER}" --dbname postgres -c \
    "CREATE DATABASE \"${db}\" OWNER \"${OWNER}\" ENCODING 'UTF8' TEMPLATE template0"
  echo "   [ok]   ${db} 已创建"
done

echo "== 完成：${#BASES[@]} 个 database 就绪"
echo "   注意：表结构由各服务的 Flyway 迁移脚本负责，本脚本只建库（AGENTS.md R-01）"
