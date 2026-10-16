#!/usr/bin/env bash
# ==============================================================================
#  检查脚本共用库
#
#  用法：source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
#
#  约定：
#    - STRICT=1 时，所有 warn 计为 fail（发布前使用，见 docs/09 §5）
#    - 脚本以 summary 收尾，失败时退出码 1
# ==============================================================================

set -uo pipefail

: "${STRICT:=0}"

if [ -t 1 ]; then
  C_RESET=$'\033[0m'
  C_RED=$'\033[31m'
  C_GREEN=$'\033[32m'
  C_YELLOW=$'\033[33m'
  C_CYAN=$'\033[36m'
  C_BOLD=$'\033[1m'
  C_DIM=$'\033[2m'
else
  C_RESET=''; C_RED=''; C_GREEN=''; C_YELLOW=''; C_CYAN=''; C_BOLD=''; C_DIM=''
fi

CHECKS_RUN=0
CHECKS_PASSED=0
FAILED=0
WARNED=0

pass()    { CHECKS_RUN=$((CHECKS_RUN + 1)); CHECKS_PASSED=$((CHECKS_PASSED + 1)); printf "  ${C_GREEN}[PASS]${C_RESET} %s\n" "$1"; }
fail()    { CHECKS_RUN=$((CHECKS_RUN + 1)); FAILED=$((FAILED + 1));           printf "  ${C_RED}[FAIL]${C_RESET} %s\n" "$1"; }
warn()    { CHECKS_RUN=$((CHECKS_RUN + 1)); WARNED=$((WARNED + 1));           printf "  ${C_YELLOW}[WARN]${C_RESET} %s\n" "$1"; }
info()    { printf "  ${C_DIM}%s${C_RESET}\n" "$1"; }
detail()  { printf "         ${C_DIM}%s${C_RESET}\n" "$1"; }
section() { printf "\n${C_BOLD}%s${C_RESET}\n" "$1"; }

# ------------------------------------------------------------------------------
# 命令可用性
# ------------------------------------------------------------------------------
have() { command -v "$1" >/dev/null 2>&1; }

need() {
  local cmd="$1" why="${2:-}"
  if have "$cmd"; then
    return 0
  fi
  warn "缺少命令 \`${cmd}\`，跳过相关检查${why:+（${why}）}"
  return 1
}

# ------------------------------------------------------------------------------
# git 辅助
# ------------------------------------------------------------------------------
# 解析 base ref；首次提交（无 origin/main）时回退到根提交
resolve_base() {
  local candidate="${1:-origin/main}"
  if git rev-parse --verify --quiet "${candidate}" >/dev/null 2>&1; then
    printf '%s' "${candidate}"
    return 0
  fi
  local root
  root="$(git rev-list --max-parents=0 HEAD 2>/dev/null | tail -1)"
  printf '%s' "${root:-HEAD}"
}

# 列出范围内的提交（不含合并提交）
list_commits() {
  local range="$1"
  git rev-list --no-merges "${range}" 2>/dev/null || true
}

# 取提交的 subject / body
commit_subject() { git log -1 --format=%s "$1"; }
commit_body()    { git log -1 --format=%B "$1"; }

# 取提交的 scope（type(scope): ... → scope；无括号时回退到 type）
commit_scope() {
  local subject
  subject="$(commit_subject "$1")"
  local scope
  scope="$(printf '%s' "${subject}" | sed -nE 's/^[a-z]+\(([^)]*)\).*/\1/p')"
  if [ -n "${scope}" ]; then
    printf '%s' "${scope}"
  else
    printf '%s' "${subject}" | sed -nE 's/^([a-z]+):.*/\1/p'
  fi
}

# 取提交涉及的文件路径
commit_paths() { git show --name-only --format='' "$1" 2>/dev/null || true; }

# 去掉 type(scope): 前缀，得到纯描述
commit_desc() {
  local subject
  subject="$(commit_subject "$1")"
  printf '%s' "${subject}" | sed -E 's/^[a-z]+(\([^)]*\))?!?:[[:space:]]*//'
}

# ------------------------------------------------------------------------------
# 收尾
# ------------------------------------------------------------------------------
summary() {
  local name="$1"

  if [ "${STRICT}" = "1" ] && [ "${WARNED}" -gt 0 ]; then
    printf "  ${C_YELLOW}STRICT=1${C_RESET}：%d 条警告计为失败\n" "${WARNED}"
    FAILED=$((FAILED + WARNED))
  fi

  printf "\n${C_BOLD}%s 汇总${C_RESET}：共 %d 项，%d 通过" \
    "${name}" "${CHECKS_RUN}" "${CHECKS_PASSED}"
  [ "${WARNED}" -gt 0 ] && printf "，${C_YELLOW}%d 警告${C_RESET}" "${WARNED}"

  if [ "${FAILED}" -gt 0 ]; then
    printf "，${C_RED}%d 失败${C_RESET}\n\n" "${FAILED}"
    exit 1
  fi

  printf "，${C_GREEN}全部通过${C_RESET}\n\n"
  exit 0
}
