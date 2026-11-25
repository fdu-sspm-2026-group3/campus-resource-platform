#!/usr/bin/env bash
# ==============================================================================
#  契约可用性冒烟（REQ-X-013）
#
#  依据：ADR-0008 §6.2、docs/08 §2 第 ④ 层
#
#  作用：遍历 contracts/*.yaml 中登记的接口，探测路由可达性。
#        不校验响应 schema，也不把未经鉴权的探测当作业务验收。
#
#  ★ 这是「附加项推迟后保留集成诊断能力」的替代手段（ADR-0008 §6.2）。
#    它属阶段 1 的 P0 工作，**不随附加项一并推迟**。
#
#  前置条件：`make up` 已起全栈。服务全部不可达时本脚本判为「未执行」，
#            不是「通过」——STRICT=1 下仍然失败。
#
#  契约先行（R-08）意味着必然存在「契约已登记、实现尚未开始」的窗口。
#  这类接口必须登记在 tests/e2e/smoke-pending.txt，并关联 docs/05 的 GAP 编号：
#    - 登记项返回 404/405/连接失败 → 记为 PENDING（黄色），不算通过
#    - 未登记项返回 404/405        → 记为 FAIL（红色）
#    - 未登记项返回 404 且契约本身声明了 404 → 视为路由存在（详情类接口的正常结果）
#    - 401/403                   → 清单内保持 PENDING；清单外记未验证
#    - 登记项返回 2xx/其他 4xx    → 提示复核清单
#
#  用法：bash tests/e2e/contract-smoke.sh [dev|test|prod]
#        make ct            # 等价于 make check-contract --runtime
#        STRICT=1 bash tests/e2e/contract-smoke.sh   # PENDING 也视为失败
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")/../../scripts" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

ENV="${1:-${ENV:-dev}}"
case "${ENV}" in
  dev|test|prod) ;;
  *) printf '不支持的契约验收环境：使用 dev/test/prod\n' >&2; exit 1 ;;
esac
CONTRACT_PYTHON="${CONTRACT_SCHEMA_PYTHON:-${PYTHON:-python3}}"
PENDING_FILE="tests/e2e/smoke-pending.txt"
GAP_DOC="docs/05-未完成项.md"

# Bash 3.2 compatible — no associative arrays
#
# 端口规则（ADR-0007 §4.1）：dev=1808x / test=2808x / prod=3808x
# ★ 不能把「环境前缀 1」与「服务偏移 81」直接拼接——那会得到 181（特权端口），
#   正确的做法是「环境段 18 + 08 + 服务位 1」= 18081。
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

# 在待实现清单中查找一条记录（命中时输出整行）
pending_line() {
  [ -f "${PENDING_FILE}" ] || return 1
  awk -v s="$1" -v m="$2" -v p="$3" '
    /^[[:space:]]*#/ { next }
    /^[[:space:]]*$/ { next }
    $1 == s && toupper($2) == m && $3 == p { print; exit }
  ' "${PENDING_FILE}"
}

section "契约可用性冒烟（REQ-X-013，ENV=${ENV}）"

if ! have curl; then
  fail "缺少 curl，无法执行冒烟"
  summary "contract-smoke"
fi

# ------------------------------------------------------------------------------
# 0. 校验待实现清单本身（防止用无依据的条目「假装通过」）
# ------------------------------------------------------------------------------
if [ -f "${PENDING_FILE}" ]; then
  bad_pending=0
  lineno=0
  while IFS= read -r line; do
    lineno=$((lineno + 1))
    case "${line}" in
      ''|'#'*) continue ;;
    esac
    if ! printf '%s' "${line}" | grep -qE 'GAP-[0-9]{3}'; then
      fail "${PENDING_FILE}:${lineno} 缺少 GAP 编号"
      bad_pending=$((bad_pending + 1))
      continue
    fi
    gap="$(printf '%s' "${line}" | grep -oE 'GAP-[0-9]{3}' | head -1)"
    if [ -f "${GAP_DOC}" ] && ! grep -q "${gap}" "${GAP_DOC}"; then
      fail "${PENDING_FILE}:${lineno} 引用的 ${gap} 未登记在 ${GAP_DOC}"
      bad_pending=$((bad_pending + 1))
    fi
  done < "${PENDING_FILE}"

  if [ "${bad_pending}" -eq 0 ]; then
    pass "待实现清单格式合法（${PENDING_FILE}）"
  else
    detail "每条待实现接口必须形如：d-space  GET /rooms  # GAP-024 实现未开始"
  fi
