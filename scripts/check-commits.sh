#!/usr/bin/env bash
# ==============================================================================
#  提交规范检查 C-01 ~ C-09
#
#  依据：docs/09-提交与版本管理规范.md §5
#        AGENTS.md R-22 R-23 R-28 R-42 R-43 R-45
#
#  用法：bash scripts/check-commits.sh [<base-ref>] [--full]
#        STRICT=1 bash scripts/check-commits.sh      # 警告也视为失败（发布前）
#
#  范围模式（重要）：
#    PR 模式（默认）  —— 只检查 <base-ref>..HEAD，即本分支新增的提交。
#                        适用于 CI 的 PR 检查：只看"这次 PR 干了什么"。
#                        此时 C-05/C-06/C-07 这三条**统计全组节奏**的指标不适用，
#                        会自动跳过（否则每个 PR 都必然报 100% / 覆盖率极低）。
#    --full 模式       —— 检查从首个提交到 HEAD 的全部历史。
#                        适用于发布前自检、期末展示。STRICT=1 隐含 --full。
#
#  硬门禁：C-01 C-02 C-03 C-04 C-08 C-09
#  警告  ：C-05 C-06 C-07（仅 --full 模式）
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || {
  echo "错误：当前目录不在 git 仓库中。" >&2
  exit 1
}
cd "${REPO_ROOT}" || exit 1

# ---- 参数解析 ----------------------------------------------------------------
FULL_HISTORY=0
BASE_ARG="origin/main"
for arg in "$@"; do
  case "${arg}" in
    --full) FULL_HISTORY=1 ;;
    -*)     ;;                      # 忽略未知选项，保持向后兼容
    *)      BASE_ARG="${arg}" ;;
  esac
done

# 发布前用 STRICT=1：警告视为失败，且必须覆盖全程历史才有意义
[ "${STRICT:-0}" = "1" ] && FULL_HISTORY=1

if [ "${FULL_HISTORY}" -eq 1 ]; then
  BASE="$(git rev-list --max-parents=0 HEAD 2>/dev/null | tail -1)"
  BASE="${BASE:-HEAD}"
else
  BASE="$(resolve_base "${BASE_ARG}")"
fi
RANGE="${BASE}..HEAD"

section "提交规范检查（C-01 ~ C-09）"
info "仓库：${REPO_ROOT}"
info "范围：${RANGE}"
if [ "${FULL_HISTORY}" -eq 1 ]; then
  info "模式：全量历史（C-05/C-06/C-07 生效）"
else
  info "模式：分支范围（C-05/C-06/C-07 跳过，发布前请用 --full 或 STRICT=1）"
fi

TOTAL="$(git rev-list --count "${RANGE}" 2>/dev/null || echo 0)"
NON_MERGE="$(list_commits "${RANGE}" | wc -l | tr -d ' ')"

if [ "${TOTAL}" -eq 0 ]; then
  info "范围内没有提交，跳过全部检查。"
  summary "check-commits"
fi

info "提交数：${TOTAL}（非合并 ${NON_MERGE}）"

# ==============================================================================
# C-01 commitlint 格式
# ==============================================================================
if [ -x node_modules/.bin/commitlint ]; then
  if out="$(node_modules/.bin/commitlint --from "${BASE}" --to HEAD 2>&1)"; then
    pass "C-01 commitlint 格式合规（${TOTAL} 条提交）"
  else
    fail "C-01 commitlint 格式不合规"
    printf '%s\n' "${out}" | head -40 | while IFS= read -r line; do detail "${line}"; done
  fi
elif have npx; then
  warn "C-01 commitlint 未安装（先运行 \`npm install\`），格式检查已跳过"
else
  warn "C-01 未找到 Node 环境，格式检查已跳过"
fi

