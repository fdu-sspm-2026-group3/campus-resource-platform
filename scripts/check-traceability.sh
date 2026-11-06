#!/usr/bin/env bash
# ==============================================================================
#  需求追踪矩阵
#
#  依据：REQ-P-025、docs/00 §0.4（需求 ↔ 提交 ↔ 测试 三向追溯）
#
#  三个方向：
#    需求 → 提交   提交正文的 Implements: REQ-XXX-nnn
#    需求 → 测试   测试方法名中的 req_xxx_nnn_*
#    需求 → 状态   docs/00 表格中的状态列
#
#  用法：bash scripts/check-traceability.sh
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

REQ_DOC="docs/00-需求基线与验收清单.md"

section "需求追踪矩阵（REQ-P-025）"

if [ ! -f "${REQ_DOC}" ]; then
  fail "找不到 ${REQ_DOC}"
  summary "check-traceability"
fi

# ------------------------------------------------------------------------------
# 1. 抽取全部需求编号
# ------------------------------------------------------------------------------
ALL_REQS="$(grep -oE 'REQ-[A-Z]+-[0-9]{3}' "${REQ_DOC}" | sort -u)"
TOTAL_REQS="$(printf '%s\n' "${ALL_REQS}" | grep -c . || true)"

if [ "${TOTAL_REQS}" -eq 0 ]; then
  fail "${REQ_DOC} 中未找到任何 REQ-XXX-nnn 编号"
  summary "check-traceability"
fi

info "需求总数：${TOTAL_REQS}"

# 按分区统计
for prefix in M1 M2 M3 D X P A; do
  n="$(printf '%s\n' "${ALL_REQS}" | grep -c "^REQ-${prefix}-" || true)"
  info "  REQ-${prefix}-*  ${n} 条"
done

# ------------------------------------------------------------------------------
# 2. 测试覆盖
# ------------------------------------------------------------------------------
TEST_MARKS="$(find services -path '*/src/test/*' -name '*.java' -not -path '*/target/*' -exec grep -ohE 'req_[a-z0-9]+_[0-9]{3}_[A-Za-z0-9_]+' {} + 2>/dev/null \
  | sed -E 's/^req_([a-z0-9]+)_([0-9]{3})_.*$/REQ-\1-\2/' \
  | tr '[:lower:]' '[:upper:]' \
  | sed -E 's/^REQ-(M|D|X|P|A)([0-9])/REQ-\1\2/' \
  | sort -u || true)"

# 上面 sed 把 m1 → M1、d 前缀需要特殊处理，这里统一用更稳的映射
TEST_MARKS="$(find services -path '*/src/test/*' -name '*.java' -not -path '*/target/*' -exec grep -ohE 'req_(m[123]|didentity|dspace|dnotify|x|p|a)_[0-9]{3}_[A-Za-z0-9_]+' {} + 2>/dev/null \
  | sed -E \
      -e 's/^req_m([123])_([0-9]{3})_.*/REQ-M\1-\2/' \
      -e 's/^req_didentity_([0-9]{3})_.*/REQ-D-\1/' \
      -e 's/^req_dspace_([0-9]{3})_.*/REQ-D-\1/' \
      -e 's/^req_dnotify_([0-9]{3})_.*/REQ-D-\1/' \
      -e 's/^req_x_([0-9]{3})_.*/REQ-X-\1/' \
      -e 's/^req_p_([0-9]{3})_.*/REQ-P-\1/' \
      -e 's/^req_a_([0-9]{3})_.*/REQ-A-\1/' \
  | sort -u || true)"

COVERED="$(printf '%s\n' "${TEST_MARKS}" | grep -c . || true)"
info "测试中标记的需求：${COVERED} 条"

UNCOVERED="$(comm -23 <(printf '%s\n' "${ALL_REQS}") <(printf '%s\n' "${TEST_MARKS}") | grep -v '^$' || true)"
UNCOVERED_N="$(printf '%s\n' "${UNCOVERED}" | grep -c . || true)"

if [ "${COVERED}" -eq 0 ]; then
  warn "尚无任何测试标记需求编号（项目早期属正常，见 docs/00 §0.4）"
elif [ "${UNCOVERED_N}" -eq 0 ]; then
  pass "全部 ${TOTAL_REQS} 条需求均有测试标记"