fi

total_ops=0
checked=0
failed=0
pending=0
unverified=0
probed=0
unreachable=0
down_services=""

for svc in m1-seat m2-room m3-ticket d-identity d-space d-notify; do
  band="$(env_band "${ENV}")"
  digit="$(svc_digit "${svc}")"
  prefix="$(svc_prefix "${svc}")"

  if [ -z "${band}" ] || [ -z "${digit}" ] || [ -z "${prefix}" ]; then
    continue
  fi

  port="${band}08${digit}"
  origin="http://localhost:${port}"

  service_ops=""
  version_count=0
  for contract in contracts/"${svc}".v[0-9]*.yaml; do
    [ -f "${contract}" ] || continue
    [[ "${contract}" =~ ^contracts/${svc}\.v[0-9]+\.yaml$ ]] || continue
    version_count=$((version_count + 1))
    label="${contract#contracts/}"
    label="${label%.yaml}"
    fallback=""
    if [ "${label}" = "${svc}.v1" ]; then
      label="${svc}"
      fallback="${prefix}"
    fi

  # 抽取契约中登记的「路径 + 方法 + 是否声明 404」
  #
  # 第三列很关键：详情类接口（GET /messages/{id}）对不存在的资源本来就该返回
  # 404，若把它当作「路由不存在」，每个这样的接口都会永久误报。
  ops="$(awk '
    function flush() {
      if (m != "" && p != "") printf "%s %s %d\n", toupper(m), p, has404
      m = ""; has404 = 0
    }
    /^  ["\047]?\/.*:[[:space:]]*$/ {
      flush(); p = $0; sub(/^  /, "", p); sub(/:[[:space:]]*$/, "", p)
      gsub(/^["\047]|["\047]$/, "", p); next
    }
    /^    (get|post|put|patch|delete|head|options):[[:space:]]*$/ { flush(); m = $1; sub(/:$/, "", m); next }
    /^        .404.:[[:space:]]*$/ { if (m != "") has404 = 1; next }
    END { flush() }
  ' "${contract}" | sort -u)"

  if ! ops="$(printf '%s\n' "${ops}" | "${CONTRACT_PYTHON}" -B scripts/contracts/smoke_targets.py \
      --contract "${contract}" --env "${ENV}" --origin "${origin}" --fallback "${fallback}")"; then
    fail "${label}：无法按契约服务器解析当前环境地址"
    failed=$((failed + 1))
    continue
  fi
    if [ -n "${ops}" ]; then
      labeled="$(printf '%s\n' "${ops}" | awk -v label="${label}" '{ print $0, label }')"
      service_ops="${service_ops}${service_ops:+$'\n'}${labeled}"
    fi
  done
  if [ "${version_count}" -eq 0 ]; then
    warn "${svc}：没有版本契约文件"
    continue
  fi
  ops="${service_ops}"

  n_ops="$(printf '%s\n' "${ops}" | grep -c . || true)"
  total_ops=$((total_ops + n_ops))

  if [ "${n_ops}" -eq 0 ]; then
    info "${svc}：契约中尚无登记接口（骨架阶段属正常）"
    continue
  fi

  # 服务可达性
  probed=$((probed + 1))
  if ! curl -fsS --max-time 3 "http://localhost:${port}/actuator/health" >/dev/null 2>&1; then
    info "${svc}：不可达（http://localhost:${port}）"
    unreachable=$((unreachable + 1))
    down_services="${down_services} ${svc}"
    continue
  fi

  while IFS= read -r op; do
    [ -z "${op}" ] && continue
    read -r method path decl404 url label <<< "${op}"

    # 只读接口直接 GET；写接口需要合法请求体，此处仅探测「路由是否存在」
    # （完整校验见 docs/10 的 I-01 块，需配合测试数据隔离方案，GAP-018）
    if ! code="$(curl -gs -o /dev/null -w '%{http_code}' --max-time 5 -X "${method}" "${url}" 2>/dev/null)"; then
      code=000
    fi

    # Existing service entries apply to v1; newer versions have independent inventory keys.
    entry="$(pending_line "${label}" "${method}" "${path}" || true)"

    case "${code}" in
      404)
        if [ -n "${entry}" ]; then
          pending=$((pending + 1))
          info "待实现 ${label} ${method} ${path} —— ${entry#*#}"
        elif [ "${decl404}" = "1" ]; then
          # 契约本身声明了 404（资源不存在），说明路由存在、处理器已生效。
          # 详情类接口（GET /messages/{id}）用不存在的 id 探测必然得到 404，
          # 不能据此判「实现不存在」。
          checked=$((checked + 1))
          info "404 属契约声明（资源不存在）→ 视为路由存在：${label} ${method} ${path}"
        else
          fail "${label} ${method} ${path} → 404（契约登记了但实现不存在，违反 R-08 契约先行）"
          detail "若确实尚未开工，登记到 ${PENDING_FILE} 并关联 docs/05 的 GAP 编号"
          failed=$((failed + 1))
        fi
        ;;
      000|405)
        if [ -n "${entry}" ]; then
          pending=$((pending + 1))
          info "待实现 ${label} ${method} ${path} —— ${entry#*#}"
        else
          case "${code}" in
            000) fail "${label} ${method} ${path} → 连接失败" ;;
            405) fail "${label} ${method} ${path} → 405（方法不匹配）" ;;
          esac
          detail "若确实尚未开工，登记到 ${PENDING_FILE} 并关联 docs/05 的 GAP 编号"
          failed=$((failed + 1))
        fi
        ;;
      401|403)
        if [ -n "${entry}" ]; then
          pending=$((pending + 1))
          info "待实现（鉴权拒绝）${label} ${method} ${path} —— ${entry#*#}"
        else
          unverified=$((unverified + 1))
          info "未验证 ${label} ${method} ${path} → ${code}（鉴权拒绝）"
        fi
        ;;
      5*)
        fail "${label} ${method} ${path} → ${code}（服务端错误）"
        failed=$((failed + 1))
        ;;
      2*|4*)
        checked=$((checked + 1))
        if [ -n "${entry}" ]; then
          warn "${label} ${method} ${path} 返回 ${code}，请复核 ${PENDING_FILE} 的登记"
        fi
        ;;
      *)
        unverified=$((unverified + 1))
        info "未验证 ${label} ${method} ${path} → ${code}（非预期状态）"
        ;;
    esac
  done <<< "${ops}"