# ==============================================================================
# C-02 单次提交源码变更 ≤ 400 行
#
# 只统计源码行数（.java / .ts / .vue / .sql）。
# 理由：C-02 针对的是「无法审查的大批量**逻辑**变更」；配置、文档、生成脚本
#       （mvnw）、锁文件的体量由工具决定，不由开发者控制，且本身可通读。
#       见 docs/09 §5 的 C-02 定义。
# ==============================================================================
LINE_LIMIT=400
c02_bad=""
while IFS= read -r sha; do
  [ -z "${sha}" ] && continue
  changed="$(git show --numstat --format='' "${sha}" 2>/dev/null | awk '
    $3 !~ /\.(java|ts|vue|sql)$/     { next }
    $3 ~ /(^|\/)db\/migration\//     { next }
    { n += $1 + $2 }
    END { print n + 0 }')"
  if [ "${changed}" -gt "${LINE_LIMIT}" ]; then
    c02_bad="${c02_bad}${sha:0:8}  ${changed} 行  $(commit_subject "${sha}")"$'\n'
  fi
done < <(list_commits "${RANGE}")

if [ -z "${c02_bad}" ]; then
  pass "C-02 单次提交源码变更均 ≤ ${LINE_LIMIT} 行"
else
  n="$(printf '%s' "${c02_bad}" | grep -c .)"
  fail "C-02 有 ${n} 条提交源码变更超过 ${LINE_LIMIT} 行（AGENTS.md R-23）"
  printf '%s' "${c02_bad}" | while IFS= read -r line; do
    [ -n "${line}" ] && detail "${line}"
  done
fi

# ==============================================================================
# C-03 提交必须含 Implements: / Refs:
# ==============================================================================
c03_bad=""
while IFS= read -r sha; do
  [ -z "${sha}" ] && continue
  body="$(commit_body "${sha}")"
  if ! printf '%s' "${body}" | grep -qE '^(Implements|Refs):[[:space:]]*[A-Za-z0-9_-]+'; then
    c03_bad="${c03_bad}${sha:0:8}  $(commit_subject "${sha}")"$'\n'
  fi
done < <(list_commits "${RANGE}")

if [ -z "${c03_bad}" ]; then
  pass "C-03 全部提交含 Implements:/Refs:（需求可追踪，REQ-P-025）"
else
  n="$(printf '%s' "${c03_bad}" | grep -c .)"
  fail "C-03 有 ${n} 条提交缺少 Implements:/Refs:"
  printf '%s' "${c03_bad}" | head -20 | while IFS= read -r line; do
    [ -n "${line}" ] && detail "${line}"
  done
fi

# ==============================================================================
# C-04 无信息量 subject
# ==============================================================================
BAD_DESC='^(wip|WIP|update|updates|tmp|temp|save|commit|changes?|misc|修改|更新|调整|保存|提交|fix|fixes|test|tests|\.+|-+)$'
c04_bad=""
while IFS= read -r sha; do
  [ -z "${sha}" ] && continue
  desc="$(commit_desc "${sha}")"
  if printf '%s' "${desc}" | grep -qiE "${BAD_DESC}" || [ "${#desc}" -lt 4 ]; then
    c04_bad="${c04_bad}${sha:0:8}  $(commit_subject "${sha}")"$'\n'
  fi
done < <(list_commits "${RANGE}")

if [ -z "${c04_bad}" ]; then
  pass "C-04 无信息量提交 0 条"
else
  n="$(printf '%s' "${c04_bad}" | grep -c .)"
  fail "C-04 有 ${n} 条提交说明无信息量（AGENTS.md R-22）"
  printf '%s' "${c04_bad}" | while IFS= read -r line; do
    [ -n "${line}" ] && detail "${line}"
  done
fi

# ==============================================================================
# C-05 每周提交数 ≥ 3（警告；仅全量历史模式）
#
# 为什么跳过分支范围：PR 只包含分支上的几个提交，若 PR 只有 1~2 个提交，
# 必然报"本周 <3 次"——但那是分支的局部视角，不代表全组的提交节奏。
# 这条指标衡量的是"整个开发周期是否持续提交"，只能在 --full 模式下判断。
# ==============================================================================
if [ "${FULL_HISTORY}" -ne 1 ]; then
  info "C-05 跳过（分支范围模式；发布前用 --full 或 STRICT=1 检查）"
