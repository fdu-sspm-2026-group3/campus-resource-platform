#!/usr/bin/env bash
# ==============================================================================
#  生产环境回滚：检出目标 tag 的源码并重建，再校验运行版本确实是该 tag
#
#  依据：REQ-P-016、docs/06 §5
#
#  ★ 为什么不是「切镜像 tag」
#    本仓库没有镜像仓库：infra/compose/docker-compose.base.yml 里六个业务服务
#    全部是 `build:` 从源码构建，没有任何 `image:` 字段（唯一带 image 的是
#    postgres:16-alpine）。IMAGE_TAG 在整个 infra/ 里只被一行注释引用。
#    所以「改 IMAGE_TAG 再 up --pull always」实际做的事是：改一个没人读的变量，
#    然后按**当前工作区源码**重新构建 —— 脚本打印「回滚完成」并退出 0，
#    但版本没有变化。这是最坏的一种失败：看起来成功。
#
#    正确做法是让「运行哪个提交」成为可执行的事实：
#      1) git worktree 检出目标 tag（不切主工作区，不吞掉未提交改动）
#      2) 从该工作树构建 —— compose 的 build context 是 `../..`，相对 compose
#         文件位置解析，因此天然指向 tag 的源码，而不是当前分支的源码
#      3) 重建后读 /actuator/info 的 git.commit.id，与 tag 的 commit 比对，
#         不一致就判失败
#
#  ★ 已知限制：Flyway 只向前迁移，回滚不会回滚数据库。
#    若目标版本含破坏性 schema 变更，回滚后应用可能与新 schema 不兼容，
#    因此破坏性变更必须采用「扩展-收缩」两步走（docs/06 §5）。
#
#  ★ 回滚目标必须包含 info.git.commit 配置（v0.1.0 起）。
#    更早的 tag 不暴露 git.commit.id，脚本无法核对版本 —— 此时明确报失败，
#    而不是把「读不到」当成「对上了」。
#
#  用法：bash scripts/rollback.sh v0.2.0
#        make rollback VERSION=v0.2.0
#  排查：KEEP_WORKTREE=1 make rollback VERSION=v0.2.0（保留工作树，不自动清理）
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

TARGET="${1:-}"

if [ -z "${TARGET}" ]; then
  echo "用法：make rollback VERSION=v0.2.0"
  echo
  echo "可用版本（最近 10 个 tag）："
  git tag --sort=-creatordate 2>/dev/null | head -10 | sed 's/^/  /' || echo "  （尚无 tag）"
  exit 1
fi

if ! git rev-parse --verify --quiet "refs/tags/${TARGET}" >/dev/null; then
  fail "找不到 tag：${TARGET}"
  detail "可用 tag：$(git tag --sort=-creatordate 2>/dev/null | head -5 | tr '\n' ' ')"
  summary "rollback"
fi

TARGET_SHA="$(git rev-list -n1 "refs/tags/${TARGET}")"
TARGET_SHORT="$(printf '%s' "${TARGET_SHA}" | cut -c1-7)"

ENV=prod
COMPOSE_DIR="infra/compose"
ENV_FILE="${COMPOSE_DIR}/.env.${ENV}"

if [ ! -f "${ENV_FILE}" ]; then
  fail "缺少 ${ENV_FILE} —— 先运行 \`make env-init\`"
  summary "rollback"
fi

if ! have docker; then
  fail "找不到 docker 命令"
  summary "rollback"
fi

section "生产环境回滚 → ${TARGET}"
info "目标提交：${TARGET_SHA}"
info "机制：检出该 tag 的源码重建（本仓库无镜像仓库，不存在可切换的镜像 tag）"

# ---- 工作树：只读地取出 tag 的源码 --------------------------------------------
#
# 用 worktree 而不是 git checkout：主工作区可能有未提交改动或正在进行的分支，
# checkout 会把它们连带搬走，而回滚恰恰是最不该顺手改动别的东西的操作。
WORKTREE="${REPO_ROOT}/.rollback-worktree"

