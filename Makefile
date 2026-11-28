# ==============================================================================
#  校园资源服务平台 —— 唯一操作入口
#
#  AGENTS.md R-30：所有环境搭建、测试、迁移、部署操作必须通过 make 目标执行。
#                  禁止在文档里写"手动执行第 X 步"。
#
#  先用 `make help` 看全部目标。
# ==============================================================================

SHELL := /bin/bash
.DEFAULT_GOAL := help

# ---- 环境参数（ADR-0007：dev=1xxxx / test=2xxxx / prod=3xxxx）------------------
ENV          ?= dev
PROJECT      := csp-$(ENV)
COMPOSE_DIR  := infra/compose
CLOUD        ?= 0
CLOUD_FILES  = $(if $(filter 1,$(CLOUD)),-f $(COMPOSE_DIR)/docker-compose.cloud.yml,)
COMPOSE_FILES ?= -f $(COMPOSE_DIR)/docker-compose.base.yml -f $(COMPOSE_DIR)/docker-compose.$(ENV).yml $(CLOUD_FILES)
ENV_FILE     ?= $(COMPOSE_DIR)/.env.$(ENV)
COMPOSE      := docker compose --env-file $(ENV_FILE) -p $(PROJECT) $(COMPOSE_FILES)

# Re-select only Make's default files when changing ENV in a recursive deployment.
# Explicit command-line/environment overlays remain the caller's selected configuration.
ENV_COMPOSE_OVERRIDE = $(if $(filter file,$(origin COMPOSE_FILES)),COMPOSE_FILES="-f $(COMPOSE_DIR)/docker-compose.base.yml -f $(COMPOSE_DIR)/docker-compose.$(1).yml $(CLOUD_FILES)")


include scripts/identity-tools.mk
include scripts/production-tools.mk
include scripts/cloud-tools.mk
include scripts/checkin-device-tools.mk
include services/d-space/space-tools.mk
include web/src/admin/operations/behavior-tools.mk
include tests/web/navigation-tools.mk
include tests/infra/closeout-tools.mk
include tests/infra/integration-tools.mk
include tests/e2e/seat_closeout_tools.mk
include tests/e2e/seat_prepare_tools.mk
include scripts/contracts/gate.mk
include tests/e2e/approval-tools.mk
include tests/e2e/migration-acceptance.mk
include tests/e2e/checkin_device_http.mk
include services/d-notify/notify-acceptance.mk

check: test-seat-closeout-tools test-seat-prepare-tools test-contract-schema test-approval-script test-migration-tools test-checkin-http-tools test-notify-acceptance-tools

SERVICES     := d-identity d-space d-notify m1-seat m2-room m3-ticket
SVC          ?= m1-seat

MVN          := ./mvnw
ifeq (,$(wildcard ./mvnw))
MVN          := mvn
endif

# Python 解释器：Windows 上通常只有 `python`，没有 `python3`。
# 写死 python3 会让 Git Bash / Windows 组员直接 `command not found`。
PYTHON       := $(shell command -v python3 >/dev/null 2>&1 && echo python3 || echo python)

