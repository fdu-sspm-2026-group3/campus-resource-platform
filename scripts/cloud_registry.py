"""HTTPS registry download using operator-reviewed digest; no Docker platform inference."""
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import tarfile
from urllib.parse import urlencode, urljoin, urlsplit
from cloud_config import Failure
from cloud_oci import MAX_LAYER, descriptor_checked, file_digest

ACCEPT = ", ".join(("application/vnd.oci.image.manifest.v1+json",
                    "application/vnd.docker.distribution.manifest.v2+json",
                    "application/vnd.oci.image.index.v1+json",
                    "application/vnd.docker.distribution.manifest.list.v2+json"))


class Registry:
    def __init__(self, reference):
        host, remainder = reference.split("/", 1)
        self.repository, self.digest = remainder.split("@", 1)
        self.host = "registry-1.docker.io" if host == "docker.io" else host
        self.auth_host = os.getenv("CLOUD_REGISTRY_AUTH_HOST") or ("auth.docker.io" if host == "docker.io" else "")
        self.token = None

    def get(self, path, destination, limit, accept=False):
        url = "https://" + self.host + path
        challenged = False
        for redirect in range(8):
            parsed = urlsplit(url)
            if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password:
                raise Failure("UNSAFE_REGISTRY_REDIRECT")
            connection = http.client.HTTPSConnection(parsed.hostname, parsed.port, timeout=30,
                                                       context=ssl.create_default_context())
            headers = {"Accept": ACCEPT} if accept else {}
            if self.token and parsed.netloc == self.host:
                headers["Authorization"] = "Bearer " + self.token
            try:
                connection.request("GET", parsed.path + ("?" + parsed.query if parsed.query else ""), headers=headers)
                response = connection.getresponse()
                if response.status == 401 and not challenged and parsed.netloc == self.host:
                    challenge = response.getheader("WWW-Authenticate", "")
                    self.authenticate(challenge)
                    challenged = True
                    continue
                if response.status in (301, 302, 303, 307, 308):
                    location = response.getheader("Location")
                    if not location:
                        raise Failure("REGISTRY_DOWNLOAD_FAILED")
                    url = urljoin(url, location)
                    continue
                if response.status != 200:
                    raise Failure("REGISTRY_HTTP_" + str(response.status))
                count = 0
                with Path(destination).open("xb") as output:
                    while chunk := response.read(1_048_576):
                        count += len(chunk)
                        if count > limit:
                            raise Failure("REGISTRY_OBJECT_TOO_LARGE")
                        output.write(chunk)
                return
            finally:
                connection.close()
        raise Failure("REGISTRY_REDIRECT_LIMIT")

    def authenticate(self, challenge):
        if not challenge.lower().startswith("bearer "):
            raise Failure("REGISTRY_ANONYMOUS_BEARER_REQUIRED")
        fields = dict(re.findall(r'([a-z]+)="([^"]*)"', challenge))
        parsed = urlsplit(fields.get("realm", ""))
        if (parsed.scheme != "https" or parsed.netloc != self.auth_host or not self.auth_host
                or parsed.username or parsed.password or parsed.fragment or parsed.query):
            raise Failure("UNTRUSTED_REGISTRY_AUTH_REALM")
        query = urlencode({"service": fields.get("service", ""),
                           "scope": "repository:" + self.repository + ":pull"})
        connection = http.client.HTTPSConnection(parsed.hostname, parsed.port, timeout=30,
                                                   context=ssl.create_default_context())
        try:
            connection.request("GET", parsed.path + "?" + query)
            response = connection.getresponse()
            if response.status != 200:
                raise Failure("REGISTRY_AUTH_FAILED")
            data = response.read(65537)
            if len(data) > 65536:
                raise Failure("REGISTRY_AUTH_FAILED")
            token = json.loads(data).get("token")
            if not isinstance(token, str) or not token or len(token) > 32768 or "\n" in token:
                raise Failure("REGISTRY_AUTH_FAILED")
            self.token = token
        finally:
            connection.close()


def export(reference, output, directory):
    output, directory = Path(output), Path(directory)
    blobs = directory / "blobs/sha256"
    blobs.mkdir(mode=0o700, parents=True)
    registry = Registry(reference)
    raw = blobs / registry.digest.split(":")[1]
    registry.get("/v2/" + registry.repository + "/manifests/" + registry.digest, raw, 2_097_152, True)
    if "sha256:" + file_digest(raw) != registry.digest:
        raise Failure("REGISTRY_MANIFEST_HASH_MISMATCH")
    manifest = json.loads(raw.read_bytes())
    if manifest.get("schemaVersion") != 2 or "manifests" in manifest:
        raise Failure("SINGLE_AMD64_MANIFEST_DIGEST_REQUIRED")
    config = descriptor_checked(manifest.get("config"))
    layers = manifest.get("layers")
    if not isinstance(layers, list) or len(layers) > 128:
        raise Failure("INVALID_REGISTRY_MANIFEST")
    for descriptor in (config, *layers):
        descriptor_checked(descriptor)
        path = blobs / descriptor["digest"].split(":")[1]
        if not path.exists():
            registry.get("/v2/" + registry.repository + "/blobs/" + descriptor["digest"], path, descriptor["size"])
        if path.stat().st_size != descriptor["size"] or "sha256:" + file_digest(path) != descriptor["digest"]:
            raise Failure("REGISTRY_BLOB_HASH_MISMATCH")
    config_data = json.loads((blobs / config["digest"].split(":")[1]).read_bytes())
    if config_data.get("architecture") != "amd64" or config_data.get("os") != "linux":
        raise Failure("REGISTRY_AMD64_IMAGE_REQUIRED")
    media = manifest.get("mediaType") or "application/vnd.docker.distribution.manifest.v2+json"
    (directory / "oci-layout").write_text(json.dumps({"imageLayoutVersion": "1.0.0"}))
    (directory / "source.json").write_text(json.dumps({"reference": reference, "platform": "linux/amd64"}))
    (directory / "index.json").write_text(json.dumps({"schemaVersion": 2, "manifests": [
        {"mediaType": media, "digest": registry.digest, "size": raw.stat().st_size}]}))
    with tarfile.open(output, "x") as archive:
        for path in sorted(directory.rglob("*")):
            if path.is_file():
                archive.add(path, arcname=str(path.relative_to(directory)), recursive=False)
    return file_digest(output)
