"""Replay the same 0.2 tool arguments against a 0.3 snapshot, without an agent."""
import argparse
import csv
import json
import os
from pathlib import Path
import subprocess

from trial import previous
from replay import captured

TASKS = {k: t for tasks, _ in previous.SERIES.values() for k, t in tasks.items()}


def metrics(task, data):
    tests = task.get("tests") or []
    names = {node["name"].partition("(")[0] for node in data["snippets"]}
    listed = [s.partition("(")[0] for s in data["tests"]]
    return dict(bytes=len(json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()),
                method_excerpt=int(bool(names.intersection(task["production"]))) if task.get("production") else "",
                test_first=int(bool(listed) and listed[0] in tests) if tests else "",
                test_list=int(bool(set(listed).intersection(tests))) if tests else "",
                test_excerpt=int(bool(names.intersection(tests))) if tests else "")


def compare(old, work, cli):
    indexes = json.loads((work / "indexes.json").read_text())
    reference = json.loads((old / "indexes.json").read_text())
    hashes = json.loads((previous.HERE / "sources.json").read_text())
    rows = []
    for project, calls in captured(old).items():
        ix = indexes[project]
        assert ix["source_sha256"] == reference[project]["source_sha256"] == hashes[project]
        assert ix["modelId"] == reference[project]["modelId"]
        cmd = [str(cli), "serve", "--stdio", "--root", str(work / "inputs" / project),
               "--home", str(work / "cache"), "--model", str(Path(os.environ["CORTEX_MODEL"]).resolve())]
        requests = [dict(method="initialize", params={})]
        for _, key, args, expected in calls:
            assert "snapshotId" not in args and TASKS[key]["project"] == project
            assert expected["searchMode"] == "hybrid" and expected["freshness"] == "verified"
            requests.append(dict(method="tools/call", params={"name": "resolve_task", "arguments": args}))
        stream = "".join(json.dumps(dict(r, jsonrpc="2.0", id=i)) + "\n"
                         for i, r in enumerate(requests, 1))
        lines = subprocess.check_output(cmd, text=True, input=stream, timeout=120).splitlines()
        assert len(lines) == len(requests)
        for i, (_, key, args, expected) in enumerate(calls, 2):
            reply = json.loads(lines[i - 1])
            assert reply["id"] == i and not reply["result"]["isError"]
            data = reply["result"]["structuredContent"]
            assert data["snapshotId"] == ix["snapshotId"] and data["freshness"] == "verified"
            assert data["searchMode"] == "hybrid"
            task = TASKS[key]
            row = dict(id=key, project=project, kind=task["kind"], focus=data["focus"])
            for version, payload in (("v2", expected), ("v3", data)):
                row.update({version + "_" + k: v for k, v in metrics(task, payload).items()})
            rows.append(row)
    if sorted(row["id"] for row in rows) != sorted(TASKS):
        raise ValueError("Expected the full set of earlier queries")
    return rows


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("old", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    rows = compare(args.old.resolve(), args.work.resolve(), args.cli.resolve())
    with args.output.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    print({k: sum(row[k] or 0 for row in rows) for k in rows[0] if k.startswith("v")})
