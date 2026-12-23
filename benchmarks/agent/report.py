"""Build the standalone Russian comparison report from sanitized data."""
import csv
import json
from pathlib import Path
import sys
from prepare import HERE, PROJECTS
from run import TASKS, SCHEDULE
from graph_run import GRAPH


def load(folder, tasks):
    data = json.loads((folder / "summary.json").read_text())
    rows = {}
    with (folder / "runs.csv").open(encoding="utf-8", newline="") as f:
        for record in csv.DictReader(f):
            trimmed = {k: record[k] for k in ("id", "project", "kind", "first", "mode", "mcp_tools")}
            trimmed.update({k: float(record[k]) for k in (
                "seconds", "turn_seconds", "input_tokens", "output_tokens", "total",
                "fresh_input", "fresh_plus_output", "cached_input_tokens", "commands", "mcp_text_bytes"
            )})
            trimmed["ok"] = record["passed"] == "True"
            rows[record["id"], record["mode"]] = trimmed
    payload = {"config": data["config"], "indexes": data["indexes"], "projects": PROJECTS,
               "pairs": [dict(task=task, base=rows[task["id"], "baseline"],
                              cx=rows[task["id"], "cortex"]) for task in tasks]}
    return payload


def render(folder, target):
    payload = load(folder, [TASKS[key] for key, _ in SCHEDULE])
    if (folder / "graph" / "runs.csv").exists():
        payload["extra"] = load(folder / "graph", GRAPH)["pairs"]
    encoded = json.dumps(payload, ensure_ascii=False).replace("<", "\\u003c")
    html = (HERE / "comparison.html").read_text().replace("/*DATA*/null", encoded)
    target.write_text(html, encoding="utf-8")


if __name__ == "__main__":
    render(Path(sys.argv[1]), Path(sys.argv[2]))
