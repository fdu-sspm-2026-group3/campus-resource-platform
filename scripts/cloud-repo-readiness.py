#!/usr/bin/env python3
"""Read-only GitHub management readiness; never echo credentials or API bodies."""
from base64 import b64decode
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import sys
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, Request, build_opener
import yaml
from identity_secret_files import Failure, path_checked
from release_manifest import REPOSITORY

API_BASE = "https://api.github.com"
PREFIX = "/repos/" + REPOSITORY
TEST_PATHS = {"CLOUD_STATE_DIR", "TEST_CLOUD_ENV_FILE", "TEST_CLOUD_TOKEN_ENV_FILE",
              "TEST_IDENTITY_KEY_DIRECTORY", "TEST_IDENTITY_RECEIPT_KEY_DIRECTORY",
              "TEST_CLOUD_WATCH_DEPLOY_FILE"}
PROD_PATHS = {"CLOUD_STATE_DIR", "PROD_CLOUD_ENV_FILE", "PROD_CLOUD_TOKEN_ENV_FILE",
              "PROD_IDENTITY_KEY_DIRECTORY", "PROD_IDENTITY_RECEIPT_KEY_DIRECTORY"}


class Unavailable(Exception):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def token():
    value = os.getenv("GH_TOKEN") or ""
    if not value and os.getenv("CLOUD_REPO_TOKEN_FILE"):
        raw = os.environ["CLOUD_REPO_TOKEN_FILE"]
        if not Path(raw).is_absolute():
            raise Unavailable("UNSAFE_GITHUB_TOKEN_FILE")
        try:
            path = path_checked(raw)
        except (Failure, OSError):
            raise Unavailable("UNSAFE_GITHUB_TOKEN_FILE") from None
        if not path.is_file() or path.stat().st_size > 8192 or path.stat().st_nlink != 1:
            raise Unavailable("UNSAFE_GITHUB_TOKEN_FILE")
        value = path.read_text().strip()
    if not value:
        raise Unavailable("GITHUB_AUTH_REQUIRED")
    if not re.fullmatch(r"[A-Za-z0-9_.-]{10,4096}", value):
        raise Unavailable("INVALID_GITHUB_TOKEN")
    return value


