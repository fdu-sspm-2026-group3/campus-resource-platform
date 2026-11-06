#!/usr/bin/env bash
# ==============================================================================
#  伪测试扫描
#
#  依据：AGENTS.md R-16 R-17 R-18 R-19、docs/08 §6
#
#  AI 最典型的失效模式：生成「看起来完整但什么都没测」的测试。
#  本脚本把 docs/08 §6.1 的规则 PT-01 ~ PT-09 变成可执行检查。
#
#  用法：bash scripts/check-fake-tests.sh
# ==============================================================================

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

REPO_ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || exit 1
cd "${REPO_ROOT}" || exit 1

section "伪测试扫描（docs/08 §6.1）"

TEST_FILES="$(find services -path '*/src/test/*' -name '*.java' -not -path '*/target/*' 2>/dev/null | sort)"

if [ -z "${TEST_FILES}" ]; then
  warn "尚未发现测试文件（services/*/src/test/**/*.java）"
  summary "check-fake-tests"
fi

FILE_COUNT="$(printf '%s\n' "${TEST_FILES}" | grep -c . || true)"
info "扫描测试文件：${FILE_COUNT} 个"

# ==============================================================================
# PT-01 断言常量
# ==============================================================================
pt01="$(grep -nE 'assert(True|False)\((true|false)\)|assertEquals\([[:space:]]*([0-9]+|"[^"]*")[[:space:]]*,[[:space:]]*\3[[:space:]]*\)' ${TEST_FILES} 2>/dev/null || true)"
if [ -z "${pt01}" ]; then
  pass "PT-01 未发现断言常量的测试"
else
  fail "PT-01 发现断言常量（断言与实现无关，永远通过）"
  printf '%s\n' "${pt01}" | head -20 | while IFS= read -r l; do detail "${l}"; done
fi

# ==============================================================================
# PT-02 测试方法数与断言数不匹配
# ==============================================================================
pt02=""
while IFS= read -r f; do
  [ -z "${f}" ] && continue
  # @Test 必须不是 @Testcontainers / @TestMethodOrder 等的前缀
  tests="$(grep -cE '@Test([[:space:]]|$)' "${f}" || true)"
  # MockMvc ResultMatcher/ResultMatcher[] are executable assertions too.
  asserts="$(grep -cE 'assert(That|True|False|Equals|NotNull|Null|Throws|DoesNotThrow|InstanceOf|All|ArrayEquals)|andExpect(All)?[[:space:]]*\(|verify\(|expectThrows\(|expect\(' "${f}" || true)"
  if [ "${tests}" -gt 0 ] && [ "${asserts}" -lt "${tests}" ]; then
    pt02="${pt02}${f}  @Test=${tests} 断言=${asserts}"$'\n'
  fi
done <<< "${TEST_FILES}"

if [ -z "${pt02}" ]; then
  pass "PT-02 每个测试文件的方法数 ≤ 断言数"
else
  fail "PT-02 存在「测试方法多于断言」的文件（疑似空测试）"
  printf '%s' "${pt02}" | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
fi

# ==============================================================================
# PT-04 空 catch（吞异常）
# ==============================================================================
pt04="$(grep -rnzE 'catch[[:space:]]*\([^)]*\)[[:space:]]*\{[[:space:]]*(//[^\n]*)?[[:space:]]*\}' ${TEST_FILES} 2>/dev/null \
  | tr '\0' '\n' | grep -v '^$' || true)"
if [ -z "${pt04}" ]; then
  pass "PT-04 未发现空 catch 块"
else
  fail "PT-04 发现空 catch 块（吞异常，AGENTS.md R-16）"
  printf '%s\n' "${pt04}" | head -20 | while IFS= read -r l; do detail "${l}"; done
fi

# ==============================================================================
# PT-05 @Disabled 必须登记到 docs/05
# ==============================================================================
pt05="$(grep -rnE '@(Disabled|Ignore)' ${TEST_FILES} 2>/dev/null || true)"
if [ -z "${pt05}" ]; then
  pass "PT-05 无被跳过的测试"
else
  # 允许：同文件或上一行含 GAP- 编号（登记在 docs/05）
  unregistered=""
  while IFS= read -r l; do
    [ -z "${l}" ] && continue
    file="${l%%:*}"
    line="${l#*:}"; line="${line%%:*}"
    ctx="$(sed -n "$((line > 2 ? line - 2 : 1)),$((line + 1))p" "${file}" 2>/dev/null || true)"
    printf '%s' "${ctx}" | grep -qE 'GAP-[0-9]{3}' || unregistered="${unregistered}${l}"$'\n'
  done <<< "${pt05}"

  if [ -z "${unregistered}" ]; then
    pass "PT-05 被跳过的测试均已登记 GAP 编号"
  else
    fail "PT-05 存在未登记的被跳过测试（AGENTS.md R-20）"
    printf '%s' "${unregistered}" | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
    detail "处理方式：在 @Disabled 上方注明 GAP-编号，并在 docs/05-未完成项.md 登记"
  fi