else
  pct=$((COVERED * 100 / TOTAL_REQS))
  warn "测试覆盖率 ${pct}%（${COVERED}/${TOTAL_REQS}）"
  detail "未覆盖清单（前 40 条）："
  printf '%s\n' "${UNCOVERED}" | head -40 | while IFS= read -r r; do
    [ -n "${r}" ] && detail "  └─ ${r}"
  done
  [ "${UNCOVERED_N}" -gt 40 ] && detail "  ...（另有 $((UNCOVERED_N - 40)) 条）"
fi

# ------------------------------------------------------------------------------
# 3. 提交引用
# ------------------------------------------------------------------------------
COMMIT_REFS="$(git log --format=%B -n 500 2>/dev/null \
  | grep -oE 'REQ-[A-Z]+-[0-9]{3}' | sort -u || true)"
COMMIT_N="$(printf '%s\n' "${COMMIT_REFS}" | grep -c . || true)"

if [ "${COMMIT_N}" -eq 0 ]; then
  warn "提交历史中尚未出现 Implements: REQ-XXX-nnn 引用"
else
  pass "提交历史已引用 ${COMMIT_N} 条需求"
fi

# ------------------------------------------------------------------------------
# 4. 状态列统计（从 docs/00 表格的最后一列读取）
#
# ★ Markdown 表格行以 `|` 结尾，awk -F'|' 切分后 $NF 恒为空字段，
#   直接 print $NF 只会输出若干空行，统计结果显示成一个孤立的数字
#   （实测输出为「63」，既无标签也无含义）。正确取值是 $(NF-1)。
# ------------------------------------------------------------------------------
section "需求状态分布"
# 状态列是自由文本（「已完成（…）」「进行中（…）」都会附带说明），
# 因此不能按整列值聚合，否则每条都是 count=1。
# 改为按**状态关键词**计数：对每条需求的状态单元格做子串匹配。
# 不用 sed/awk 截断括号，因为它们在 Git Bash 下按字节处理，
# 会把 `已完成` 切成残缺字节。关键词匹配是字节安全的。
STATUS_CELLS="$(grep -E '^\| *REQ-[A-Z]+-[0-9]{3} *\|' "${REQ_DOC}" 2>/dev/null \
  | awk -F'|' '{s = $(NF-1); gsub(/^[ \t]+|[ \t]+$/, "", s); print s}' || true)"
STATUSES=""
STATUS_TOTAL=0
for kw in 已完成 进行中 部分实现 待验证 未开始 未启动 待办; do
  n="$(printf '%s\n' "${STATUS_CELLS}" | grep -c "${kw}" 2>/dev/null || true)"
  [ -z "${n}" ] && n=0
  if [ "${n}" -gt 0 ]; then
    STATUSES="${STATUSES}$(printf '%4d  %s\n' "${n}" "${kw}")"$'\n'
    STATUS_TOTAL=$((STATUS_TOTAL + n))
  fi
done
# 未被上述关键词覆盖的，归入「其他」
ALL_ROWS="$(printf '%s\n' "${STATUS_CELLS}" | grep -c . || true)"
[ -z "${ALL_ROWS}" ] && ALL_ROWS=0
if [ "${ALL_ROWS}" -gt "${STATUS_TOTAL}" ]; then
  STATUSES="${STATUSES}$(printf '%4d  %s\n' "$((ALL_ROWS - STATUS_TOTAL))" "其他")"$'\n'
fi
STATUSES="${STATUSES%"${STATUSES##*[![:space:]]}"}"

if [ -n "${STATUSES}" ]; then
  printf '%s\n' "${STATUSES}" | while IFS= read -r l; do
    [ -n "${l}" ] && info "${l}"
  done
else
  info "未能解析状态列（表格格式可能变化）"
fi

# ------------------------------------------------------------------------------
# 5. 未完成项登记一致性
# ------------------------------------------------------------------------------
if [ -f docs/05-未完成项.md ]; then
  gaps="$(grep -oE 'GAP-[0-9]{3}' docs/05-未完成项.md | sort -u | wc -l | tr -d ' ')"
  pass "docs/05-未完成项.md 已登记 ${gaps} 条缺口"
fi

summary "check-traceability"