class Api:
    def __init__(self, credential):
        self.credential = credential
        self.opener = build_opener(NoRedirect())

    def get(self, path):
        if path != PREFIX and not path.startswith(PREFIX + "/"):
            raise Unavailable("WRONG_GITHUB_REPOSITORY")
        request = Request(API_BASE + path, method="GET", headers={
            "Authorization": "Bearer " + self.credential, "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "csp-repo-readiness"})
        try:
            with self.opener.open(request, timeout=15) as response:
                data = response.read(2097153)
            if len(data) > 2097152:
                raise Unavailable("GITHUB_RESPONSE_TOO_LARGE")
            value = json.loads(data)
            if not isinstance(value, dict):
                raise ValueError()
            return value
        except HTTPError as failure:
            raise Unavailable("GITHUB_HTTP_" + str(failure.code)) from None
        except (URLError, OSError, ValueError):
            raise Unavailable("GITHUB_RESPONSE_UNAVAILABLE") from None

    def listed(self, path, key, per_page=100):
        result = []
        for page in range(1, 11):
            value = self.get(path + "?per_page=" + str(per_page) + "&page=" + str(page)).get(key)
            if not isinstance(value, list):
                raise Unavailable("INVALID_GITHUB_LIST")
            result.extend(value)
            if len(value) < per_page:
                return result
        raise Unavailable("GITHUB_PAGE_LIMIT")

    def content(self, name, ref):
        value = self.get(PREFIX + "/contents/" + name + "?ref=" + ref)
        if value.get("encoding") != "base64":
            raise Unavailable("INVALID_GITHUB_CONTENT")
        try:
            return b64decode(value["content"]).decode()
        except (KeyError, ValueError, UnicodeError):
            raise Unavailable("INVALID_GITHUB_CONTENT") from None


def result(ok, code, **metadata):
    return {"state": "ready" if ok else "blocked", "code": "READY" if ok else code, **metadata}


def protection(api, branch):
    value = api.get(PREFIX + "/branches/" + branch + "/protection")
    statuses = value.get("required_status_checks") or {}
    names = set(statuses.get("contexts", [])) | {
        item.get("context") for item in statuses.get("checks", [])}
    reviews = value.get("required_pull_request_reviews") or {}
    bypass = reviews.get("bypass_pull_request_allowances") or {}
    ok = ("质量门禁" in names and statuses.get("strict") is True
          and reviews.get("required_approving_review_count", 0) >= 1
          and all(reviews.get(name) is True for name in (
              "dismiss_stale_reviews", "require_code_owner_reviews", "require_last_push_approval"))
          and not any(bypass.values()) and (value.get("enforce_admins") or {}).get("enabled") is True
          and (value.get("allow_force_pushes") or {}).get("enabled") is False
          and (value.get("allow_deletions") or {}).get("enabled") is False)
    return result(ok, "BRANCH_PROTECTION_INCOMPLETE")


def owners(api):
    text = api.content("CODEOWNERS", "develop")
    lines = [line for line in text.splitlines() if line.strip() and not line.lstrip().startswith("#")]
    ok = bool(lines) and not any(re.search(r"@csp/", line) for line in lines)
    return result(ok, "CODEOWNERS_PLACEHOLDERS", scope="placeholders-only")


def workflow(api):
    try:
        develop = yaml.load(api.content(".github/workflows/ci.yml", "develop"), Loader=yaml.BaseLoader)
        main = yaml.load(api.content(".github/workflows/ci.yml", "main"), Loader=yaml.BaseLoader)
        test, production = develop["jobs"]["deploy-test"], main["jobs"]["deploy-prod"]
        quality = develop["jobs"]["quality-gate"]
        step = next(item for item in test["steps"] if "cloud-deploy-test-ci" in item.get("run", ""))
        test_if, prod_if = test["if"], production["if"]
        labels = {"self-hosted", "Linux", "X64", "csp-cloud"}
        def needs(job):
            return set(job["needs"] if isinstance(job["needs"], list) else [job["needs"]])
        ok = ("develop" in develop["on"]["push"]["branches"]
              and "github.event_name == 'push'" in test_if and "refs/heads/develop" in test_if
              and "CLOUD_RUNNER_READY" in test_if and needs(test) == {"quality-gate"}
              and labels <= set(test["runs-on"]) and step["env"]["ENV"] == "test"
              and step["env"]["CLOUD"] == "1"
              and {"build", "contract", "static", "commit"} <= needs(quality)
              and test["concurrency"]["cancel-in-progress"] == "false"
              and "refs/tags/v" in prod_if and "CLOUD_RUNNER_READY" in prod_if
              and {"quality-gate", "publish-images"} <= needs(production)
              and labels <= set(production["runs-on"])
              and production["environment"]["name"] == "production"
              and any("cloud-deploy-prod APPROVED=yes" in item.get("run", "") for item in production["steps"]))
        return result(ok, "WORKFLOW_WIRING_INCOMPLETE", scope="wiring-only")
    except (KeyError, TypeError, StopIteration, yaml.YAMLError):
        return result(False, "WORKFLOW_WIRING_INCOMPLETE")


def runners(api):
    values = api.listed(PREFIX + "/actions/runners", "runners")
    count = sum(item.get("status") == "online" and {"self-hosted", "Linux", "X64", "csp-cloud"} <= {
        label.get("name") for label in item.get("labels", [])} for item in values)
    return result(count >= 1, "CLOUD_RUNNER_OFFLINE_OR_UNREGISTERED", onlineMatching=count)


def variables(api, environment):
    rows = api.listed(PREFIX + "/actions/variables", "variables", 30)
    repository_ready = any(row.get("name") == "CLOUD_RUNNER_READY" and row.get("value") == "true"
                           for row in rows)
    rows += api.listed(PREFIX + "/environments/" + environment + "/variables", "variables", 30)
    values = {row["name"]: row.get("value", "") for row in rows}
    required = TEST_PATHS if environment == "test" else PROD_PATHS
    present = {name for name in required if bool(values.get(name))}
    ready = repository_ready and present == required
    if environment == "test":
        enabled = values.get("TEST_CLOUD_OFFLINE_ENABLED", "false")
        ready = (ready and enabled in ("true", "false")
                 and bool(values.get("TEST_CLOUD_OFFLINE_ENV_FILE")) == (enabled == "true"))
        mirror = [values.get("TEST_CLOUD_MAVEN_" + name) for name in (
            "MIRROR_URL", "TRUSTED_URLS", "SETTINGS_FILE")]
        ready = ready and (not any(mirror) or all(mirror))
    return result(ready, "DEPLOYMENT_VARIABLES_INCOMPLETE", requiredPresent=len(present),
                  requiredTotal=len(required), scope="names-and-presence-only")


def approval(api, environment):
    value = api.get(PREFIX + "/environments/" + environment)
    reviewers = [rule for rule in value.get("protection_rules", []) if rule.get("type") == "required_reviewers"]
    if environment == "test":
        return result(not reviewers, "TEST_REQUIRES_MANUAL_REVIEW")
    ready = (any(rule.get("reviewers") and rule.get("prevent_self_review") is True for rule in reviewers)
             and value.get("can_admins_bypass") is False)
    return result(ready, "PRODUCTION_APPROVAL_INCOMPLETE")


def production_tags(api):
    value = api.get(PREFIX + "/environments/production").get("deployment_branch_policy") or {}
    policies = api.listed(PREFIX + "/environments/production/deployment-branch-policies", "branch_policies")
    ready = (value.get("protected_branches") is False and value.get("custom_branch_policies") is True
             and bool(policies) and all(item.get("name") == "v*" and item.get("type") == "tag" for item in policies))
    return result(ready, "PRODUCTION_TAG_POLICY_INCOMPLETE")


def inspect(api):
    checks = {"mainProtection": lambda: protection(api, "main"),
              "developProtection": lambda: protection(api, "develop"),
              "codeowners": lambda: owners(api), "workflow": lambda: workflow(api),
              "runner": lambda: runners(api), "testVariables": lambda: variables(api, "test"),
              "productionVariables": lambda: variables(api, "production"),
              "testApproval": lambda: approval(api, "test"),
              "productionApproval": lambda: approval(api, "production"),
              "productionTags": lambda: production_tags(api)}
    def checked(item):
        name, operation = item
        try:
            return name, operation()
        except Unavailable as failure:
            return name, {"state": "unknown", "code": str(failure)}
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            return name, {"state": "unknown", "code": "INVALID_GITHUB_RESPONSE"}
    with ThreadPoolExecutor(max_workers=4) as pool:
        observed = dict(pool.map(checked, checks.items()))
    ready = all(item["state"] == "ready" for item in observed.values())
    return {"schemaVersion": 1, "repository": REPOSITORY, "repoReady": ready,
            "code": "REPO_READY" if ready else "REPO_MANAGEMENT_PENDING", "checks": observed,
            "limits": ["No API writes", "Owner validity and reviews need human audit",
                       "Workflow wiring is not deployment evidence", "Rulesets need manual effective-policy review"]}


def main():
    try:
        value = inspect(Api(token()))
    except Exception as failure:
        code = str(failure) if isinstance(failure, Unavailable) else "GITHUB_AUTH_UNAVAILABLE"
        value = {"schemaVersion": 1, "repository": REPOSITORY, "repoReady": False, "code": code,
                 "checks": {}}
    print(json.dumps(value, ensure_ascii=False, sort_keys=True))
    return 0 if value["repoReady"] else 1


if __name__ == "__main__":
    sys.exit(main())
