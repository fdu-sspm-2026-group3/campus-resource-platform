#!/usr/bin/env bash
# ==============================================================================
#  环境预检：Docker / Java / Node / 端口占用 / 资源
#
#  用法：bash scripts/doctor.sh
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

section "环境预检"

# ---- Docker ------------------------------------------------------------------
if have docker; then
  ver="$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '')"
  if [ -n "${ver}" ]; then
    pass "Docker 守护进程可用（server ${ver}）"
  else
    fail "Docker 已安装但守护进程未运行 —— 请先启动 Docker Desktop"
  fi
else
  fail "未找到 docker 命令 —— 请安装 Docker Desktop"
fi

if docker compose version >/dev/null 2>&1; then
  pass "docker compose v2 可用（$(docker compose version --short 2>/dev/null)）"
else
  fail "docker compose v2 不可用 —— 本项目依赖 compose v2 语法"
fi

# ---- Java --------------------------------------------------------------------
if have java; then
  jv="$(java -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/')"
  if [ "${jv:-0}" -ge 17 ] 2>/dev/null; then
    pass "Java ${jv}"
  else
    fail "Java 版本过低（当前 ${jv:-未知}，需要 17+）"
  fi
else
  fail "未找到 java —— 需要 JDK 17+"
fi

if have mvn || [ -x ./mvnw ]; then
  pass "Maven 可用（$(./mvnw -v 2>/dev/null | head -1 || mvn -v 2>/dev/null | head -1)）"
else
  warn "未找到 maven 与 mvnw —— 无法在宿主机编译（仍可用容器构建）"
fi

# ---- Node --------------------------------------------------------------------
if have node; then
  nv="$(node -v | sed 's/v//' | cut -d. -f1)"
  if [ "${nv:-0}" -ge 20 ] 2>/dev/null; then
    pass "Node $(node -v)"
  else
    warn "Node 版本偏低（当前 $(node -v)，建议 20+）"
  fi
else
  warn "未找到 node —— commitlint 与前端构建将不可用"
fi

# ---- 资源 --------------------------------------------------------------------
if have docker && docker info >/dev/null 2>&1; then
  mem_bytes="$(docker info --format '{{.MemTotal}}' 2>/dev/null || echo 0)"
  mem_gb=$((mem_bytes / 1024 / 1024 / 1024))
  if [ "${mem_gb}" -ge 6 ]; then
    pass "Docker 可用内存 ${mem_gb} GB（三套环境建议 ≥ 8 GB）"
  else
    warn "Docker 可用内存仅 ${mem_gb} GB —— 同时起三套环境（约 24 容器）可能不足"
  fi
fi

# ---- 端口占用 ----------------------------------------------------------------
section "端口占用检查"

check_port() {
  local port="$1" label="$2"
  local holder=""

  # ★ 端口被「本项目自己的容器」占用是正常状态（服务已在跑），不是问题。
  #   原实现只查端口是否 LISTEN，导致 make up 之后再跑 make doctor 会 8 项全红，
  #   让「预检」在最需要它的时刻（演示前）给出误导性结论。
  if have docker; then
    holder="$(docker ps --filter "publish=${port}" --format '{{.Names}}' 2>/dev/null | head -1)"
    case "${holder}" in
      csp-*)
        pass "端口 ${port}（${label}）已由本项目容器 ${holder} 占用"
        return 0
        ;;
    esac
  fi

  if have lsof; then
    if lsof -nP -iTCP:"${port}" -sTCP:LISTEN >/dev/null 2>&1; then
      local who
      who="$(lsof -nP -iTCP:"${port}" -sTCP:LISTEN 2>/dev/null | awk 'NR==2 {print $1}')"
      fail "端口 ${port}（${label}）已被其他进程占用：${who}"
    fi
  elif have nc; then
    nc -z 127.0.0.1 "${port}" >/dev/null 2>&1 && fail "端口 ${port}（${label}）已被占用"
  fi
}

check_port 15432 "dev PostgreSQL"
check_port 25432 "test PostgreSQL"
check_port 35432 "prod PostgreSQL"
check_port 18080 "dev 前端"
check_port 28080 "test 前端"
check_port 38080 "prod 前端"
for p in 18081 18082 18083 18084 18085 18086; do check_port "$p" "dev 服务"; done

info "（未列出的端口表示空闲）"

# ---- 文件完整性 --------------------------------------------------------------
section "仓库完整性检查"

for f in AGENTS.md CODEOWNERS Makefile pom.xml contracts services web infra .github scripts tests; do
  if [ -e "${f}" ]; then
    :
  else
    fail "缺少 ${f}"
  fi
done
pass "仓库结构完整"

for f in infra/compose/.env.dev infra/compose/.env.test infra/compose/.env.prod; do
  [ -f "${f}" ] || info "未生成 ${f}（运行 \`make env-init\`）"
done

summary "doctor"
