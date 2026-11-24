"""Fetch a release manifest from a verified CI artifact, never from an untrusted local JSON."""
import hashlib
import io
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from release_manifest import REPOSITORY, ReleaseError, source, validate

PREFIX = "/repos/" + REPOSITORY
LIMIT = 8 * 1024 * 1024


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        return None


class GitHub:
    def __init__(self, token=None):
        self.token = token or os.getenv("GH_TOKEN") or os.getenv("GITHUB_TOKEN") or self.credential()
        self.opener = urllib.request.build_opener(NoRedirect())

    @staticmethod
    def credential():
        env = dict(os.environ, GIT_TERMINAL_PROMPT="0", GCM_INTERACTIVE="never", GCM_GUI_PROMPT="false")
        try:
            result = subprocess.run(["git", "credential", "fill"],
                                    input="protocol=https\nhost=github.com\n\n",
                                    env=env, capture_output=True, text=True, timeout=15)
            values = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
            if result.returncode or not values.get("password"):
                raise ReleaseError("RELEASE_AUTH_REQUIRED")
            return values["password"]
        except (OSError, subprocess.TimeoutExpired):
            raise ReleaseError("RELEASE_AUTH_REQUIRED") from None

    def read(self, request):
        with self.opener.open(request, timeout=15) as response:
            body = response.read(LIMIT + 1)
            if len(body) > LIMIT:
                raise ReleaseError("RELEASE_SOURCE_TOO_LARGE")
            return body

    def request(self, path, binary=False):
        if not path.startswith(PREFIX + "/"):
            raise ReleaseError("WRONG_RELEASE_REPOSITORY")
        request = urllib.request.Request("https://api.github.com" + path, headers={
            "Authorization": "Bearer " + self.token, "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "csp-release-operator"})
        for attempt in range(3):
            try:
                try:
                    body = self.read(request)
                except urllib.error.HTTPError as failure:
                    if not binary or failure.code != 302:
                        raise
                    location = failure.headers.get("Location", "")
                    parsed = urllib.parse.urlsplit(location)
                    host = parsed.hostname or ""
                    if (parsed.scheme != "https" or parsed.username or parsed.password
                            or not host.endswith((".blob.core.windows.net", ".githubusercontent.com", ".amazonaws.com"))):
                        raise ReleaseError("INVALID_RELEASE_ARCHIVE_LOCATION")
                    # Do not forward GitHub Authorization to the signed artifact storage URL.
                    body = self.read(urllib.request.Request(location, headers={"User-Agent": "csp-release-operator"}))
                return body if binary else json.loads(body)
            except urllib.error.HTTPError as failure:
                if failure.code not in (429, 500, 502, 503, 504) or attempt == 2:
                    raise ReleaseError("RELEASE_SOURCE_UNAVAILABLE") from None
            except (urllib.error.URLError, TimeoutError, OSError):
                if attempt == 2:
                    raise ReleaseError("RELEASE_SOURCE_UNAVAILABLE") from None
            except (ValueError, UnicodeError):
                raise ReleaseError("INVALID_RELEASE_SOURCE") from None
            time.sleep(1)
        raise ReleaseError("RELEASE_SOURCE_UNAVAILABLE")


def listed(request, path, key):
    for page in range(1, 11):
        separator = "&" if "?" in path else "?"
        result = request(path + separator + "per_page=100&page=" + str(page))
        if not isinstance(result, dict) or not isinstance(result.get(key), list):
            raise ReleaseError("INVALID_RELEASE_SOURCE")
        items = result[key]
        yield from items
        if len(items) < 100:
            return
    raise ReleaseError("RELEASE_SOURCE_PAGE_LIMIT")


def verified_archive(root, version, commit, run, request):
    if (not isinstance(run, dict) or run.get("event") != "push"
            or run.get("head_sha") != commit or run.get("path") != ".github/workflows/ci.yml"
            or (run.get("repository") or {}).get("full_name") != REPOSITORY
            or (run.get("head_repository") or {}).get("full_name") != REPOSITORY
            or type(run.get("id")) is not int or run["id"] <= 0):
        raise ReleaseError("INVALID_RELEASE_CI_SOURCE")
    run_id = run["id"]
    jobs = list(listed(request, PREFIX + "/actions/runs/" + str(run_id) + "/jobs?filter=latest", "jobs"))
    passed = {job.get("name") for job in jobs if job.get("conclusion") == "success"}
    if not {"发布标签镜像", "质量门禁"}.issubset(passed):
        raise ReleaseError("RELEASE_PUBLICATION_NOT_SUCCESSFUL")
    artifacts = [a for a in listed(request, PREFIX + "/actions/runs/" + str(run_id) + "/artifacts", "artifacts")
                 if a.get("name") == "csp-release-" + version and a.get("expired") is False]
    if len(artifacts) != 1:
        raise ReleaseError("RELEASE_ARCHIVE_UNAVAILABLE")
    artifact = artifacts[0]
    workflow = artifact.get("workflow_run") or {}
    repository_id = run["repository"].get("id")
    if (type(artifact.get("id")) is not int or artifact["id"] <= 0
            or workflow.get("id") != run_id or workflow.get("head_sha") != commit
            or workflow.get("repository_id") != repository_id
            or workflow.get("head_repository_id") != repository_id
            or not isinstance(artifact.get("digest"), str)
            or not re.fullmatch(r"sha256:[0-9a-f]{64}", artifact["digest"])):
        raise ReleaseError("INVALID_RELEASE_ARCHIVE_SOURCE")
    raw = request(PREFIX + "/actions/artifacts/" + str(artifact["id"]) + "/zip", binary=True)
    if not isinstance(raw, bytes) or len(raw) > LIMIT or "sha256:" + hashlib.sha256(raw).hexdigest() != artifact["digest"]:
        raise ReleaseError("RELEASE_ARCHIVE_DIGEST_MISMATCH")
    try:
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            entries = archive.infolist()
            if (len(entries) != 1 or entries[0].filename != "release-manifest.json"
                    or entries[0].file_size > 128 * 1024):
                raise ReleaseError("INVALID_RELEASE_ARCHIVE")
            manifest = json.loads(archive.read(entries[0]))
    except (ValueError, OSError, zipfile.BadZipFile, KeyError, UnicodeError):
        raise ReleaseError("INVALID_RELEASE_ARCHIVE") from None
    return validate(root, manifest, version, run_id)


def trusted(root, version, run_id=None, request=None):
    commit = source(root, version)
    request = request or GitHub().request
    if run_id is not None:
        if type(run_id) is not int or run_id <= 0:
            raise ReleaseError("INVALID_RELEASE_CI_RUN")
        run = request(PREFIX + "/actions/runs/" + str(run_id))
        return verified_archive(root, version, commit, run, request)
    for run in listed(request, PREFIX + "/actions/runs?event=push&head_sha=" + commit, "workflow_runs"):
        try:
            return verified_archive(root, version, commit, run, request)
        except ReleaseError:
            continue
    raise ReleaseError("RELEASE_ARCHIVE_UNAVAILABLE")
