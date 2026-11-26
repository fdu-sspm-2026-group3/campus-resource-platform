"""REQ-P-020/022/023: isolated real Flyway acceptance, invoked only through Make."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import zipfile


ROOT = Path(__file__).resolve().parents[3]
SERVICES = {
    "d-identity": "db_d_identity_test", "d-space": "db_d_space_test",
    "d-notify": "db_d_notify_test", "m1-seat": "db_m1_test",
    "m2-room": "db_m2_test", "m3-ticket": "db_m3_test",
}
COMPOSE = ROOT / "tests/e2e/migration_http/compose.yaml"


def validate_project(name):
    if not re.fullmatch(r"csp-migration-test-[0-9a-f]{12}-(empty|upgrade)", name):
        raise ValueError("Only a fresh isolated migration test project is allowed")


def all_passed(evidence):
    return set(evidence) == set(SERVICES) and all(v.get("passed") is True for v in evidence.values())


def changed_tables(before, after):
    return sorted(k for k in set(before) | set(after) if before.get(k) != after.get(k))


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT)


def materialize(revision, service, target):
    if service not in SERVICES:
        raise ValueError("Unknown service")
    sha = git("rev-parse", "--verify", revision + "^{commit}").decode().strip()
    prefix = f"services/{service}/src/main/resources/db/migration/"
    paths = git("ls-tree", "-r", "--name-only", sha, "--", prefix).decode().splitlines()
    target.mkdir(parents=True, exist_ok=True)
    manifest = {}
    for source in paths:
        name = Path(source).name
        if re.fullmatch(r"((V[0-9]+|R)__[A-Za-z0-9_]+|(before|after)[A-Za-z]+__[A-Za-z0-9_]+)\.sql", name):
            body = git("show", f"{sha}:{source}")
            (target / name).write_bytes(body)
            manifest[name] = hashlib.sha256(body).hexdigest()
    if not any(n.startswith("V") for n in manifest):
        raise ValueError("No versioned migrations")
    return manifest


def materialize_callbacks(revision, service, target):
    if service not in SERVICES:
        raise ValueError("Unknown service")
    sha = git("rev-parse", "--verify", revision + "^{commit}").decode().strip()
    prefix = f"services/{service}/src/main/java/"
    callbacks = []
    for source in git("ls-tree", "-r", "--name-only", sha, "--", prefix).decode().splitlines():
        if not source.endswith(".java"):
            continue
        body = git("show", f"{sha}:{source}")
        text = body.decode()
        direct = r"implements\s+(?:org\.flywaydb\.core\.api\.callback\.)?Callback\b"
        base = r"extends\s+(?:org\.flywaydb\.core\.api\.callback\.)?BaseCallback\b"
        if not re.search(direct, text) and not re.search(base, text):
            continue
        package = re.search(r"\bpackage\s+([A-Za-z0-9_.]+)\s*;", text)
        declaration = re.search(r"\bpublic\s+(?:final\s+)?class\s+([A-Za-z0-9_]+)", text)
        if not package or not declaration:
            raise ValueError("Unrecognized Flyway Callback declaration")
        target.mkdir(parents=True, exist_ok=True)
        local = target / Path(source).name
        local.write_bytes(body)
        callbacks.append({"class": package[1] + "." + declaration[1],
                          "source": str(local), "sha256": hashlib.sha256(body).hexdigest()})
    return callbacks


def compile_callbacks(callbacks, dependencies, destination):
    destination.mkdir(parents=True)
    if callbacks:
        subprocess.run(["javac", "-cp", str(dependencies / "*"), "-d", str(destination),
                        *[callback["source"] for callback in callbacks]], check=True)
    return {"classes": [callback["class"] for callback in callbacks], "directory": str(destination)}


def runtime(jar, destination):
    destination.mkdir()
    with zipfile.ZipFile(jar) as archive:
        for name in archive.namelist():
            if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                (destination / Path(name).name).write_bytes(archive.read(name))
    expected = ("flyway-core-10.10.0.jar", "flyway-database-postgresql-10.10.0.jar")
    if not all((destination / name).is_file() for name in expected):
        raise ValueError("Build a provider jar with the repository's Flyway 10.10.0")
    subprocess.run(["javac", "-cp", str(destination / "*"), "-d", str(destination),
                    str(ROOT / "tests/e2e/migration_http/MigrationProbe.java")], check=True)


class IsolatedPostgres:
    def __init__(self, suffix, image):
        self.project = f"csp-migration-test-{secrets.token_hex(6)}-{suffix}"
        validate_project(self.project)
        self.env = {**os.environ, "MIGRATION_PG_IMAGE": image,
                    "MIGRATION_PG_BIND": "127.0.0.1",
                    "MIGRATION_DB_PASSWORD": secrets.token_hex(24),
                    "MIGRATION_INIT_DIR": str(ROOT / "infra/docker/postgres/init")}
        self.started = False

    def compose(self, *args):
        return subprocess.run(["docker", "compose", "-p", self.project, "-f", str(COMPOSE), *args],
                              cwd=ROOT, env=self.env, capture_output=True, text=True, check=True).stdout

    def start(self):
        # Refuse even an improbable collision before creating or cleaning resources.
        existing = subprocess.check_output(["docker", "ps", "-aq", "--filter",
                    f"label=com.docker.compose.project={self.project}"], text=True).strip()
        if existing:
            raise ValueError("Project already exists")
        config = json.loads(self.compose("config", "--format", "json"))
        service = config["services"]["postgres"]
        if config.get("volumes") or service.get("container_name"):
            raise ValueError("Persistent/shared resource forbidden")
        if service.get("tmpfs") != ["/var/lib/postgresql/data"]:
            raise ValueError("Postgres data must use test-only tmpfs")
        self.started = True
        self.compose("up", "-d", "--wait", "--wait-timeout", "60", "postgres")
        binding = self.compose("port", "postgres", "5432").strip()
        if not re.fullmatch(r"127\.0\.0\.1:[0-9]+", binding):
            raise ValueError("Only a random loopback port is allowed")
        self.port = int(binding.rsplit(":", 1)[1])
        return self

    def close(self):
        validate_project(self.project)
        if self.started:
            self.compose("down", "--remove-orphans")  # tmpfs; never down -v

    def probe(self, runtime_dir, database, mode, location=None, output=None, extra=None, callbacks=None):
        if database not in SERVICES.values():
            raise ValueError("Database outside the six isolated test databases")
        env = {**self.env, "MIGRATION_DB_URL": f"jdbc:postgresql://127.0.0.1:{self.port}/{database}"}
        classpath = str(runtime_dir / "*") + os.pathsep + str(runtime_dir)
        if callbacks:
            classpath += os.pathsep + callbacks["directory"]
        args = ["java", "-Djava.io.tmpdir=" + os.environ.get("TMPDIR", "/private/tmp"),
                "-cp", classpath,
                "MigrationProbe", mode]
        if location:
            args.append(str(location))
        if extra:
            args.extend(extra)
        if mode == "migrate" and callbacks:
            args.extend(callbacks["classes"])
        result = subprocess.run(args, env=env, capture_output=True, text=True)
        if output:
            output.write_text(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError(f"{mode} failed; see private evidence log")
        for line in reversed(result.stdout.splitlines()):
            if line.startswith("MIGRATION_RESULT="):
                return json.loads(line.removeprefix("MIGRATION_RESULT="))
        raise RuntimeError("Missing structured Flyway/PG evidence")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--candidate", default="HEAD")
    parser.add_argument("--baseline", default="d9d7abd")
    parser.add_argument("--jar", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--image", default="postgres:16-alpine")
    args = parser.parse_args()
    from scenarios import run
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