fi

# ==============================================================================
# PT-06 H2 依赖（AGENTS.md R-18：必须用 Testcontainers 起真实 PostgreSQL）
# ==============================================================================
pt06="$(grep -rInE '(com\.h2database|jdbc:h2)' \
          --include='*.java' --include='*.xml' --include='*.yml' --include='*.yaml' --include='*.properties' \
          services pom.xml 2>/dev/null | grep -v '/target/' || true)"
if [ -z "${pt06}" ]; then
  pass "PT-06 未发现 H2（测试使用真实 PostgreSQL）"
else
  fail "PT-06 发现 H2 依赖或连接串（AGENTS.md R-18 禁止）"
  printf '%s\n' "${pt06}" | head -20 | while IFS= read -r l; do detail "${l}"; done
fi

# ==============================================================================
# PT-07 疑似 mock 掉被测逻辑本身（警告，需人工确认）
# ==============================================================================
pt07=""
while IFS= read -r f; do
  [ -z "${f}" ] && continue
  # 测试类名 XxxTest → 被测类名 Xxx；若测试中 mock 了同包下 Xxx 的关键协作方，此处只做粗筛
  base="$(basename "${f}" .java)"
  case "${base}" in
    *Test) subject="${base%Test}" ;;
    *)     continue ;;
  esac
  # 粗筛：测试里同时出现 mock( 与「与被测类同名的 domain/application 类」
  if grep -qE 'mock\(' "${f}" 2>/dev/null; then
    hits="$(grep -nE "mock\([A-Za-z]*(${subject}|Calculator|Service|Repository)\.class\)" "${f}" 2>/dev/null || true)"
    [ -n "${hits}" ] && pt07="${pt07}${f}: ${hits}"$'\n'
  fi
done <<< "${TEST_FILES}"

if [ -z "${pt07}" ]; then
  pass "PT-07 未发现明显的「mock 被测逻辑」迹象"
else
  warn "PT-07 疑似 mock 了被测逻辑本身，需人工确认（AGENTS.md R-17）"
  printf '%s' "${pt07}" | head -20 | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
fi

# ==============================================================================
# PT-08 测试方法名必须含需求编号 req_xxx_nnn_*
#
# ★ 只检查**真正的测试方法**，不检查辅助方法。
#   早期实现用 `grep -oE 'void xxx('` 抓所有 void 方法，把 @BeforeEach /
#   @DynamicPropertySource 辅助方法（properties / stop / resetState / prepare …）
#   也当成测试方法，实测误报 59 处，导致 STRICT=1 下发布门禁永远失败——
#   门禁红在假问题上，真正的漏测反而没人看。
#   判据：方法签名前紧邻的注解是 @Test / @ParameterizedTest / @RepeatedTest
#   / @TestFactory。
# ==============================================================================
pt08=""
while IFS= read -r f; do
  [ -z "${f}" ] && continue
  # 1) 取标记为测试的注解行，2) 向下找最近的方法签名，3) 抽出方法名
  while IFS= read -r m; do
    [ -z "${m}" ] && continue
    case "${m}" in
      req_*) ;;
      *) pt08="${pt08}${f}  ${m}"$'\n' ;;
    esac
  done < <(awk '
      /@(Test|ParameterizedTest|RepeatedTest|TestFactory)[[:space:]]*$/ { armed = 1; next }
      armed && /^[[:space:]]*(public|private|protected|static|final|void|async|[A-Za-z])/ {
        if (match($0, /void[[:space:]]+[A-Za-z0-9_]+[[:space:]]*\(/)) {
          s = substr($0, RSTART + 4, RLENGTH - 5)
          gsub(/[[:space:]]+/, "", s)
          print s
        }
        armed = 0
      }
    ' "${f}" 2>/dev/null)
done <<< "${TEST_FILES}"

if [ -z "${pt08}" ]; then
  pass "PT-08 测试方法名均含 req_ 前缀（AGENTS.md R-19）"
else
  n="$(printf '%s' "${pt08}" | grep -c .)"
  warn "PT-08 有 ${n} 个测试方法名不含 req_ 前缀（追踪矩阵将无法扫描）"
  printf '%s' "${pt08}" | head -20 | while IFS= read -r l; do [ -n "${l}" ] && detail "${l}"; done
fi

summary "check-fake-tests"
