#!/usr/bin/env bash
# ==============================================================================
#  打印各服务当前版本与提交号
#
#  依据：REQ-P-015（能说明当前运行的是哪个版本）、AGENTS.md R-32
#
#  用法：bash scripts/service-info.sh [dev|test|prod]
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

ENV="${1:-dev}"

declare -A PORT_BASE=([dev]=1 [test]=2 [prod]=3)
declare -A SVC_OFFSET=(
  ["m1-seat"]=81 ["m2-room"]=82 ["m3-ticket"]=83
  ["d-identity"]=84 ["d-space"]=85 ["d-notify"]=86
)

section "服务版本信息（ENV=${ENV}）"
printf "  %-14s %-10s %-12s %-22s %s\n" "服务" "端口" "状态" "版本" "提交"
printf "  %s\n" "------------------------------------------------------------------------------------"

all_up=1
for svc in d-identity d-space d-notify m1-seat m2-room m3-ticket; do
  port="${PORT_BASE[$ENV]}${SVC_OFFSET[$svc]}"
  url="http://localhost:${port}/actuator/info"

  if body="$(curl -fsS --max-time 3 "${url}" 2>/dev/null)"; then
    ver="$(printf '%s' "${body}" | sed -nE 's/.*"version"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p' | head -1)"
    commit="$(printf '%s' "${body}" | sed -nE 's/.*"id"[[:space:]]*:[[:space:]]*"([^"]*)".*/\1/p' | head -1)"
    [ -z "${ver}" ] && ver="-"
    [ -z "${commit}" ] && commit="-"
    printf "  %-14s %-10s %-12s %-22s %s\n" "${svc}" "${port}" "UP" "${ver}" "${commit}"
  else
    all_up=0
    printf "  %-14s %-10s %-12s %-22s %s\n" "${svc}" "${port}" "DOWN" "-" "-"
  fi
done

echo
if [ "${all_up}" -eq 1 ]; then
  pass "6 个服务全部可访问"
else
  warn "存在不可访问的服务 —— 确认已执行 \`make up ENV=${ENV}\`"
fi

# 打印 git 状态，便于与部署版本对照
section "本地仓库状态"
info "HEAD      : $(git rev-parse --short HEAD 2>/dev/null) $(git log -1 --format=%s 2>/dev/null)"
info "分支      : $(git rev-parse --abbrev-ref HEAD 2>/dev/null)"
info "最近 tag  : $(git describe --tags --abbrev=0 2>/dev/null || echo '（尚无 tag）')"
if [ -n "$(git status --porcelain 2>/dev/null)" ]; then
  warn "工作区有未提交改动（生产环境不应运行未提交代码）"
fi

summary "service-info"