done

# ------------------------------------------------------------------------------
# 环境未启动 ≠ 检查通过
# ------------------------------------------------------------------------------
if [ "${probed}" -gt 0 ] && [ "${unreachable}" -eq "${probed}" ]; then
  warn "全部 ${probed} 个已登记契约的服务都不可达：运行时冒烟【未执行】（需要先 make up）"
  detail "这不等于通过。CI 由 e2e 阶段在容器内执行；本地请先 make up 再跑 make ct"
  if [ "${STRICT}" = "1" ]; then
    fail "STRICT=1：不允许跳过运行时冒烟"
  fi
  summary "contract-smoke"
elif [ "${unreachable}" -gt 0 ]; then
  fail "${unreachable}/${probed} 个服务不可达：${down_services# }"
  failed=$((failed + unreachable))
fi

if [ "${total_ops}" -eq 0 ]; then
  warn "全部契约尚无登记接口 —— 填充契约后本检查才会产生效果"
  summary "contract-smoke"
fi

if [ "${failed}" -eq 0 ]; then
  if [ "${checked}" -gt 0 ]; then
    pass "${checked} 个契约操作的路由探测收到预期类别的响应"
  fi
else
  fail "${failed} 个接口不可用（共 ${total_ops} 个）"
  detail "常见原因：契约先行但实现未跟进且未登记待实现清单，或路由前缀与契约不一致"
fi
if [ "${pending}" -gt 0 ]; then
  warn "${pending} 个接口按开发阶段待实现（已登记 ${PENDING_FILE}，非通过）"
fi
if [ "${unverified}" -gt 0 ]; then
  warn "${unverified} 个接口因鉴权拒绝未验证或收到非预期状态，不计入通过"
fi

summary "contract-smoke"
