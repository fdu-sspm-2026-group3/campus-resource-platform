"""Real database scenarios; each invariant contributes a visible failure."""
import hashlib
import json
import os
from pathlib import Path
import time
from acceptance import (ROOT, SERVICES, IsolatedPostgres, all_passed, changed_tables, git, materialize,
                        materialize_callbacks, compile_callbacks, runtime)


def noop_failures(migration, before, after):
    failures = []
    if migration.get("executed") != 0 or migration.get("pending") != 0:
        failures.append("MIGRATION_NOT_NOOP")
    for key in ("tables", "sequences", "schemaDigest", "history"):
        if before.get(key) != after.get(key):
            failures.append("NOOP_CHANGED_" + key.upper())
    return failures


def seed_failures(count, migration, before, after):
    failures = []
    if migration.get("executed") != count or migration.get("pending") != 0:
        failures.append("SEEDS_NOT_REEXECUTED")
    failures.extend("SEED_CHANGED_TABLE:" + table for table in changed_tables(before["tables"], after["tables"]))
    return failures


def retained_failures(before, after):
    failures = []
    for table, snapshot in before["tables"].items():
        actual = {r["digest"]: r["occurrences"] for r in after["tables"].get(table, {}).get("rowFingerprints", [])}
        if any(actual.get(r["digest"], 0) < r["occurrences"] for r in snapshot["rowFingerprints"]):
            failures.append("UPGRADE_CHANGED_EXISTING_ROWS:" + table)
    return failures


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, sort_keys=True))


def seeded_tables(service, snapshot):
    checks = {
        "d-space": {"room": 3, "seat": 9, "room_weekly_open_window": 21},
        "d-identity": {"app_user": 1, "department": 2, "rbac_role": 6, "system_config": 1},
        "d-notify": {"notify_channel_config": 3, "notify_template": 1},
    }
    return ["SEED_DATA_MISSING:" + table for table, minimum in checks.get(service, {}).items()
            if snapshot["tables"].get(table, {}).get("rows", 0) < minimum]


def expected_version(manifest):
    return str(max(int(name.split("__")[0][1:]) for name in manifest if name.startswith("V")))


def service_scenario(pg, rt, service, baseline, candidate, manifests, directory, scenario, callbacks):
    database = SERVICES[service]
    directory.mkdir()
    failures, result = [], {"database": database, "scenario": scenario}
    index = 0

    def probe(mode, location=None):
        nonlocal index
        index += 1
        selected = callbacks["baseline"] if location == baseline else callbacks["candidate"]
        value = pg.probe(rt, database, mode, location, directory / f"{index:02d}-{mode}.log",
                         callbacks=selected)
        write(directory / f"{index:02d}-{mode}.json", value)
        return value

    if scenario == "upgrade":
        first = probe("migrate", baseline)
        if first["version"] != expected_version(manifests["baseline"]) or first["pending"]:
            failures.append("BASELINE_VERSION_WRONG")
        result["baseline"] = first
        result["fixture"] = probe("fixture")
        prior = probe("snapshot")
        projection = directory / "baseline-columns.json"
        write(projection, prior["columns"])
    migration = probe("migrate", candidate)
    result["latest"] = migration
    if migration["version"] != expected_version(manifests["candidate"]) or migration["pending"]:
        failures.append("LATEST_VERSION_WRONG")
    versioned = lambda manifest: {n for n in manifest if n.startswith(("V", "R__"))}
    expected = len(versioned(manifests["candidate"])) if scenario == "empty" else \
            len(versioned(manifests["candidate"]) - versioned(manifests["baseline"])) + \
            sum(manifests["candidate"][n] != manifests["baseline"][n] for n in
                set(manifests["candidate"]) & set(manifests["baseline"]) if n.startswith("R__"))
    if migration["executed"] != expected:
        failures.append("MIGRATION_EXECUTION_COUNT_WRONG")
    after = probe("snapshot")
    if any(row["success"] is not True for row in after["history"]):
        failures.append("UNSUCCESSFUL_FLYWAY_HISTORY")
    failures.extend(seeded_tables(service, after))
    if scenario == "upgrade":
        projected = probe("snapshot", projection)
        failures.extend(retained_failures(prior, projected))
    result["schemaDigest"] = after["schemaDigest"]
    result["inventory"] = probe("inventory")
    repeated = probe("migrate", candidate)
    repeated_snapshot = probe("snapshot")
    result["repeat"] = repeated
    failures.extend(noop_failures(repeated, after, repeated_snapshot))
    # Both scenarios alter real synthetic business data before actually rerunning every seed.
    if scenario == "empty":
        result["fixture"] = probe("fixture")
    before_seed = probe("snapshot")
    original_seeds = [name for name in manifests["candidate"] if name.startswith("R__")]
    result["seedRounds"] = []
    for number in (1, 2):
        replay = directory / f"seed-replay-{number}"
        replay.mkdir()
        for name in manifests["candidate"]:
            content = (candidate / name).read_bytes()
            if name in original_seeds:
                content += f"\n-- acceptance replay round {number}; SQL unchanged\n".encode()
            (replay / name).write_bytes(content)
        seeded = probe("migrate", replay)
        snapshot = probe("snapshot")
        result["seedRounds"].append(seeded)
        failures.extend(f"ROUND{number}:{value}" for value in seed_failures(len(original_seeds), seeded, before_seed, snapshot))
    result["seedOriginalSha256"] = {name: manifests["candidate"][name] for name in original_seeds}
    # A no-op after replay uses the unchanged replay location so history validation is real.
    post_repeat = probe("migrate", replay)
    post_snapshot = probe("snapshot")
    failures.extend(noop_failures(post_repeat, snapshot, post_snapshot))
    result["postSeedRepeat"] = post_repeat
    result["failures"] = failures
    result["passed"] = not failures
    write(directory / "result.json", result)
    return result