elif [ "${TOTAL}" -gt 0 ]; then
  weekly="$(git log --no-merges --format='%ad' --date=format:'%Y-W%V' "${RANGE}" \
    | sort | uniq -c | awk '{printf "%s %s\n", $2, $1}')"
  low_weeks="$(printf '%s\n' "${weekly}" | awk '$2 < 3 {print $1"（"$2" 次）"}' | grep -c . || true)"
  if [ "${low_weeks}" -eq 0 ]; then
    pass "C-05 每周提交数均 ≥ 3"
  else
    warn "C-05 有 ${low_weeks} 周提交数 < 3（过程健康度指标，见 docs/09 §5）"
    printf '%s\n' "${weekly}" | awk '$2 < 3 {printf "         %s  %s 次\n", $1, $2}'
  fi
fi

# ==============================================================================
# C-06 最后 2 周提交占比 ≤ 30%（警告；仅全量历史模式）
#
# 分支范围内所有提交都在最近 2 周内，占比必然 100%，因此 PR 模式下必须跳过。
# ==============================================================================
if [ "${FULL_HISTORY}" -ne 1 ]; then
  info "C-06 跳过（分支范围模式；发布前用 --full 或 STRICT=1 检查）"
elif [ "${NON_MERGE}" -gt 0 ]; then
  newest_ts="$(git log -1 --format=%ct "${RANGE}" 2>/dev/null || echo 0)"
  if [ "${newest_ts}" -gt 0 ]; then
    cutoff=$((newest_ts - 14 * 86400))
    recent="$(git rev-list --no-merges --since="@${cutoff}" "${RANGE}" 2>/dev/null | wc -l | tr -d ' ')"
    ratio=$((recent * 100 / NON_MERGE))
    if [ "${ratio}" -le 30 ]; then
      pass "C-06 最后 2 周提交占比 ${ratio}%（≤ 30%）"
    else
      warn "C-06 最后 2 周提交占比 ${ratio}%（> 30%，疑似集中提交，任务书明确反对）"
      detail "最近 2 周 ${recent} 次 / 共 ${NON_MERGE} 次"
    fi
  fi
fi

# ==============================================================================
# C-07 需求 → 提交覆盖率（警告；仅全量历史模式）
#
# 单个 PR 只覆盖少数需求（如 2/70），分支范围内算覆盖率必然极低，
# 无法反映"需求是否被逐步实现"。因此 PR 模式跳过。
# 需求是否被实现的判断请用 `make check-traceability`（看测试覆盖）。
# ==============================================================================
REQ_DOC="docs/00-需求基线与验收清单.md"
if [ "${FULL_HISTORY}" -ne 1 ]; then
  info "C-07 跳过（分支范围模式；发布前用 --full 或 STRICT=1 检查）"
elif [ -f "${REQ_DOC}" ]; then
  total_reqs="$(grep -oE 'REQ-[A-Z]+-[0-9]{3}' "${REQ_DOC}" | sort -u | wc -l | tr -d ' ')"
  used_reqs="$(git log --format=%B "${RANGE}" 2>/dev/null \
    | grep -oE 'REQ-[A-Z]+-[0-9]{3}' | sort -u | wc -l | tr -d ' ')"
  if [ "${total_reqs}" -gt 0 ]; then
    pct=$((used_reqs * 100 / total_reqs))
    if [ "${used_reqs}" -ge "${total_reqs}" ]; then
      pass "C-07 需求提交覆盖率 100%（${used_reqs}/${total_reqs}）"
    else
      warn "C-07 需求提交覆盖率 ${pct}%（${used_reqs}/${total_reqs} 条需求被提交提及）"
      detail "未覆盖清单见 \`make check-traceability\`"
    fi
  fi
