"""Materialize pinned Java sources, then measure one full hybrid index per project."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tarfile
import time

HERE = Path(__file__).resolve().parent
PROJECTS = json.loads((HERE / "projects.json").read_text())


def digest(path):
    result = hashlib.sha256()
    for f in sorted(path.rglob("*")):
        if f.is_symlink():
            raise ValueError(f"Unexpected symlink {f}")
        if f.is_file():
            result.update(f.relative_to(path).as_posix().encode() + b"\0")
            result.update(hashlib.sha256(f.read_bytes()).digest())
    return result.hexdigest()


def fetch(work, name, repo, revision):
    path = work / "inputs" / name
    mirror = work / "refs" / name
    mirror.mkdir(parents=True, exist_ok=True)
    subprocess.run(["git", "init", "--quiet", str(mirror)], check=True)
    git = ["git", "-C", str(mirror)]
    subprocess.run(git + ["fetch", "--depth=1", "--quiet",
                           f"https://github.com/{repo}.git", revision], check=True)
    assert subprocess.check_output(git + ["rev-parse", "FETCH_HEAD"], text=True).strip() == revision
    prefix = "*/" if name in {"spring-kafka", "spring-batch"} else ""
    paths = [prefix + f"src/{scope}/java/*.java" for scope in ("main", "test")]
    data = subprocess.check_output(git + ["archive", revision, *paths])
    path.mkdir(parents=True, exist_ok=False)
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        for member in archive:
            if member.isfile() and member.name.endswith(".java"):
                archive.extract(member, path, filter="data")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    parser.add_argument("--existing", action="store_true", help="Use prepared work/inputs")
    args = parser.parse_args()
    work = args.work.resolve()
    reports = {}
    for name, (repo, revision) in PROJECTS.items():
        if not args.existing:
            fetch(work, name, repo, revision)
        root = work / "inputs" / name
        source_hash = digest(root)
        expected = json.loads((HERE / "sources.json").read_text())[name]
        if source_hash != expected:
            raise ValueError(f"{name} source hash differs from the pinned Java snapshot")
        start = time.monotonic()
        result = json.loads(subprocess.check_output([
            str(args.cli.resolve()), "index", "--force", "--root", str(root),
            "--home", str(work / "cache"), "--format", "json"
        ], text=True, timeout=1200))
        elapsed = round(time.monotonic() - start, 3)
        assert result["searchMode"] == "hybrid" and result["vectors"] > 0
        record = {k: result[k] for k in (
            "sourceCount", "nodeCount", "edgeCount", "vectors", "diagnosticCount",
            "modelId", "completeness", "searchMode", "snapshotId"
        )}
        reports[name] = dict(record, source_sha256=source_hash, commit=revision, seconds=elapsed)
        (work / "indexes.json").write_text(json.dumps(reports, indent=2) + "\n")
        print(name, elapsed, result["nodeCount"], result["searchMode"], flush=True)


if __name__ == "__main__":
    main()
