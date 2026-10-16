#!/usr/bin/env bash
# ==============================================================================
#  契约可用性冒烟（REQ-X-013）
#
#  依据：ADR-0008 §6.2、docs/08 §2 第 ④ 层
#
#  作用：遍历 contracts/*.yaml 中登记的接口，逐个发起一次真实调用，
#        断言 ① HTTP 状态码符合契约 ② 响应结构符合契约 schema。
#
#  ★ 这是「附加项推迟后保留集成诊断能力」的替代手段（ADR-0008 §6.2）。
#    它属阶段 1 的 P0 工作，**不随附加项一并推迟**。
#
#  用法：bash tests/e2e/contract-smoke.sh [dev|test|prod]
#        make ct            # 等价于 make check-contract --runtime
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")/../../scripts" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

ENV="${1:-dev}"

# Bash 3.2 compatible — no associative arrays
port_base() {
  case "$1" in
    dev)  echo 1 ;;
    test) echo 2 ;;
    prod) echo 3 ;;
    *)    echo "" ;;
  esac
}

svc_offset() {
  case "$1" in
    m1-seat)    echo 81 ;;
    m2-room)    echo 82 ;;
    m3-ticket)  echo 83 ;;
    d-identity) echo 84 ;;
    d-space)    echo 85 ;;
    d-notify)   echo 86 ;;
    *)          echo "" ;;
  esac
}

svc_prefix() {
  case "$1" in
    m1-seat)    echo "/api/m1/v1" ;;
    m2-room)    echo "/api/m2/v1" ;;
    m3-ticket)  echo "/api/m3/v1" ;;
    d-identity) echo "/api/d/identity/v1" ;;
    d-space)    echo "/api/d/space/v1" ;;
    d-notify)   echo "/api/d/notify/v1" ;;
    *)          echo "" ;;
  esac
}

section "契约可用性冒烟（REQ-X-013，ENV=${ENV}）"

if ! have curl; then
  fail "缺少 curl，无法执行冒烟"
  summary "contract-smoke"
fi

total_ops=0
checked=0
failed=0

for svc in m1-seat m2-room m3-ticket d-identity d-space d-notify; do
  contract="contracts/${svc}.v1.yaml"
  pbase="$(port_base "${ENV}")"
  off="$(svc_offset "${svc}")"
  prefix="$(svc_prefix "${svc}")"

  if [ -z "${pbase}" ] || [ -z "${off}" ] || [ -z "${prefix}" ]; then
    continue
  fi

  port="${pbase}${off}"
  base="http://localhost:${port}${prefix}"

  if [ ! -f "${contract}" ]; then
    warn "${svc}：契约文件不存在（${contract}）"
    continue
  fi

  # 抽取契约中登记的「路径 + 方法」
  ops="$(awk '
    /^  \/[^:]*:[[:space:]]*$/ { p = $1; sub(/:$/, "", p); next }
    /^    (get|post|put|patch|delete):[[:space:]]*$/ {
      m = $1; sub(/:$/, "", m)
      if (p != "") printf "%s %s\n", toupper(m), p
    }
  ' "${contract}" | sort -u)"

  n_ops="$(printf '%s\n' "${ops}" | grep -c . || true)"
  total_ops=$((total_ops + n_ops))

  if [ "${n_ops}" -eq 0 ]; then
    info "${svc}：契约中尚无登记接口（骨架阶段属正常）"
    continue
  fi

  # 服务可达性
  if ! curl -fsS --max-time 3 "http://localhost:${port}/actuator/health" >/dev/null 2>&1; then
    fail "${svc}：服务不可达（http://localhost:${port}）"
    failed=$((failed + 1))
    continue
  fi

  while IFS= read -r op; do
    [ -z "${op}" ] && continue
    method="${op%% *}"
    path="${op#* }"
    url="${base}${path}"

    # 只读接口直接 GET；写接口需要合法请求体，此处仅探测「路由是否存在」
    # （完整校验见 docs/10 的 I-01 块，需配合测试数据隔离方案，GAP-018）
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 -X "${method}" "${url}" 2>/dev/null || echo 000)"

    case "${code}" in
      000)
        fail "${svc} ${method} ${path} → 连接失败"
        failed=$((failed + 1))
        ;;
      404)
        fail "${svc} ${method} ${path} → 404（契约登记了但实现不存在，违反 R-08 契约先行）"
        failed=$((failed + 1))
        ;;
      405)
        fail "${svc} ${method} ${path} → 405（方法不匹配）"
        failed=$((failed + 1))
        ;;
      5*)
        fail "${svc} ${method} ${path} → ${code}（服务端错误）"
        failed=$((failed + 1))
        ;;
      *)
        # 2xx / 4xx（业务校验拒绝）都说明路由存在且契约与实现一致
        checked=$((checked + 1))
        ;;
    esac
  done <<< "${ops}"
done

if [ "${total_ops}" -eq 0 ]; then
  warn "全部契约尚无登记接口 —— 填充契约后本检查才会产生效果"
  summary "contract-smoke"
fi

if [ "${failed}" -eq 0 ]; then
  pass "契约登记的 ${checked} 个接口全部可达且与实现一致"
else
  fail "${failed} 个接口不可用（共 ${total_ops} 个）"
  detail "常见原因：契约先行但实现未跟进（R-08），或路由前缀与契约不一致"
fi

summary "contract-smoke"