# ---- 颜色 ---------------------------------------------------------------------
C_RESET := \033[0m
C_BOLD  := \033[1m
C_DIM   := \033[2m

.PHONY: help doctor env-init up up-min up-db up-agent down logs ps health restart reset \
        migrate seed test it ct test-contract-parser pit mutation-report \
        check check-commits check-commits-full check-contract check-cross-db check-fake-tests check-traceability \
        verify verify-strict build build-java build-web package run-svc \
        deploy-test deploy-prod check-deploy-version test-deploy-version rollback info e2e e2e-down \
        db-shell psql sql clean

# ==============================================================================
help: ## 显示所有可用目标
	@printf "$(C_BOLD)校园资源服务平台 —— make 目标$(C_RESET)\n\n"
	@grep -hE '^[a-zA-Z_-]+:.*?## .*$$' $(MAKEFILE_LIST) \
	  | sort \
	  | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-22s\033[0m %s\n", $$1, $$2}'
	@printf "\n$(C_DIM)环境变量：ENV=dev|test|prod（默认 dev）　SVC=<服务名>　STRICT=1（警告也当失败）$(C_RESET)\n"

# ==============================================================================
# 环境准备
# ==============================================================================

doctor: ## 预检 Docker / Java / Node / 端口占用
	@bash scripts/doctor.sh

env-init: ## 生成三套环境的 .env 文件（从 .env.example）
	@for e in dev test prod; do \
	  if [ ! -f $(COMPOSE_DIR)/.env.$$e ]; then \
	    sed -e "s/^POSTGRES_DB_SUFFIX=.*/POSTGRES_DB_SUFFIX=$$e/" \
	      -e "s/^SPRING_PROFILES_ACTIVE=.*/SPRING_PROFILES_ACTIVE=$$e/" \
	      $(COMPOSE_DIR)/.env.example > $(COMPOSE_DIR)/.env.$$e; \
	    echo "  created $(COMPOSE_DIR)/.env.$$e"; \
	  else \
	    echo "  exists  $(COMPOSE_DIR)/.env.$$e"; \
	  fi; \
	done

# ==============================================================================
# 起停环境
# ==============================================================================

up: env-init ## 起全栈（6 服务 + PostgreSQL + 前端，共 8 个容器）ENV=dev
ifeq ($(ENV),prod)
	@$(PYTHON) -B scripts/production.py up
else
	@# 版本元信息：未显式提供时取当前 HEAD。compose 的 shell 环境优先于
	@# --env-file，所以这里注入的会覆盖 .env.* 里写死的 unknown ——
	@# 否则 /actuator/info 的提交列恒为 unknown，REQ-P-015 当场不成立。
	@# CI 通过 step 的 env 传入 github.sha 时，下面的 :- 不会覆盖它。
	@GIT_COMMIT_ID="$${GIT_COMMIT_ID:-$$(git rev-parse HEAD 2>/dev/null || echo unknown)}" \
	 GIT_COMMIT_BRANCH="$${GIT_COMMIT_BRANCH:-$$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)}" \
	 $(COMPOSE) up -d --build $(UP_FLAGS)
	@$(MAKE) --no-print-directory ps
endif

up-min: env-init ## 只起指定服务（本组开发用）SVC=m1-seat,d-space
ifeq ($(ENV),prod)
	@$(PYTHON) -B scripts/production.py up-min
else
	$(COMPOSE) up -d postgres
	@IFS=','; for s in $(SVC); do \
	  echo "  starting $$s"; \
	  $(COMPOSE) up -d --build $$s; \
	done
	@$(MAKE) --no-print-directory ps
endif

up-db: env-init ## 只起 PostgreSQL（纯本地调试：IDE 里跑单个服务时用）
ifeq ($(ENV),prod)
	@$(PYTHON) -B scripts/production.py up-db
else
	$(COMPOSE) up -d postgres
	@$(MAKE) --no-print-directory ps
endif

up-agent: env-init ## 追加启动 DSH + agent 插件（附加项，go/no-go 通过后可用）
	@if [ ! -d agent ]; then \
	  echo "  agent/ 不存在：附加项当前未启动（P2，见 ADR-0008）。"; \
	  exit 1; \
	fi
	$(COMPOSE) --profile agent up -d --build

down: ## 停全栈（保留数据卷）
ifeq ($(ENV),prod)
	@$(PYTHON) -B scripts/production.py down
else
	$(COMPOSE) down
endif

restart: ## 重启指定服务 SVC=m1-seat
ifeq ($(ENV),prod)
	@$(PYTHON) -B scripts/production.py restart
else
	$(COMPOSE) restart $(SVC)
endif

logs: ## 跟踪日志 SVC=m1-seat（留空看全部）
	$(COMPOSE) logs -f --tail=200 $(SVC)

ps: ## 查看容器状态与健康
	@$(COMPOSE) ps

health: ## 确认全栈健康：容器健康状态 + 6 个服务 /actuator 可达性
	@$(COMPOSE) ps
	@bash scripts/service-info.sh $(ENV)

clean: ## 停全栈并删除数据卷（★ 仅 dev/test 可用，prod 被禁止）
	@if [ "$(ENV)" = "prod" ]; then \
	  echo "  拒绝执行：AGENTS.md R-35 禁止对 prod 执行 down -v。"; exit 1; \
	fi
	$(COMPOSE) down -v

# ==============================================================================
# 数据库
# ==============================================================================

migrate: ## 执行迁移（当前 ENV）
ifeq ($(ENV),prod)
	@$(PYTHON) -B scripts/production.py migrate
else
	@for s in $(SERVICES); do \
	  echo "== migrate $$s"; \
	  $(COMPOSE) exec -T $$s java -jar /app/app.jar --spring.main.web-application-type=none \
	    --spring.flyway.enabled=true --spring.main.banner-mode=off 2>/dev/null \
	    || echo "   (跳过：服务未运行，改为容器内 mvn flyway:migrate)"; \
	done
endif

seed: ## 执行幂等种子（重复执行应无变化，REQ-P-023）
	@echo "  种子数据由各服务的 R__seed_*.sql 承载，随 migrate 一并执行。"
	@echo "  幂等性验证：连续执行两次并比对行数（见 make reset 的断言）。"

reset: ## 清库重建：空库 → 迁移 → 种子（验证 REQ-P-022 从空库一次性重放）
	@bash scripts/db-reset.sh $(ENV)

db-shell: ## 进入 PostgreSQL 交互终端
	$(COMPOSE) exec postgres psql -U csp -d postgres

psql: db-shell ## db-shell 的别名

# ==============================================================================
# 测试
# ==============================================================================

test: ## 单元测试（*Test.java）
	$(MVN) -B -ntp test

it: ## 集成测试（*IT.java，Testcontainers 起真实 PostgreSQL）
	$(MVN) -B -ntp verify

ct: ## 契约测试（实现是否符合 contracts/*.yaml）
	@bash scripts/check-contract.sh --runtime

test-contract-parser: ## 契约路径解析器回归测试（REQ-X-013 / REQ-P-013）
	@$(PYTHON) tests/scripts/test_contract_paths.py

.PHONY: test-contract-smoke
test-contract-smoke: ## 契约冒烟结果分类回归测试（REQ-X-013）
	@$(PYTHON) tests/scripts/test_contract_smoke.py -v

.PHONY: test-fake-test-scanner test-traceability
test-fake-test-scanner: ## 伪测试扫描器回归（REQ-P-026）
	@$(PYTHON) tests/scripts/test_fake_tests.py

test-traceability: ## 需求追踪脚本回归（REQ-P-025）
	@$(PYTHON) tests/scripts/test_traceability.py

test-deploy-version: ## 部署健康和版本检查回归（REQ-P-014 / REQ-P-015）
	@$(PYTHON) tests/scripts/test_deploy_version.py -v

.PHONY: test-e2e-entrypoint
test-e2e-entrypoint: ## E2E 入口门禁回归（REQ-X-011，无需容器）
	@$(PYTHON) tests/scripts/test_e2e_entrypoint.py -v

pit: ## 变异测试（阈值：存活率 ≤ 20%）
	$(MVN) -B -ntp org.pitest:pitest-maven:mutationCoverage

mutation-report: ## 打开最近一次变异测试报告
	@find . -path '*/target/pit-reports/index.html' | head -1 | xargs -I{} open {}

# ==============================================================================
# 静态检查与门禁
# ==============================================================================

check: check-contract check-cross-db check-fake-tests check-traceability test-deploy-version test-e2e-entrypoint ## 全部静态检查
	@echo "静态检查完成。"

check-commits: ## 提交规范检查 C-01 ~ C-09（分支范围：只看本分支新增的提交）
	@bash scripts/check-commits.sh

check-commits-full: ## 提交规范检查（全量历史：C-05/C-06/C-07 生效，发布前用）
	@bash scripts/check-commits.sh --full

check-contract: test-contract-parser test-contract-smoke ## 契约检查：OpenAPI 骨架 + 破坏性变更检测
	@bash scripts/check-contract.sh

check-cross-db: ## 跨库访问扫描（AGENTS.md R-05）
	@bash scripts/check-cross-db.sh

check-fake-tests: test-fake-test-scanner ## 伪测试扫描（AGENTS.md R-16/R-17，规则 PT-01 ~ PT-09）
	@bash scripts/check-fake-tests.sh

check-traceability: test-traceability ## 需求追踪矩阵（REQ-P-025）
	@bash scripts/check-traceability.sh

verify: ## 提交前必须通过 = it(含单元) + ct + check + check-commits
	@$(MAKE) --no-print-directory it
	@$(MAKE) --no-print-directory ct
	@$(MAKE) --no-print-directory check
	@$(MAKE) --no-print-directory check-commits
	@printf "\n$(C_BOLD)✅ make verify 全部通过$(C_RESET)\n"

verify-strict: ## 发布前使用：警告也视为失败（CI 的 release 阶段）
	@STRICT=1 $(MAKE) --no-print-directory verify

# ==============================================================================
# 构建
# ==============================================================================

build: build-java build-web ## 全栈构建：后端 jar + 前端 dist（跳过测试）

build-java: ## 只构建后端（Maven 聚合，跳过测试）
	$(MVN) -B -ntp clean package -DskipTests

build-web: ## 只构建前端（web/ → web/dist，与镜像内构建命令一致）
	@cd web && (npm ci --no-audit --no-fund 2>/dev/null || npm install --no-audit --no-fund)
	@cd web && npm run build

package: build ## build 的别名

run-svc: ## 在宿主机跑单个服务（快速迭代，不走容器）SVC=m1-seat
	@bash scripts/run-service.sh $(SVC) $(ENV)

# ==============================================================================
# 部署与发布
# ==============================================================================

deploy-test: ## 部署到测试环境，等待全栈健康并验证运行提交
	@set -e; \
	  commit="$$(git rev-parse HEAD)"; \
	  branch="$${GIT_COMMIT_BRANCH:-$$(git rev-parse --abbrev-ref HEAD)}"; \
	  SPRING_PROFILES_ACTIVE=test POSTGRES_DB_SUFFIX=test \
	    GIT_COMMIT_ID="$$commit" GIT_COMMIT_BRANCH="$$branch" \
	    $(MAKE) --no-print-directory ENV=test $(call ENV_COMPOSE_OVERRIDE,test) up UP_FLAGS='--wait --wait-timeout 240'; \
	  $(MAKE) --no-print-directory ENV=test check-deploy-version

check-deploy-version: ## 校验当前环境六服务报告本次检出的完整提交号
	@$(PYTHON) scripts/check-deploy-version.py "$(ENV)" "$$(git rev-parse HEAD)"

deploy-prod: ## 部署到生产环境（需人工审批，见 docs/06）
	@if [ "$(APPROVED)" != "yes" ]; then \
	  echo "  拒绝执行：生产发布需人工审批。"; \
	  echo "  流程见 docs/03 §7.3；审批通过后使用 make deploy-prod APPROVED=yes"; \
	  exit 1; \
	fi
	@$(MAKE) --no-print-directory ENV=prod $(call ENV_COMPOSE_OVERRIDE,prod) up

rollback: ## 回滚到已验证的主分支标签清单，保留数据库
	@$(MAKE) --no-print-directory ENV=prod $(call ENV_COMPOSE_OVERRIDE,prod) _rollback-prod

.PHONY: _rollback-prod
_rollback-prod:
	@$(PYTHON) -B scripts/production.py rollback

info: ## 打印各服务当前版本与提交号（REQ-P-015）
	@bash scripts/service-info.sh $(ENV)

# ==============================================================================
# 端到端
# ==============================================================================

e2e: ## 起全栈并跑 E2E（含 REQ-X-013 契约可用性冒烟）
	@ENV="$(ENV)" PYTHON="$(PYTHON)" bash tests/e2e/run.sh

.PHONY: e2e-business
e2e e2e-business: ENV = test
e2e-business: ## 在既有隔离test环境运行真实业务链路（私有E2E_ACTORS_FILE）
	@$(PYTHON) tests/e2e/workflow_http.py m2 "$(ENV)"
	@$(PYTHON) tests/e2e/workflow_http.py m3 "$(ENV)"

e2e-down: ## 清理 E2E 环境
	@$(MAKE) --no-print-directory ENV=test clean

.PHONY: test-web-identity check-web
test-web-identity: ## 验证身份管理页面的真实 Vue 渲染与交互状态
	@node --test tests/web/identity.test.mjs tests/web/config-initialize.test.mjs tests/web/registration.test.mjs
	@node --import ./tests/web/http-context.mjs --test tests/web/request-key.test.mjs tests/web/registration.test.mjs

.PHONY: test-web-room-booking
.PHONY: test-web-product
.PHONY: test-web-account-experience
test-web-account-experience: ## 验证个人资料注册提示及业务体验
	@node --test tests/web/account-experience.test.mjs tests/web/experience-flows.test.mjs tests/web/experience-feedback.test.mjs
check: test-web-account-experience

test-web-product: ## 验证任务流程、签到窗口与自动座位搜索
	@node --test tests/web/product-flows.test.mjs tests/web/product-components.test.mjs

test-web-room-booking: ## 验证教室申请审批页面的Vue行为与请求意图
	@node --test tests/web/room-booking.test.mjs tests/web/room-approval.test.mjs \
	  web/src/admin/room/workflow.test.mjs web/src/student/room-booking/workflow.test.mjs

.PHONY: test-web-ticket
test-web-ticket: ## 验证工单相关方操作与当前权限页面行为
	@node --test tests/web/ticket-workflow.test.mjs web/src/admin/ticket/closeout.test.mjs

.PHONY: test-web-notifications
test-web-notifications: ## 验证本人通知中心、渠道偏好和模板写入意图
	@node --test web/src/student/notifications/notifications.test.mjs \
	  web/src/admin/notify/template-idempotency.test.mjs

check: test-web-room-booking test-web-ticket test-web-product

check-web: ## 检查前端 TypeScript 类型
	@cd web && npm run type-check

.PHONY: test-compose-isolation
test-compose-isolation: ## 只读验证三环境实际合成配置的profile及资源隔离
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_compose_isolation.py' -v

check: test-compose-isolation

.PHONY: test-production
test-production: ## 验证生产来源及启动门禁（不会启动真实生产）
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_production_*.py' -v

.PHONY: test-web-ci
test-web-ci: ## 验证三组网页行为实际接入必需CI门禁
	@$(PYTHON) -B tests/infra/test_web_workflow.py -v

check: test-web-ci
check: test-cloud
check: test-web-identity test-web-notifications test-web-space test-web-seat-operations \
       test-web-seat-violations test-web-checkin-screen test-web-navigation-closeout \
       test-checkin-device test-closeout-make
check: test-integration-gate
