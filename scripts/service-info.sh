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

# Bash 3.2 compatible — 不使用 declare -A（macOS 自带 bash 3.2 不支持关联数组）
#
# 端口规则（ADR-0007 §4.1）：dev=1808x / test=2808x / prod=3808x
# ★ 不能把「环境前缀 1」与「服务偏移 81」直接拼接——那会得到 181（特权端口）。
env_band() {
  case "$1" in
    dev)  echo 18 ;;
    test) echo 28 ;;
    prod) echo 38 ;;
    *)    echo "" ;;
  esac
}

svc_digit() {
  case "$1" in
    m1-seat)    echo 1 ;;
    m2-room)    echo 2 ;;
    m3-ticket)  echo 3 ;;
    d-identity) echo 4 ;;
    d-space)    echo 5 ;;
    d-notify)   echo 6 ;;
    *)          echo "" ;;
  esac
}

BAND="$(env_band "${ENV}")"
if [ -z "${BAND}" ]; then
  fail "未知环境：${ENV}（应为 dev | test | prod）"
  summary "service-info"
fi

section "服务版本信息（ENV=${ENV}）"
printf "  %-14s %-10s %-12s %-22s %s\n" "服务" "端口" "状态" "版本" "提交"
printf "  %s\n" "------------------------------------------------------------------------------------"

all_up=1
for svc in d-identity d-space d-notify m1-seat m2-room m3-ticket; do
  port="${BAND}08$(svc_digit "${svc}")"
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
