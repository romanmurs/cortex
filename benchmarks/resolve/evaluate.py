"""Inspect changes first. Grade reviewed candidate code only inside an isolated sandbox."""
import argparse
from collections import Counter
import csv
import difflib
import hashlib
import json
import re
from pathlib import Path

import batch
import kafka
from experiment import HERE, SERIES, message
from metrics import changes
from run import save
from score import audit, aggregate, PROBES

CHECKS = {**PROBES, "spring-kafka": kafka.check, "spring-batch": batch.check}
PROJECTS = json.loads((HERE / "projects.json").read_text())


def preview(work, selected):
    for tasks, schedule in SERIES.values():
        for key, _ in schedule:
            if selected and key not in selected:
                continue
            task = tasks[key]
            original = work / "inputs" / task["project"]
            for mode in ("baseline", "cortex"):
                folder = work / "runs" / f"{key}-{mode}"
                if not (folder / "record.json").exists():
                    continue
                candidate = folder / "repo"
                for name in changes(original, candidate):
                    path = candidate / name
                    print(folder.name, name)
                    if name != task.get("file") or not path.is_file():
                        print("Unexpected change. This candidate will fail.")
                        continue
                    print("".join(difflib.unified_diff(
                        (original / name).read_text().splitlines(True), path.read_text().splitlines(True),
                        fromfile="original", tofile="candidate", n=1)))


def resolver_info(folder, task, mode, snapshot, *, adaptive=False):
    record = json.loads((folder / "record.json").read_text())
    events = [json.loads(line) for line in (folder / "events.jsonl").read_text().splitlines()]
    calls = [e["item"] for e in events if e["type"] == "item.completed"
             and e["item"]["type"] == "mcp_tool_call"]
    assert mode != "baseline" or not calls
    responses = []
    for c in calls:
        if c.get("server") != "cortex" or c.get("tool") != "resolve_task":
            continue
        data = (c.get("result") or {}).get("structured_content") or {}
        if c.get("status") == "completed" and not c.get("error") and data.get("snapshotId") == snapshot:
            assert data["freshness"] == "verified"
            if data.get("searchMode") != "hybrid":
                raise ValueError(f"{folder.name} used a different search mode")
            responses.append(data)
    first = responses[0] if responses else {}
    names = [first.get("entry", "")] + [snippet["name"] for snippet in first.get("snippets", [])]
    targets = task.get("production", task.get("methods", []))
    entry = names[0].partition("(")[0]
    snippets = [n.partition("(")[0] for n in names[1:]]
    required = task.get("tests") or []
    found_test = any(any(item.startswith(t + "(") for t in required) for item in first.get("tests", []))
    actions = [e["item"] for e in events if e["type"] == "item.completed" and
               e["item"]["type"] in ("mcp_tool_call", "command_execution", "file_change")]
    test_in_shell = any(
        re.search(r"(?<![\w$])" + re.escape(t.rsplit(".", 1)[-1]) + r"\s*\(",
                  action.get("aggregated_output") or "")
        for action in actions if action["type"] == "command_execution" for t in required)
    initial = actions[0] if actions else {}
    args = initial.get("arguments") or {}
    first_call = initial.get("tool") == "resolve_task"
    options = (args.get("includeTests", True) == (task.get("kind") == "trace")
               and bool(args.get("impact")) == (task.get("tool") == "get_impact")
               and bool(args.get("route")) == (task.get("tool") == "get_task_context"))
    record_fields = dict(lookup=bool(responses), protocol_ok=(not calls if mode == "baseline" else bool(responses)),
                search_mode=first.get("searchMode", ""), resolve_first=first_call,
                requested_flags=options if first_call else "",
                resolve_calls=sum(c.get("tool") == "resolve_task" for c in calls),
                resolve_ok=len(responses), entry=entry, entry_hit=entry in targets,
                snippet_hit=bool(set(snippets) & set(targets)),
                test_in_shell=test_in_shell if required else "",
                test_list_hit=found_test if required else "", selection=first.get("selection", ""),
                clipped=first.get("truncated", ""), snippet_count=len(snippets),
                resolver_seconds=next((x["seconds"] for x in record["mcp"]
                                       if x["tool"] == "resolve_task" and x["ok"]), ""))


    if adaptive:
        paths = {snippet["path"] for snippet in first.get("snippets", [])}
        paths.add(first.get("location", "").rpartition(":")[0])
        targets = set(task.get("files", []))
        record_fields.update(focus=first.get("focus", ""), target_files_hit=len(targets & paths),
                             target_files_total=len(targets))
    return record_fields


