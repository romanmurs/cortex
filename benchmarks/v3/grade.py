"""Inspect candidate diffs. The explicit --grade step compiles and runs the reviewed code."""
import argparse
from collections import Counter
import csv
from decimal import Decimal
import difflib
import hashlib
import json
from pathlib import Path

from trial import SERIES, CRITERIA, message, save
from evaluate import PROJECTS, CHECKS, resolver_info, summarize, HERE
from score import audit
from metrics import changes
import mb
import mk
import mr

PROBES = {"spring-batch": mb.check, "spring-kafka": mk.check, "realworld": mr.check}


def inspect(work, chosen, cases):
    for suite in chosen:
        tasks, order = SERIES[suite]
        for key, _ in order:
            if cases and key not in cases:
                continue
            original = work / "inputs" / tasks[key]["project"]
            seen = set()
            for mode in ("baseline", "cortex"):
                run = work / "runs" / f"{key}-{mode}"
                if not (run / "record.json").exists():
                    continue
                root = run / "repo"
                for name in changes(original, root):
                    print(run.name, name)
                    a, b = original / name, root / name
                    if not a.is_file() or not b.is_file():
                        print("Unexpected addition or deletion")
                        continue
                    digest = (name, hashlib.sha256(b.read_bytes()).digest())
                    if digest in seen:
                        print("Identical patch")
                        continue
                    seen.add(digest)
                    print("".join(difflib.unified_diff(a.read_text().splitlines(True),
                          b.read_text().splitlines(True), fromfile="original", tofile="candidate", n=1)))


def passes_gate(stats, criteria):
    return (stats["total"]["cortex"] <= stats["total"]["baseline"] * Decimal(str(criteria["total_token_ratio_at_most"]))
            and stats["seconds"]["cortex"] < stats["seconds"]["baseline"] * criteria["session_seconds_ratio_below"]
            and stats["passed"][1] - stats["passed"][0] >= criteria["required_pass_delta_at_least"])


def grade(work, output, chosen):
    plan = json.loads((work / "experiment.json").read_text())
    indexes = json.loads((work / "indexes.json").read_text())
    daemon = json.loads((work / "daemon.json").read_text())
    hashes = json.loads((HERE / "sources.json").read_text())
    assert plan["criteria"] == CRITERIA and plan["order"] == list(SERIES)
    assert set(indexes) == set(daemon) == set(hashes)
    assert all(v["commit"] == PROJECTS[p][1] and v["source_sha256"] == hashes[p]
               and v["modelId"] == plan["model_ids"][p] for p, v in indexes.items())
    threads = set()
    for suite in chosen:
        tasks, order = SERIES[suite]
        frozen = plan["series"][suite]
        assert frozen["tasks"] == tasks and frozen["order"] == [list(t) for t in order]
        pairs = []
        for key, first in order:
            task, pair = tasks[key], []
            for mode in ("baseline", "cortex"):
                folder = work / "runs" / f"{key}-{mode}"
                prompt = frozen["messages"][key][mode]
                assert prompt == message(task, mode)
                row, thread = audit(work, task, mode, first, indexes,
                                    probes=PROBES if suite == "multi" else CHECKS)
                assert thread not in threads
                threads.add(thread)
                assert row["model"] == plan["model"]
                assert row["prompt_sha256"] == hashlib.sha256(prompt.encode()).hexdigest()
                row.update(resolver_info(folder, task, mode, indexes[task["project"]]["snapshotId"],
                                         adaptive=True))
                if suite == "multi" and mode == "cortex" and row["focus"] != "multi":
                    row["requested_flags"] = False
                # Avoid disclosing absolute compiler paths in exported failure messages.
                if not row["passed"] and task["kind"] in ("multi", "edit"):
                    print("Check failed", key, mode, row["check"], flush=True)
                    if row["check"] != "wrong file set":
                        row["check"] = "JVM probe failed"
                print(key, mode, row["passed"], row["protocol_ok"], flush=True)
                pair.append(row)
            pairs.append(pair)
        rows, summary = summarize(pairs, indexes, plan)
        summary["daemon_seconds"] = round(sum(daemon[p]["seconds"] for p in summary["indexes"]), 3)
        summary["focus"] = Counter(b["focus"] for _, b in pairs)
        if suite == "multi":
            summary["criteria"] = CRITERIA
            summary["passed_gate"] = (summary["protocol_ok"] == len(rows) and
                                      passes_gate(summary["all"], CRITERIA))
            summary["target_files_hit"] = sum(b["target_files_hit"] for _, b in pairs)
            summary["target_files_total"] = sum(b["target_files_total"] for _, b in pairs)
        dest = output / suite
        dest.mkdir(parents=True, exist_ok=True)
        save(dest / "summary.json", summary)
        with (dest / "runs.csv").open("w", newline="", encoding="utf-8") as handle:
            writer = csv.DictWriter(handle, fieldnames=list(rows[0]), lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)
    save(output / "daemon.json", daemon)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("--grade", type=Path)
    parser.add_argument("--cases", nargs="+")
    parser.add_argument("--series", choices=SERIES, action="append")
    args = parser.parse_args()
    chosen = args.series or SERIES
    if args.grade:
        if args.cases:
            parser.error("--cases limits diff previews only")
        grade(args.work.resolve(), args.grade.resolve(), chosen)
    else:
        inspect(args.work.resolve(), chosen, args.cases)


if __name__ == "__main__":
    main()
