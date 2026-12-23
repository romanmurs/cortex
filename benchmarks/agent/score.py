"""Preview candidate changes. Run the separate grade step in a sandbox after review."""
import argparse
from collections import Counter
import csv
import difflib
import hashlib
import json
from pathlib import Path
from statistics import median

import petclinic
import realworld
import rest
from metrics import changes, compare, count, trace_answer, graph_answer
from graph_run import GRAPH
from prepare import PROJECTS, digest
from run import HERE, SCHEDULE, TASKS, save

PROBES = {"realworld": realworld.check, "petclinic": petclinic.check, "clinic-rest": rest.check}
FIELDS = ("seconds", "turn_seconds", "total", "input_tokens", "cached_input_tokens",
          "fresh_input", "output_tokens", "fresh_plus_output", "commands", "mcp_calls")


def preview(work, selected):
    printed = set()
    for case, _ in SCHEDULE:
        if selected and case not in selected:
            continue
        task = TASKS[case]
        original = work / "inputs" / task["project"]
        for mode in ("baseline", "cortex"):
            run = work / "runs" / f"{case}-{mode}"
            if not (run / "record.json").exists():
                continue
            root = run / "repo"
            for rel in changes(original, root):
                path = root / rel
                print(run.name, rel)
                if not path.is_file() or rel != task.get("file"):
                    print("Unexpected change. This candidate will fail.")
                    continue
                checksum = digest(root)
                if checksum in printed:
                    print("Identical patch")
                    continue
                printed.add(checksum)
                print("".join(difflib.unified_diff(
                    (original / rel).read_text().splitlines(True), path.read_text().splitlines(True),
                    fromfile="original", tofile="candidate", n=1)))


def audit(work, task, mode, first, indexes, probes=None):
    folder = work / "runs" / f"{task['id']}-{mode}"
    r = json.loads((folder / "record.json").read_text())
    assert (r["id"], r["mode"], r["first"]) == (task["id"], mode, first)
    events = [json.loads(line) for line in (folder / "events.jsonl").read_text().splitlines()]
    calls = [e["item"] for e in events if e["type"] == "item.completed"]
    usage = [e["usage"] for e in events if e["type"] == "turn.completed"]
    if len(usage) != 1 or usage[0] != r["usage"] or r["timed_out"] or r["exit"] != 0:
        raise ValueError(f"{folder.name} has incomplete telemetry. Do not compare partial pairs.")
    assert len([e for e in events if e["type"] == "thread.started"]) == 1
    thread = next(e["thread_id"] for e in events if e["type"] == "thread.started")
    assert not r["external_calls"]
    tools = [c for c in calls if c["type"] == "mcp_tool_call"]
    assert len(tools) == len(r["mcp"])
    assert mode != "baseline" or not tools
    payloads = [((c.get("result") or {}).get("content") or []) for c in tools]
    volume = sum(len(e.get("text", "").encode()) for entries in payloads for e in entries)
    names = [c["tool"] for c in tools]
    status_bytes = sum(len(e.get("text", "").encode()) for call, entries in zip(tools, payloads)
                       if call["tool"] == "index_status" for e in entries)
    wrappers = sum(c["type"] == "tool_call" for c in calls)
    lookup = any(c["ok"] and c["tool"] in ("search_symbols", "get_task_context", "get_impact")
                 for c in r["mcp"])
    successful = {c["tool"] for c in r["mcp"] if c["ok"]}
    compliant = (not tools if mode == "baseline" else
                 task["tool"] in successful if task["kind"] == "graph" else lookup)
    orig = work / "inputs" / task["project"]
    assert digest(orig) == indexes[task["project"]]["source_sha256"]
    root = folder / "repo"
    modified = changes(orig, root)
    if task["kind"] == "trace":
        passed = not modified and trace_answer(task, r["answer"])
        reason = "exact pair" if passed else "answer or files differ"
    elif task["kind"] == "graph":
        passed = not modified and graph_answer(task, r["answer"])
        reason = "exact method set" if passed else "set or files differ"
    elif task["kind"] == "multi":
        if modified != sorted(task["files"]) or not all((root / p).is_file() for p in modified):
            passed, reason = False, "wrong file set"
        else:
            passed, reason = probes[task["project"]](task["id"], root)
    elif modified != [task["file"]] or not (root / task["file"]).is_file():
        passed, reason = False, "wrong file set"
    else:
        passed, reason = (probes or PROBES)[task["project"]](task["id"], root)
    csv_fields = ("id", "project", "kind", "mode", "first", "model", "start", "seconds",
                  "turn_seconds", "commands", "test_seen_s", "prompt_sha256")
    row = {k: r[k] for k in csv_fields}
    row.update(r["usage"])
    row.update(count(r["usage"]))
    row.update(tool_call_events=wrappers, status_bytes=status_bytes, mcp_calls=len(names), mcp_ok=sum(c["ok"] for c in r["mcp"]),
               mcp_tools=" ".join(names), mcp_text_bytes=volume, lookup=lookup, protocol_ok=compliant,
               changed_files=len(modified), output_sha256=digest(root), passed=passed,
               check=reason if passed else reason.splitlines()[0][:130], answer=r["answer"])
    return row, thread


