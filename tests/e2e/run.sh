#!/usr/bin/env bash
# ==============================================================================
#  E2E 统一入口
#
#  依据：REQ-X-011（跨模块端到端集成测试）、docs/10 §8（集成块 I-01 ~ I-03）
#
#  用法：make e2e
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")/../../scripts" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

ENV="${ENV:-test}"

section "E2E 集成测试（ENV=${ENV}）"

# 必需用例缺失时不启动环境，也不把契约冒烟当成整条业务链路的结果。
CHAINS=(chain-m3-m1 chain-m2-m1)
for chain in "${CHAINS[@]}"; do
  if [ ! -f "tests/e2e/${chain}.sh" ] || [ ! -x "tests/e2e/${chain}.sh" ]; then
    fail "必需用例 tests/e2e/${chain}.sh 缺失或不可执行（REQ-X-011）"
  fi
done
[ "${FAILED}" -eq 0 ] || summary "e2e"

info "1/2 启动环境"
if ! make --no-print-directory ENV="${ENV}" up >/dev/null 2>&1; then
  fail "环境启动失败 —— 先执行 \`make up ENV=${ENV}\` 查看详细输出"
  summary "e2e"
fi
pass "环境已启动"

# ★ 子脚本的退出码必须向上传播。
#   历史上每个调用都套了 `|| true`，导致无论接口挂没挂，最后都打印「E2E 变绿」——
#   REQ-X-011 的「E2E 变绿 = 集成链路打通」因此完全失去约束力。
info "2/2 运行用例"

if bash tests/e2e/contract-smoke.sh "${ENV}"; then
  pass "契约路由探测完成（覆盖情况以上方明细为准）"
else
  fail "契约可用性冒烟失败（见上方明细）"
fi

for chain in "${CHAINS[@]}"; do
  if bash "tests/e2e/${chain}.sh" "${ENV}"; then
    pass "${chain} 链路通过"
  else
    fail "${chain} 链路失败（见上方明细）"
  fi
done

detail "完整用例清单见 tests/e2e/README.md"
detail "E2E 变绿 = 集成链路打通，这是第二次 Review 的硬指标"

summary "e2e"