fi

# ==============================================================================
# C-08 单次提交不跨服务 scope
#
# 所有权单元的定义：
#   services/<svc> ｜ web/src/student ｜ web/src/admin ｜ web/src/shared ｜ contracts（整体算一个单元）
#   注意：web 下按角色（student/admin/shared）划分，不按页面子目录划分
#
# 豁免（docs/09 §5 已声明）：infra / ci / docs / repo 四类 scope 是仓库级资产，
# 天然跨单元（如脚手架、流水线、文档），不参与本检查。
# ==============================================================================
c08_bad=""
while IFS= read -r sha; do
  [ -z "${sha}" ] && continue

  scope="$(commit_scope "${sha}")"
  case "${scope}" in
    infra|ci|docs|repo) continue ;;
  esac

  # 注意：用 sed 而非 awk —— BSD awk（macOS）会在方括号表达式中被 `/` 提前终止正则，
  # 导致 `[^/]` 报 "nonterminated character class"。sed 以 `|` 作分隔符可规避。
  units="$(commit_paths "${sha}" | sed -nE '
    s|^(services/[^/]+)/.*|\1|p
    s|^(web/src/student)/.*|\1|p
    s|^(web/src/admin)/.*|\1|p
    s|^(web/src/shared)/.*|\1|p
    s|^(contracts)/.*|\1|p
  ' | sort -u)"

  n="$(printf '%s\n' "${units}" | grep -c . || true)"
  if [ "${n}" -gt 1 ]; then
    c08_bad="${c08_bad}${sha:0:8}  $(commit_subject "${sha}")"$'\n'
    printf '%s\n' "${units}" | while IFS= read -r u; do
      [ -n "${u}" ] && c08_bad="${c08_bad}             └─ ${u}"$'\n'
    done
  fi
done < <(list_commits "${RANGE}")

if [ -z "${c08_bad}" ]; then
  pass "C-08 无跨服务提交（AGENTS.md R-43；infra/ci/docs/repo 已豁免）"
else
  n="$(printf '%s' "${c08_bad}" | grep -cE '^[0-9a-f]{8}  ')"
  fail "C-08 有 ${n} 条提交跨了多个所有权单元"
  printf '%s' "${c08_bad}" | head -30 | while IFS= read -r line; do
    [ -n "${line}" ] && detail "${line}"
  done
fi

# ==============================================================================
# C-09 ★ test 提交不得包含生产代码（防事后拆分）
# ==============================================================================
c09_bad=""
while IFS= read -r sha; do
  [ -z "${sha}" ] && continue
  subject="$(commit_subject "${sha}")"
  case "${subject}" in
    test\(*|test:*) ;;
    *) continue ;;
  esac
  offending="$(commit_paths "${sha}" | grep -E 'src/main/|db/migration/' || true)"
  if [ -n "${offending}" ]; then
    c09_bad="${c09_bad}${sha:0:8}  ${subject}"$'\n'
    printf '%s\n' "${offending}" | while IFS= read -r p; do
      [ -n "${p}" ] && c09_bad="${c09_bad}             └─ ${p}"$'\n'
    done
  fi
done < <(list_commits "${RANGE}")

if [ -z "${c09_bad}" ]; then
  pass "C-09 test 提交未混入生产代码（无事后拆分迹象）"
else
  n="$(printf '%s' "${c09_bad}" | grep -cE '^[0-9a-f]{8}  ')"
  fail "C-09 有 ${n} 条 test 提交混入了 src/main/ 或 db/migration/"
  detail "这说明测试不是先写的，而是「先写完实现再事后拆分提交」（AGENTS.md R-45）"
  detail "处理方式：revert 重做，拆成 test（红）→ feat（绿）两次提交"
  printf '%s' "${c09_bad}" | head -30 | while IFS= read -r line; do
    [ -n "${line}" ] && detail "${line}"
  done
fi

# ==============================================================================
summary "check-commits"