cleanup() {
  if [ -d "${WORKTREE}" ]; then
    if [ "${KEEP_WORKTREE:-}" = "1" ]; then
      printf "\n  已保留工作树供排查：%s\n  确认后删除：git worktree remove --force %s\n\n" \
        "${WORKTREE}" "${WORKTREE}"
    else
      git worktree remove --force "${WORKTREE}" >/dev/null 2>&1 || rm -rf "${WORKTREE}"
    fi
  fi
  git worktree prune >/dev/null 2>&1 || true
}
trap cleanup EXIT INT TERM

if [ -d "${WORKTREE}" ]; then
  info "清理上次残留的工作树"
  git worktree remove --force "${WORKTREE}" >/dev/null 2>&1 || rm -rf "${WORKTREE}"
fi

if ! git worktree add --detach "${WORKTREE}" "${TARGET_SHA}" >/dev/null 2>&1; then
  fail "无法检出 ${TARGET}（${TARGET_SHORT}）"
  detail "执行 git worktree prune 后重试；仍失败则检查磁盘权限"
  summary "rollback"
fi
pass "已检出 ${TARGET} 到 .rollback-worktree"

BASE_YML="${WORKTREE}/${COMPOSE_DIR}/docker-compose.base.yml"
PROD_YML="${WORKTREE}/${COMPOSE_DIR}/docker-compose.prod.yml"
if [ ! -f "${BASE_YML}" ] || [ ! -f "${PROD_YML}" ]; then
  fail "目标版本缺少 compose 编排文件"
  detail "该 tag 早于 ADR-0007（本地三套 Compose）引入，无法用源码检出方式回滚"
  summary "rollback"
fi

# Git Bash 下 docker 不认 /d/... 形式的路径；cygpath 在 Linux 上不存在，原样返回
docker_path() {
  if have cygpath; then cygpath -w "$1" 2>/dev/null || printf '%s' "$1"; else printf '%s' "$1"; fi
}

# ---- 云端覆盖（与 Makefile 的 CLOUD=1 同一含义）-------------------------------
#
# 云主机上必须叠加资源限制，否则重建出来的容器没有 mem_limit，JVM 会按整机
# 内存取 75% 堆 —— 回滚后服务起来又互相挤爆，比不回滚更糟。
# 但目标 tag 可能早于云端覆盖文件引入，此时只能告警继续：宁可少一层限制，
# 也比因为缺文件而拒绝回滚（把服务留在坏版本上）要好。
CLOUD_ARGS=""
if [ "${CLOUD:-0}" = "1" ]; then
  CLOUD_YML="${WORKTREE}/${COMPOSE_DIR}/docker-compose.cloud.yml"
  if [ -f "${CLOUD_YML}" ]; then
    CLOUD_ARGS="-f $(docker_path "${CLOUD_YML}")"
  else
    warn "目标版本没有 docker-compose.cloud.yml，本次重建不带内存限制"
    detail "若在云主机上执行，请留意 ${TARGET} 是否早于该文件引入"
  fi
fi

# ---- 记录回滚前的版本 --------------------------------------------------------
before_info="$(bash scripts/service-info.sh prod 2>/dev/null \
  | awk '$1 ~ /^(m1-seat|m2-room|m3-ticket|d-identity|d-space|d-notify)$/ {print $1"  "$3"  "$5}')"

# ---- 把「运行哪个提交」写进环境文件 ------------------------------------------
#
# GIT_COMMIT_ID 是**运行时**环境变量（compose 注入），镜像里不烘焙提交号。
# 因此重建前必须把它指向目标 tag 的 commit，否则容器启动后 /actuator/info
# 报告的仍是上一次部署的提交 —— 校验会失败，而那正是我们想要的：
# 宁可报错，也不要一份「版本号写着旧值」的生产环境。
set_env() {
  local key="$1" val="$2" file="$3"
  if grep -qE "^${key}=" "${file}"; then
    sed -i.bak -E "s|^${key}=.*|${key}=${val}|" "${file}" && rm -f "${file}.bak"
  else
    printf '%s=%s\n' "${key}" "${val}" >> "${file}"
  fi
}