def run(args):
    requested = Path(args.output).expanduser().absolute()
    output = requested.resolve()
    if requested.is_symlink() or output.exists() or ROOT == output or ROOT in output.parents:
        raise ValueError("Evidence must be a new directory outside the repository")
    output.mkdir(mode=0o700, parents=True)
    os.chmod(output, 0o700)
    started = time.time()
    candidate = git("rev-parse", "--verify", args.candidate + "^{commit}").decode().strip()
    baseline = git("rev-parse", "--verify", args.baseline + "^{commit}").decode().strip()
    jar = Path(args.jar).absolute()
    rt = output / "runtime"
    summary = {"candidate": candidate, "baseline": baseline,
               "jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
               "image": args.image, "scenarios": {}, "resourcePolicy": "random-loopback/tmpfs/no-down-v"}
    runtime(jar, rt)
    migrations, manifests, callbacks, callback_sources = {}, {}, {}, {}
    for service in SERVICES:
        migrations[service], manifests[service] = {}, {}
        callbacks[service], callback_sources[service] = {}, {}
        for name, revision in (("baseline", baseline), ("candidate", candidate)):
            directory = output / "sql" / name / service
            manifests[service][name] = materialize(revision, service, directory)
            migrations[service][name] = directory
            sources = materialize_callbacks(revision, service, output / "callbacks-src" / name / service)
            callback_sources[service][name] = sources
            callbacks[service][name] = compile_callbacks(sources, rt, output / "callbacks" / name / service)
    write(output / "sql-sha256.json", manifests)
    write(output / "callbacks-sha256.json", callback_sources)
    for scenario in ("empty", "upgrade"):
        results = {}
        summary["scenarios"][scenario] = results
        pg = IsolatedPostgres(scenario, args.image)
        summary.setdefault("projects", []).append(pg.project)
        try:
            pg.start()
            for service in SERVICES:
                print(f"migration acceptance: {scenario}/{service}", flush=True)
                try:
                    results[service] = service_scenario(pg, rt, service,
                            migrations[service]["baseline"], migrations[service]["candidate"], manifests[service],
                            output / f"{scenario}-{service}", scenario, callbacks[service])
                except Exception as error:
                    results[service] = {"passed": False, "failures": [type(error).__name__],
                                        "message": str(error), "database": SERVICES[service]}
                write(output / "report.json", summary)
        except Exception as error:
            summary.setdefault("environmentFailures", []).append(type(error).__name__ + ": " + str(error))
        finally:
            try:
                pg.close()
            except Exception as error:
                summary.setdefault("cleanupFailures", []).append(type(error).__name__)
            write(output / "report.json", summary)
    for service in SERVICES:
        empty = summary["scenarios"]["empty"].get(service, {})
        upgrade = summary["scenarios"]["upgrade"].get(service, {})
        if empty.get("schemaDigest") != upgrade.get("schemaDigest") or not empty.get("schemaDigest"):
            upgrade.setdefault("failures", []).append("EMPTY_UPGRADE_SCHEMA_MISMATCH")
            upgrade["passed"] = False
    summary["elapsedSeconds"] = round(time.time() - started, 2)
    summary["passed"] = all(all_passed(r) for r in summary["scenarios"].values()) \
            and not summary.get("environmentFailures") and not summary.get("cleanupFailures")
    write(output / "report.json", summary)
    print(json.dumps({"passed": summary["passed"], "report": str(output / "report.json"),
                      "elapsedSeconds": summary["elapsedSeconds"]}), flush=True)
    return 0 if summary["passed"] else 1
