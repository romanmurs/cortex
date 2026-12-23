"""Re-run the agent pilot with resolve_task, plus two new Spring libraries."""
import argparse
import hashlib
import os
import json
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
# Reuse the pilot's exact session driver, model, timeouts and baseline prompts.
sys.path.insert(0, str(HERE.parent / "agent"))
from run import (INSTRUCTIONS, MODES, RETURN, SCHEDULE, TASKS, LIMIT, MODEL,
                 run_one, save)
from graph_run import GRAPH, END

LARGE = {task["id"]: task for name in ("kafka", "batch")
         for task in json.loads((HERE / f"{name}.json").read_text())}
LARGE_ORDER = [
    ("k1", "baseline"), ("b4", "cortex"), ("b2", "baseline"), ("k3", "cortex"),
    ("k2", "cortex"), ("b3", "baseline"), ("b1", "cortex"), ("k4", "baseline")
]
SERIES = {
    "repeat": (TASKS, SCHEDULE),
    "large": (LARGE, LARGE_ORDER),
    "graph": ({t["id"]: t for t in GRAPH}, [(t["id"], t["first"]) for t in GRAPH]),
}
HINT = ("Для навигации начни с одного вызова resolve_task через MCP cortex. "
        "Передай в task краткие английские ключевые слова или имя символа. "
        "Статус уже включён. По необходимости ищи и читай локальные исходники.")
EXTRA = {
    "trace": " Для поиска метода и теста оставь includeTests включённым.",
    "edit": " Для правки передай includeTests=false.",
    "get_task_context": " Передай известный маршрут в route, includeTests=false.",
    "get_impact": " Передай имя Class.method в task и impact=true, includeTests=false."
}


def message(t, mode):
    start = INSTRUCTIONS
    end = END if t["kind"] == "graph" else RETURN[t["kind"]]
    if t["id"] in LARGE:
        start = start.replace("с src/ из текущей папки", "с Java-исходниками модулей в текущей папке")
        end = end.replace("файл src/main/java", "файл в src/main/java одного из модулей")
    hint = MODES["baseline"] if mode == "baseline" else HINT + EXTRA[t.get("tool", t["kind"])]
    return "\n\n".join([start, hint, t["prompt"], end])


def plan():
    series = {}
    for key, (tasks, order) in SERIES.items():
        assert sorted(tasks) == sorted(t for t, _ in order)
        series[key] = {"tasks": tasks, "order": order,
                       "messages": {k: {m: message(t, m) for m in ("baseline", "cortex")}
                                    for k, t in tasks.items()}}
    return json.loads(json.dumps(dict(model=MODEL, effort="low", timeout=LIMIT, series=series,
        codex=subprocess.check_output(["codex", "--version"], text=True).strip())))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    parser.add_argument("--series", choices=SERIES, action="append")
    args = parser.parse_args()
    work, cli = args.work.resolve(), args.cli.resolve()
    model_dir = Path(os.environ["CORTEX_MODEL"]).resolve(strict=True)
    indexes = json.loads((work / "indexes.json").read_text())
    hashes = json.loads((HERE / "sources.json").read_text())
    assert {k: idx["source_sha256"] for k,idx in indexes.items()} == hashes
    assert all(idx["searchMode"] == "hybrid" for idx in indexes.values())
    frozen = work / "experiment.json"
    config = plan()
    config["model_ids"] = {k: v["modelId"] for k, v in indexes.items()}
    config["cortex"] = subprocess.check_output([str(cli), "--version"], text=True).strip()
    if frozen.exists():
        if json.loads(frozen.read_text()) != config:
            raise RuntimeError("Experiment changed. Start in a fresh directory.")
    else:
        save(frozen, config)
    execute(work, cli, indexes, model_dir, args.series or SERIES, SERIES, message)


def execute(work, cli, indexes, model_dir, suites, cases, build_prompt, sockets=None):
    for suite in suites:
        tasks, order = cases[suite]
        for key, first in order:
            for attempt in range(2):
                previous = work / "incomplete" / key
                order_pair = (first, "baseline" if first == "cortex" else "cortex")
                for mode in order_pair:
                    prompt = build_prompt(tasks[key], mode)
                    run_one(work, cli, tasks[key], mode, first, indexes, prompt, model_dir=model_dir,
                            socket_path=sockets[tasks[key]["project"]] if sockets else None)
                    record = json.loads((work / "runs" / f"{key}-{mode}" / "record.json").read_text())
                    assert record["prompt_sha256"] == hashlib.sha256(prompt.encode()).hexdigest()
                    for call in record["mcp"]:
                        if call["tool"] == "resolve_task" and call["ok"] and call["mode"] != "hybrid":
                            raise RuntimeError(f"{key} used {call['mode']} search. Check MCP model options.")
                    if record["external_calls"]:
                        raise RuntimeError(f"Unexpected tools for {key}-{mode}.")
                    if record["completed"] and record["exit"] == 0:
                        continue
                    if previous.exists() or attempt:
                        raise RuntimeError(f"Inspect logs for {key}-{mode}. No partial scores.")
                    # Retry a whole pair once only on missing telemetry or CLI failure.
                    previous.mkdir(parents=True)
                    for side in order_pair:
                        folder = work / "runs" / f"{key}-{side}"
                        if folder.exists():
                            folder.rename(previous / folder.name)
                    print(f"Incomplete pair {key}, repeating both conditions once", flush=True)
                    break
                else:
                    break


if __name__ == "__main__":
    main()