set_env GIT_COMMIT_ID "${TARGET_SHA}" "${ENV_FILE}"
set_env GIT_COMMIT_BRANCH "${TARGET}" "${ENV_FILE}"
# IMAGE_TAG 保留写入：当前 compose 不读它，但接镜像仓库后它就是开关。
# 留着并注明，比让下一个读到它的人以为它此刻在生效要好。
set_env IMAGE_TAG "${TARGET}" "${ENV_FILE}"
pass "已把 ${ENV_FILE} 的 GIT_COMMIT_ID 指向 ${TARGET_SHORT}"

# ---- 从 tag 的源码重建 ------------------------------------------------------
section "从 ${TARGET} 的源码重建容器"
info "构建上下文：.rollback-worktree/（${TARGET_SHORT}）"

# common.sh 已启用 pipefail，退出码取的是 docker 的而不是 tail 的。
# 少了这个前提，构建失败会被 tail 吞成 0，脚本就会「成功」地部署一份没建成的镜像。
if docker compose --env-file "${ENV_FILE}" -p csp-prod \
     -f "$(docker_path "${BASE_YML}")" -f "$(docker_path "${PROD_YML}")" \
     ${CLOUD_ARGS} \
     up -d --build 2>&1 | tail -25; then
  pass "容器已按 ${TARGET} 重建"
else
  fail "重建失败 —— 见上方构建日志"
  summary "rollback"
fi

# ---- 校验：运行版本必须等于目标 commit --------------------------------------
#
# 只等「容器起来了」不够。真正的验收是 /actuator/info 报告的提交号与 tag 一致；
# 不查这一步，回滚脚本就退化成「重建了一次」的日志打印器。
section "校验运行版本"

# 不符清单要能带出函数：函数返回后局部变量就没了，用它拼失败原因会变成空字符串，
# 于是「校验失败」四个字没有任何证据支撑。
VERIFY_MISMATCH=""

verify_all() {
  local expect_short="$1" deadline="$2"
  local matched
  while :; do
    matched=0
    VERIFY_MISMATCH=""
    while read -r svc state commit; do
      [ -z "${svc}" ] && continue
      if [ "${state}" = "UP" ] && [ "${commit}" = "${expect_short}" ]; then
        matched=$((matched + 1))
      else
        VERIFY_MISMATCH="${VERIFY_MISMATCH}${svc}  ${state}  ${commit}"$'\n'
      fi
    done <<ROWS
$(bash scripts/service-info.sh prod 2>/dev/null \
  | awk '$1 ~ /^(m1-seat|m2-room|m3-ticket|d-identity|d-space|d-notify)$/ {print $1" "$3" "$5}')
ROWS
    [ "${matched}" -ge 6 ] && return 0
    [ "${SECONDS}" -ge "${deadline}" ] && return 1
    sleep 6
  done
}

if verify_all "${TARGET_SHORT}" $((SECONDS + 240)); then
  pass "6 个服务均运行 ${TARGET_SHORT}"
else
  fail "版本校验未通过：存在未回到 ${TARGET_SHORT} 的服务"
  printf '%s' "${VERIFY_MISMATCH}" | while IFS= read -r line; do
    [ -n "${line}" ] && detail "${line}"
  done
  detail "可能原因：构建/启动未完成、tag 代码启动失败、该 tag 早于 info.git.commit 配置"
  detail "排查：make logs ENV=prod　或　KEEP_WORKTREE=1 重跑以保留工作树"
  summary "rollback"
fi

# ---- 回滚前后对比 ------------------------------------------------------------
section "回滚前后对比"
info "回滚前："
printf '%s\n' "${before_info}" | while IFS= read -r line; do
  [ -n "${line}" ] && detail "${line}"
done
info "回滚后："
bash scripts/service-info.sh prod 2>/dev/null \
  | awk '$1 ~ /^(m1-seat|m2-room|m3-ticket|d-identity|d-space|d-notify)$/ {print $1"  "$3"  "$5}' \
  | while IFS= read -r line; do detail "${line}"; done

pass "回滚完成：${TARGET}（${TARGET_SHORT}）"
detail "登记到 docs/06-发布记录.md §5；数据库未回滚（Flyway 只向前）"
summary "rollback"
