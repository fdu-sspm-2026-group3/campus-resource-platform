#!/usr/bin/env bash
# ==============================================================================
#  跨库访问扫描
#
#  依据：AGENTS.md R-05（禁止跨服务访问数据库）
#        一个服务只允许连接自己的 database
#
#  用法：bash scripts/check-cross-db.sh
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

section "跨库访问扫描（AGENTS.md R-05）"

# Bash 3.2 compatible — no associative arrays
svc_db() {
  case "$1" in
    m1-seat)    echo "db_m1" ;;
    m2-room)    echo "db_m2" ;;
    m3-ticket)  echo "db_m3" ;;
    d-identity) echo "db_d_identity" ;;
    d-space)    echo "db_d_space" ;;
    d-notify)   echo "db_d_notify" ;;
    *)          echo "" ;;
  esac
}

ALL_DBS="db_m1|db_m2|db_m3|db_d_identity|db_d_space|db_d_notify"

violations=0
checked=0

for svc in m1-seat m2-room m3-ticket d-identity d-space d-notify; do
  dir="services/${svc}"
  [ -d "${dir}" ] || continue
  checked=$((checked + 1))

  own="$(svc_db "${svc}")"
  [ -n "${own}" ] || continue

  # 排除 target/ 与测试资源中的 Testcontainers 配置（测试会起独立容器，允许显式指定库名）
  #
  # ★ 库名匹配不能带 \b：库名实际写作 db_m1_dev / db_d_notify_dev，
  #   `db_m1` 后面紧跟的 `_` 属于 word 字符，`\b` 在 `1_` 之间不成立，
  #   带 \b 的正则对 `DB_NAME: db_m1_dev` 这种真实写法**完全不命中**。
  #   同理 `DB_NAME=` 只匹配 shell 写法，漏掉 YAML / properties 的 `DB_NAME:`。
  #   正确做法：库名后允许 `_` 或非字母字符或行尾。
  hits="$(grep -rInE '(jdbc:postgresql://[^[:space:]]*/|databaseName=|DB_NAME[=:]|db_(m[123]|d_(identity|space|notify))(_|[^a-z]|$))' \
            "${dir}" \
            --include='*.java' --include='*.yml' --include='*.yaml' \
            --include='*.properties' --include='*.xml' --include='*.sql' --include='*.sh' \
            --exclude-dir=target \
          2>/dev/null \
          | grep -oE "${ALL_DBS}" \
          | sort -u \
          | grep -v "^${own}$" || true)"

  if [ -n "${hits}" ]; then
    violations=$((violations + 1))
    fail "services/${svc}/ 引用了其他服务的 database"
    detail "本服务只允许使用 ${own}_*，实际出现："
    printf '%s\n' "${hits}" | while IFS= read -r h; do
      [ -n "${h}" ] && detail "  └─ ${h}"
    done
  fi
done

if [ "${violations}" -eq 0 ]; then
  pass "未发现跨库访问（已扫描 ${checked} 个服务）"
else
  fail "共 ${violations} 个服务存在跨库引用"
  detail "跨模块取数只能通过 HTTP 契约（AGENTS.md R-09 / R-10）"
fi

# ==============================================================================
# 附加检查：服务配置中不得出现其他服务的宿主机端口
# ==============================================================================
section "跨服务直连端口扫描"

svc_ports() {
  case "$1" in
    m1-seat)    echo "18081 28081 38081" ;;
    m2-room)    echo "18082 28082 38082" ;;
    m3-ticket)  echo "18083 28083 38083" ;;
    d-identity) echo "18084 28084 38084" ;;
    d-space)    echo "18085 28085 38085" ;;
    d-notify)   echo "18086 28086 38086" ;;
    *)          echo "" ;;
  esac
}

port_hits=0
for svc in m1-seat m2-room m3-ticket d-identity d-space d-notify; do
  dir="services/${svc}"
  [ -d "${dir}" ] || continue

  found=""
  for other in m1-seat m2-room m3-ticket d-identity d-space d-notify; do
    [ "${other}" = "${svc}" ] && continue
    other_ports="$(svc_ports "${other}")"
    [ -n "${other_ports}" ] || continue
    for port in ${other_ports}; do
      # 只在「看起来像服务地址」的上下文里匹配，避免误报（如文档注释里的端口表）
      if grep -rInE "(https?://[a-zA-Z0-9._-]+:${port}\\b|localhost:${port}\\b|127\\.0\\.0\\.1:${port}\\b)" \
           "${dir}" --include='*.java' --include='*.yml' --include='*.yaml' --include='*.properties' \
           --exclude-dir=target >/dev/null 2>&1; then
        found="${found}${other}:${port} "
      fi
    done
  done

  if [ -n "${found}" ]; then
    port_hits=$((port_hits + 1))
    warn "services/${svc}/ 出现其他服务的直连端口：${found}"
    detail "跨服务调用请通过服务名（compose 网络）而非宿主机端口"
  fi
done

if [ "${port_hits}" -eq 0 ]; then
  pass "未发现硬编码的跨服务宿主机端口"
fi

summary "check-cross-db"
