# Production paths and approval are derived from the selected Make invocation.
override RELEASE_APPROVED = $(APPROVED)
override RELEASE_ENV_FILE = $(ENV_FILE)
override RELEASE_COMPOSE_FILES = $(COMPOSE_FILES)
override RELEASE_SERVICES = $(SVC)
export RELEASE_APPROVED RELEASE_ENV_FILE RELEASE_COMPOSE_FILES RELEASE_SERVICES
export VERSION RELEASE_RUN_ID RELEASE_REGISTRY_USER RELEASE_OUTPUT
export RELEASE_MANIFEST_SHA256

.PHONY: publish-release-images
publish-release-images: ## 仅CI标签作业构建发布镜像及不可变清单
	@$(PYTHON) -B scripts/publish_release.py

check: test-production

.PHONY: test-release-handoff release-handoff
test-release-handoff: ## 验证只读正式版本交接与保守回退兼容筛选
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_production_handoff.py' -v

export ROLLBACK_VERSION ROLLBACK_RUN_ID RELEASE_HANDOFF_OUTPUT
release-handoff: ## 核验GitHub正式版本与可选回退版本，生成独占交接包
	@$(PYTHON) -B scripts/release_handoff.py

.PHONY: test-codearts-pipeline
test-codearts-pipeline: ## 验证审核运行记录、迁移兼容、镜像和数据保留
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_production_codearts_pipeline.py' -v

.PHONY: test-codearts-runtime
test-codearts-runtime: ## 验证真实HTTP运行版本、生产隔离和只读数据核验
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_production_codearts_runtime.py' -v

.PHONY: test-release-diagnostics
test-release-diagnostics: ## 验证发布子进程诊断及有限推送恢复
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_production_publish_diagnostics.py' -v
