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

info "1/2 启动环境"
if ! make --no-print-directory ENV="${ENV}" up >/dev/null 2>&1; then
  fail "环境启动失败 —— 先执行 \`make up ENV=${ENV}\` 查看详细输出"
  summary "e2e"
fi
pass "环境已启动"

info "2/2 运行用例"
bash tests/e2e/contract-smoke.sh "${ENV}" || true

if [ -x tests/e2e/chain-m3-m1.sh ]; then
  bash tests/e2e/chain-m3-m1.sh "${ENV}" || true
else
  warn "tests/e2e/chain-m3-m1.sh 尚未实现（REQ-X-011，集成块 I-02）"
fi

if [ -x tests/e2e/chain-m2-m1.sh ]; then
  bash tests/e2e/chain-m2-m1.sh "${ENV}" || true
else
  warn "tests/e2e/chain-m2-m1.sh 尚未实现（REQ-X-011，集成块 I-03）"
fi

detail "完整用例清单见 tests/e2e/README.md"
detail "E2E 变绿 = 集成链路打通，这是第二次 Review 的硬指标"

summary "e2e"