def aggregate(pairs):
    group = {k: compare(pairs, k) for k in FIELDS}
    group["n"] = len(pairs)
    group["passed"] = [sum(x[i]["passed"] for x in pairs) for i in (0, 1)]
    group["median_seconds"] = [round(median(x[i]["seconds"] for x in pairs), 4)
                               for i in (0, 1)] if pairs else []
    visible = [p for p in pairs if all(r["test_seen_s"] is not None for r in p)]
    group["test_seen_pairs"] = len(visible)
    if visible:
        group["test_seen_s"] = compare(visible, "test_seen_s")
    return group


def grade(work, output, graph=False):
    indexes = json.loads((work / "indexes.json").read_text())
    if graph:
        plan = json.loads((work / "graph-plan.json").read_text())
        assert plan["tasks"] == GRAPH
        tasks = {t["id"]: t for t in GRAPH}
        schedule = [(t["id"], t["first"]) for t in GRAPH]
    else:
        plan = json.loads((work / "plan.json").read_text())
        assert plan["tasks"] == TASKS and plan["schedule"] == [list(s) for s in SCHEDULE]
        tasks, schedule = TASKS, SCHEDULE
    assert all(v["commit"] == PROJECTS[p][1] for p, v in indexes.items())
    pairs, threads = [], set()
    for key, first in schedule:
        pair = []
        for mode in ("baseline", "cortex"):
            row, thread = audit(work, tasks[key], mode, first, indexes)
            assert thread not in threads
            threads.add(thread)
            pair.append(row)
            print(key, mode, row["passed"], row["check"], flush=True)
        pairs.append(pair)
    rows = [r for pair in pairs for r in pair]
    summary = {"all": aggregate(pairs)}
    for field in ("project", "kind", "first"):
        for val in sorted({r[field] for r in rows}):
            summary[f"{field}_{val}"] = aggregate([p for p in pairs if p[0][field] == val])
    summary["both_correct"] = aggregate([p for p in pairs if p[0]["passed"] and p[1]["passed"]])
    summary["tools"] = Counter(n for row in rows for n in row["mcp_tools"].split())
    summary["indexes"] = {p: {k: v for k, v in idx.items() if k != "snapshotId"}
                          for p, idx in indexes.items()}
    summary["index_seconds"] = round(sum(idx["seconds"] for idx in indexes.values()), 4)
    summary["config"] = {k: plan[k] for k in ("codex", "model", "effort", "timeout")}
    summary["sessions"] = len(threads)
    summary["status_bytes"] = sum(row["status_bytes"] for row in rows)
    summary["mcp_text_bytes"] = sum(row["mcp_text_bytes"] for row in rows)
    summary["protocol_ok"] = sum(row["protocol_ok"] for row in rows)
    output.mkdir(parents=True, exist_ok=True)
    save(output / "summary.json", summary)
    with (output / "runs.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("--grade", type=Path, help="Execute reviewed changes and export metrics here")
    parser.add_argument("--cases", nargs="+", help="Limit preview to these cases")
    parser.add_argument("--graph", action="store_true", help="Grade the separate graph suite")
    args = parser.parse_args()
    if args.grade:
        grade(args.work.resolve(), args.grade.resolve(), args.graph)
    else:
        preview(args.work.resolve(), args.cases)


if __name__ == "__main__":
    main()
