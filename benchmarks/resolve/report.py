"""Render three separate, paired resolve_task experiments as a self-contained HTML file."""
import argparse
import csv
import json
from pathlib import Path
import math
import re
from statistics import median

HERE = Path(__file__).resolve().parent
AGENT = HERE.parent / "agent"
TASK_FILES = {
    "repeat": (AGENT / "realworld.json", AGENT / "petclinic.json", AGENT / "rest.json"),
    "large": (HERE / "batch.json", HERE / "kafka.json"),
    "graph": (AGENT / "graph.json",),
}


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def number(value):
    parsed = float(value)
    if not math.isfinite(parsed) or parsed < 0:
        raise ValueError(f"Invalid measurement {value!r}")
    return parsed


def session(row):
    # Only export sanitized metrics and the final method identifiers.
    record = {key: row[key] for key in ("first", "start", "model", "mcp_tools", "answer", "check")}
    for key in ("seconds", "turn_seconds", "input_tokens", "cached_input_tokens",
                "output_tokens", "total", "fresh_input", "fresh_plus_output",
                "commands", "mcp_calls", "mcp_ok", "mcp_text_bytes"):
        record[key] = number(row[key])
    for key in ("passed", "protocol_ok"):
        if row[key] not in {"True", "False"}:
            raise ValueError(f"Missing flag {key} for {row['id']}")
        record[key] = row[key] == "True"
    record.update(entry=row["entry"], search=row["search_mode"], selection=row["selection"],
                  entry_hit=row["entry_hit"] == "True", snippet_hit=row["snippet_hit"] == "True",
                  test_hit=row["test_list_hit"] == "True", first_action=row["resolve_first"] == "True")
    if (record["total"] != record["input_tokens"] + record["output_tokens"]
            or record["fresh_input"] != record["input_tokens"] - record["cached_input_tokens"]
            or record["fresh_plus_output"] != record["fresh_input"] + record["output_tokens"]):
        raise ValueError(f"Inconsistent tokens for {row['id']}")
    return record


def load_series(folder, files, projects):
    tasks = {item["id"]: item for file in files for item in read_json(file)}
    summary = read_json(folder / "summary.json")
    pairs = {}
    with (folder / "runs.csv").open("r", encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            key, mode = row["id"], row["mode"]
            task = tasks[key]
            if mode not in ("baseline", "cortex") or mode in pairs.get(key, {}):
                raise ValueError(f"Invalid or duplicate mode for {key}")
            if row["project"] != task["project"] or row["kind"] != task["kind"]:
                raise ValueError(f"Unexpected task for {key}")
            pairs.setdefault(key, {"task": task})[mode] = session(row)
    if set(pairs) != set(tasks) or any(len(pair) != 3 for pair in pairs.values()):
        raise ValueError(f"Incomplete paired run in {folder}")
    for key, pair in pairs.items():
        a, b = pair["baseline"], pair["cortex"]
        if a["model"] != b["model"] or a["first"] != b["first"] or a["first"] not in ("baseline", "cortex"):
            raise ValueError(f"Mixed model or order in pair {key}")
    indexes = {}
    for key in sorted({task["project"] for task in tasks.values()}):
        repo, sha = projects[key]
        entry = summary["indexes"][key]
        if (not re.fullmatch(r"[\w.-]+/[\w.-]+", repo) or not re.fullmatch("[0-9a-f]{40}", sha)
                or entry.get("commit", sha) != sha):
            raise ValueError(f"Invalid source revision for {key}")
        indexes[key] = dict(repo=repo, sha=sha, seconds=number(entry["seconds"]),
                            sources=entry.get("sourceCount"), completeness=entry.get("completeness"))
    config = summary["config"]
    return {"pairs": list(pairs.values()), "indexes": indexes,
            "config": {k: config.get(k) for k in ("codex", "model", "effort", "timeout", "cortex")}}


def render(folder, target):
    projects = read_json(HERE / "projects.json")
    data = {key: load_series(folder / key, files, projects) for key, files in TASK_FILES.items()}
    replay = folder / "replay.csv"
    if replay.exists():
        with replay.open(encoding="utf-8", newline="") as stream:
            timings = list(csv.DictReader(stream))
        for series in data.values():
            for project, entry in series["indexes"].items():
                group = [r for r in timings if r["project"] == project]
                warm = [number(r["call_ms"]) for r in group if r["iteration"] == "2"]
                if warm and all(r["same_payload"] == "True" for r in group):
                    entry["replay"] = dict(queries=len(warm), median_ms=round(median(warm)))
    encoded = json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    template = (HERE / "comparison.html").read_text(encoding="utf-8")
    page = template.replace("/*DATA*/null", encoded.replace("<", "\\u003c"))
    target.write_text(page, encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results_dir", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    render(args.results_dir, args.destination)
