#!/usr/bin/env bash
# ==============================================================================
#  生产环境回滚：切换镜像 tag 并重建
#
#  依据：REQ-P-016、docs/06 §5（含已知限制）
#
#  ★ 已知限制：Flyway 只向前迁移，回滚镜像不会回滚数据库。
#    若目标版本含破坏性 schema 变更，回滚后应用可能与新 schema 不兼容。
#    因此破坏性变更必须采用「扩展-收缩」两步走（docs/06 §5）。
#
#  用法：bash scripts/rollback.sh v0.2.0
#        make rollback VERSION=v0.2.0
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

TARGET="${1:-}"

if [ -z "${TARGET}" ]; then
  echo "用法：make rollback VERSION=v0.2.0"
  echo
  echo "可用版本（最近 10 个 tag）："
  git tag --sort=-creatordate 2>/dev/null | head -10 | sed 's/^/  /' || echo "  （尚无 tag）"
  exit 1
fi

if ! git rev-parse --verify --quiet "refs/tags/${TARGET}" >/dev/null; then
  fail "找不到 tag：${TARGET}"
  detail "可用 tag：$(git tag --sort=-creatordate 2>/dev/null | head -5 | tr '\n' ' ')"
  summary "rollback"
fi

ENV=prod
COMPOSE_DIR="infra/compose"
ENV_FILE="${COMPOSE_DIR}/.env.${ENV}"

if [ ! -f "${ENV_FILE}" ]; then
  fail "缺少 ${ENV_FILE} —— 先运行 \`make env-init\`"
  summary "rollback"
fi

section "生产环境回滚 → ${TARGET}"

CURRENT="$(grep -E '^IMAGE_TAG=' "${ENV_FILE}" 2>/dev/null | cut -d= -f2 || echo unknown)"
info "当前镜像 tag：${CURRENT}"
info "目标镜像 tag：${TARGET}"

# ---- 记录回滚前的版本 --------------------------------------------------------
before_info="$(bash scripts/service-info.sh prod 2>/dev/null | grep -E '^\s+(m1-seat|m2-room|m3-ticket|d-identity|d-space|d-notify)' || true)"

# ---- 更新 IMAGE_TAG ----------------------------------------------------------
if grep -qE '^IMAGE_TAG=' "${ENV_FILE}"; then
  sed -i.bak -E "s/^IMAGE_TAG=.*/IMAGE_TAG=${TARGET}/" "${ENV_FILE}" && rm -f "${ENV_FILE}.bak"
else
  printf '\nIMAGE_TAG=%s\n' "${TARGET}" >> "${ENV_FILE}"
fi
pass "已更新 ${ENV_FILE} 的 IMAGE_TAG=${TARGET}"

# ---- 重建 --------------------------------------------------------------------
info "重建 prod 容器（拉取 ${TARGET} 镜像）"
if docker compose --env-file "${ENV_FILE}" -p csp-prod \
     -f "${COMPOSE_DIR}/docker-compose.base.yml" -f "${COMPOSE_DIR}/docker-compose.prod.yml" \
     up -d --pull always 2>&1 | tail -20; then
  pass "容器已按 ${TARGET} 重建"
else
  fail "重建失败 —— 检查镜像是否存在"
  summary "rollback"
fi

sleep 8
after_info="$(bash scripts/service-info.sh prod 2>/dev/null | grep -E '^\s+(m1-seat|m2-room|m3-ticket|d-identity|d-space|d-notify)' || true)"

section "回滚前后对比"
info "回滚前："
printf '%s\n' "${before_info}" | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
info "回滚后："
printf '%s\n' "${after_info}" | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done

pass "回滚完成。请把本次回滚登记到 docs/06-发布记录.md §5"

summary "rollback"
