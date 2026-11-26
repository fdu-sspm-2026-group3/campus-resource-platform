#!/usr/bin/env bash
# ==============================================================================
#  契约检查
#
#  依据：AGENTS.md R-08 R-11 R-13、docs/02、docs/09 C-*（契约先行）
#
#  默认（静态）：
#    1. 6 个契约文件存在且是合法 OpenAPI 骨架
#    2. 与 base 分支比对，检测「破坏性变更」（删除路径/方法/错误码）
#       —— 破坏性变更必须升版本（R-11），否则失败
#
#  --runtime：
#    调用 tests/e2e/contract-smoke.sh，对契约登记接口发起真实调用（REQ-X-013）
#
#  用法：bash scripts/check-contract.sh [--runtime]
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

RUNTIME=0
[ "${1:-}" = "--runtime" ] && RUNTIME=1

CONTRACTS=(
  "m1-seat.v1.yaml"
  "m2-room.v1.yaml"
  "m3-ticket.v1.yaml"
  "d-identity.v1.yaml"
  "d-space.v1.yaml"
  "d-notify.v1.yaml"
)

# ------------------------------------------------------------------------------
# 运行时模式：委托给 E2E 的契约冒烟
# ------------------------------------------------------------------------------
if [ "${RUNTIME}" -eq 1 ]; then
  section "契约运行时校验（REQ-X-013）"
  if [ -x tests/e2e/contract-smoke.sh ]; then
    if bash tests/e2e/contract-smoke.sh "${ENV:-dev}"; then
      pass "契约运行时校验通过"
    else
      fail "契约运行时校验失败（详见上方输出）"
    fi
  else
    warn "tests/e2e/contract-smoke.sh 尚未实现（REQ-X-013，阶段 1 的 P0 工作）"
  fi
  summary "check-contract"
fi

section "契约静态检查"

# ==============================================================================
# 1. 契约文件存在性与骨架完整性
# ==============================================================================
missing=""
for f in "${CONTRACTS[@]}"; do
  [ -f "contracts/${f}" ] || missing="${missing}contracts/${f}"$'\n'
done

if [ -z "${missing}" ]; then
  pass "6 个契约文件齐备"
else
  fail "缺少契约文件："
  printf '%s' "${missing}" | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
fi

# 骨架必需字段
bad_skeleton=""
for f in "${CONTRACTS[@]}"; do
  p="contracts/${f}"
  [ -f "${p}" ] || continue
  for key in '^openapi:' '^info:' '^  title:' '^  version:' '^paths:'; do
    grep -qE "${key}" "${p}" || bad_skeleton="${bad_skeleton}${p} 缺少 ${key}"$'\n'
  done
done

if [ -z "${bad_skeleton}" ]; then
  pass "契约骨架字段完整（openapi / info.title / info.version / paths）"
else
  fail "契约骨架不完整："
  printf '%s' "${bad_skeleton}" | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
fi

# ==============================================================================
# 2. 破坏性变更检测（与 base 分支比对）
# ==============================================================================
BASE="$(resolve_base "${1:-origin/main}")"

# ★ 只对本分支实际修改过的契约做破坏性检测。
#
# 原因：分支落后 origin/main 时，队友在 main 上新增的接口会让「工作区里的旧文件」
# 与「origin/main 上的新文件」对比，从而被误判为「移除了接口」（假破坏性变更）。
# 破坏性检测的语义应是「这个分支删掉了什么」，因此以 merge-base 为界取本分支
# 改动的文件；未改动的契约一律跳过。
MERGE_BASE="$(git merge-base "${BASE}" HEAD 2>/dev/null || true)"
if [ -n "${MERGE_BASE}" ]; then
  CHANGED_CONTRACTS="$(git diff --name-only "${MERGE_BASE}" HEAD -- contracts/ 2>/dev/null || true)"
else
  CHANGED_CONTRACTS=""
fi

extract_ops() {
  # 从 OpenAPI yaml 中抽取「路径 + 方法」集合
  # 输出形如：/reservations POST
  awk '
    /^  ["\047]?\/.*:[[:space:]]*$/ {
      path = $0; sub(/^  /, "", path); sub(/:[[:space:]]*$/, "", path)
      gsub(/^["\047]|["\047]$/, "", path); next
    }
    /^    (get|post|put|patch|delete|head|options):[[:space:]]*$/ {
      m = $1; sub(/:$/, "", m)
      if (path != "") printf "%s %s\n", path, toupper(m)
    }
  ' "$1" 2>/dev/null | sort -u
}

extract_codes() {
  # 抽取错误码枚举（code: XXX_YYY）
  grep -oE 'code:[[:space:]]*[A-Z][A-Z0-9_]{3,}' "$1" 2>/dev/null \
    | sed -E 's/code:[[:space:]]*//' | sort -u
}

breaking=0
for f in "${CONTRACTS[@]}"; do
  p="contracts/${f}"
  [ -f "${p}" ] || continue

  # 本分支没改过这个契约 → 与破坏性检测无关
  if [ -z "${CHANGED_CONTRACTS}" ] || ! printf '%s\n' "${CHANGED_CONTRACTS}" | grep -qx "${p}"; then
    continue
  fi

  if ! git cat-file -e "${BASE}:${p}" 2>/dev/null; then
    continue   # 新增契约，不构成破坏性变更
  fi

  old_ops="$(git show "${BASE}:${p}" | extract_ops /dev/stdin)"
  new_ops="$(extract_ops "${p}")"
  removed_ops="$(comm -23 <(printf '%s\n' "${old_ops}") <(printf '%s\n' "${new_ops}") | grep -v '^$' || true)"

  old_codes="$(git show "${BASE}:${p}" | extract_codes /dev/stdin)"
  new_codes="$(extract_codes "${p}")"
  removed_codes="$(comm -23 <(printf '%s\n' "${old_codes}") <(printf '%s\n' "${new_codes}") | grep -v '^$' || true)"

  if [ -n "${removed_ops}" ] || [ -n "${removed_codes}" ]; then
    breaking=1
    fail "破坏性变更：${p}（AGENTS.md R-11）"
    printf '%s\n' "${removed_ops}"   | grep -v '^$' | while IFS= read -r l; do detail "移除接口  ${l}"; done
    printf '%s\n' "${removed_codes}" | grep -v '^$' | while IFS= read -r l; do detail "移除错误码 ${l}"; done
    detail "处理方式：升版本（/v2）保留 v1，并写 ADR（docs/02 §10）"
  fi
done

if [ "${breaking}" -eq 0 ]; then
  if [ -z "${CHANGED_CONTRACTS}" ]; then
    info "本分支未修改 contracts/ 下任何文件，跳过破坏性检测（base = ${BASE}）"
  else
    pass "本分支修改的契约未引入破坏性变更（base = ${BASE}）"
    detail "检测范围：$(printf '%s' "${CHANGED_CONTRACTS}" | tr '\n' ' ')"
    detail "注：当前为路径/方法/错误码级别的粗粒度检测；字段级 diff 待引入 openapi-diff 后补强"
  fi
fi

summary "check-contract"
