# Production paths and approval are derived from the selected Make invocation.
override RELEASE_APPROVED = $(APPROVED)
override RELEASE_ENV_FILE = $(ENV_FILE)
override RELEASE_COMPOSE_FILES = $(COMPOSE_FILES)
override RELEASE_SERVICES = $(SVC)
export RELEASE_APPROVED RELEASE_ENV_FILE RELEASE_COMPOSE_FILES RELEASE_SERVICES
export VERSION RELEASE_RUN_ID RELEASE_REGISTRY_USER RELEASE_OUTPUT

.PHONY: publish-release-images
publish-release-images: ## 仅CI标签作业构建发布镜像及不可变清单
	@$(PYTHON) -B scripts/publish_release.py

check: test-production