def summarize(pairs, indexes, config):
    rows = [r for pair in pairs for r in pair]
    summary = {"all": aggregate(pairs)}
    for field in ("project", "kind", "first"):
        for val in sorted({r[field] for r in rows}):
            summary[f"{field}_{val}"] = aggregate([p for p in pairs if p[0][field] == val])
    summary["both_correct"] = aggregate([p for p in pairs if p[0]["passed"] and p[1]["passed"]])
    summary["tools"] = Counter(n for row in rows for n in row["mcp_tools"].split())
    summary["indexes"] = {p: {k: v for k, v in idx.items() if k != "snapshotId"}
                          for p, idx in indexes.items() if p in {r["project"] for r in rows}}
    summary["index_seconds"] = round(sum(idx["seconds"] for idx in summary["indexes"].values()), 4)
    summary["config"] = {k: config[k] for k in ("codex", "model", "effort", "timeout", "cortex")}
    summary["sessions"] = len(rows)
    summary["protocol_ok"] = sum(row["protocol_ok"] for row in rows)
    summary["mcp_text_bytes"] = sum(row["mcp_text_bytes"] for row in rows)
    summary["first_resolution"] = {k: sum(bool(b[k]) for _,b in pairs)
                                   for k in ("entry_hit", "snippet_hit", "test_list_hit", "clipped")}
    summary["test_in_shell"] = [sum(bool(r["test_in_shell"]) for r in side) for side in zip(*pairs)]
    summary["first_resolution"]["first_action"] = sum(b["resolve_first"] for _,b in pairs)
    summary["first_resolution"]["requested_flags"] = sum(bool(b["requested_flags"]) for _,b in pairs)
    summary["first_resolution"]["traces"] = sum(b["kind"] == "trace" for _,b in pairs)
    return rows, summary


def grade(work, dest, chosen):
    config = json.loads((work / "experiment.json").read_text())
    indexes = json.loads((work / "indexes.json").read_text())
    expected = json.loads((HERE / "sources.json").read_text())
    assert all(v["commit"] == PROJECTS[p][1] and v["source_sha256"] == expected[p]
               for p, v in indexes.items())
    threads = set()
    for suite in chosen or SERIES:
        tasks, schedule = SERIES[suite]
        plan = config["series"][suite]
        assert tasks == plan["tasks"] and plan["order"] == [list(s) for s in schedule]
        pairs = []
        for key, first in schedule:
            task, pair = tasks[key], []
            for mode in ("baseline", "cortex"):
                folder = work / "runs" / f"{key}-{mode}"
                prompt = plan["messages"][key][mode]
                assert message(task, mode) == prompt
                row, thread = audit(work, task, mode, first, indexes, probes=CHECKS)
                assert thread not in threads
                threads.add(thread)
                assert row["model"] == config["model"]
                assert row["prompt_sha256"] == hashlib.sha256(prompt.encode()).hexdigest()
                row.update(resolver_info(folder, task, mode, indexes[task["project"]]["snapshotId"]))
                print(key, mode, row["passed"], row["check"], row["protocol_ok"], flush=True)
                pair.append(row)
            pairs.append(pair)
        rows, summary = summarize(pairs, indexes, config)
        output = dest / suite
        output.mkdir(parents=True, exist_ok=True)
        save(output / "summary.json", summary)
        with (output / "runs.csv").open("w", newline="", encoding="utf-8") as handle:
            writer = csv.DictWriter(handle, fieldnames=list(rows[0]), lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("--grade", type=Path, help="Execute reviewed changes and export metrics here")
    parser.add_argument("--series", choices=SERIES, action="append")
    parser.add_argument("--cases", nargs="+", help="Limit preview to these cases")
    args = parser.parse_args()
    if args.grade:
        grade(args.work.resolve(), args.grade.resolve(), args.series)
    else:
        preview(args.work.resolve(), args.cases)


if __name__ == "__main__":
    main()
