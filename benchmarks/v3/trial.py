"""Cortex 0.3. Freeze the complete schedule before starting the first agent."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "resolve"))
import experiment as previous
from run import save, INSTRUCTIONS, MODES

MULTI = {task["id"]: task for key in ("mk", "mb", "mr")
         for task in json.loads((HERE / f"{key}.json").read_text())}
ORDER = [("mk1", "baseline"), ("mb2", "cortex"), ("mr1", "baseline"),
         ("mb1", "baseline"), ("mk2", "cortex"), ("mr2", "cortex")]
SERIES = {"multi": (MULTI, ORDER), **previous.SERIES}
CRITERIA = {"primary": "multi", "total_token_ratio_at_most": 0.70,
            "session_seconds_ratio_below": 1.0, "required_pass_delta_at_least": 0}
END = """Измени ровно три существующих файла в src/main/java соответствующих модулей.
Не меняй тесты, не добавляй файлов. Итог строго одной строкой JSON
{"files":["относительный путь 1","относительный путь 2","относительный путь 3"]}."""


def message(task, mode):
    if task["kind"] != "multi":
        return previous.message(task, mode)
    start = INSTRUCTIONS.replace("с src/ из текущей папки", "с Java-исходниками модулей в текущей папке")
    hint = (MODES["baseline"] if mode == "baseline" else previous.HINT +
            " Передай focus=multi и includeTests=false.")
    return "\n\n".join([start, hint, task["prompt"], END])


def plan(cli, indexes):
    config = previous.plan()
    config["series"]["multi"] = {"tasks": MULTI, "order": ORDER, "messages": {
        key: {m: message(t, m) for m in ("baseline", "cortex")} for key, t in MULTI.items()}}
    config["cortex"] = subprocess.check_output([str(cli), "--version"], text=True).strip()
    config["model_ids"] = {k: v["modelId"] for k, v in indexes.items()}
    config["criteria"] = CRITERIA
    config["order"] = list(SERIES)
    return json.loads(json.dumps(config))


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def start(stack, work, cli, project, path, model, reference):
    log = stack.enter_context((work / f"{project}-daemon.log").open("ab"))
    t = time.monotonic()
    proc = subprocess.Popen([str(cli), "daemon", "--root", str(work / "inputs" / project),
                            "--socket", str(path), "--home", str(work / "cache"),
                            "--model", str(model)], stdin=subprocess.DEVNULL, stdout=log, stderr=log)
    stack.callback(stop, proc)
    while not path.exists():
        if proc.poll() is not None or time.monotonic() - t > 60:
            raise RuntimeError(f"Daemon startup failed for {project}. Inspect private log.")
        time.sleep(0.01)
    bound = time.monotonic() - t
    # Fixed, task-independent warmup for the JVM, snapshot, graph, model and tokenizer.
    requests = [{"method": "initialize", "params": {}},
                {"method": "tools/call", "params": {"name": "resolve_task", "arguments": {
                    "task": "service", "includeTests": False, "includeSource": False, "maxTokens": 800}}}]
    stream = "".join(json.dumps(dict(r, jsonrpc="2.0", id=i)) + "\n"
                     for i, r in enumerate(requests, 1))
    response = subprocess.check_output([str(cli), "connect", "--socket", str(path)],
                                       input=stream, text=True, timeout=60)
    data = json.loads(response.splitlines()[-1])["result"]["structuredContent"]
    if (data.get("snapshotId") != reference["snapshotId"] or data.get("freshness") != "verified"
            or data.get("searchMode") != "hybrid"):
        raise ValueError(f"{project} readiness check failed: {data.get('error')}")
    return {"seconds": round(time.monotonic() - t, 3), "bind_seconds": round(bound, 3)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    parser.add_argument("--preflight", action="store_true", help="Check all daemons without agents")
    args = parser.parse_args()
    work, cli = args.work.resolve(), args.cli.resolve()
    model = Path(os.environ["CORTEX_MODEL"]).resolve(strict=True)
    indexes = json.loads((work / "indexes.json").read_text())
    hashes = json.loads((previous.HERE / "sources.json").read_text())
    assert {k: idx["source_sha256"] for k, idx in indexes.items()} == hashes
    assert all(idx["searchMode"] == "hybrid" for idx in indexes.values())
    config = plan(cli, indexes)
    frozen = work / "experiment.json"
    if frozen.exists() and json.loads(frozen.read_text()) != config:
        raise RuntimeError("Experiment changed. Start in a fresh directory.")
    if not args.preflight and not frozen.exists():
        save(frozen, config)
    with ExitStack() as stack:
        # Keep socket paths short enough for macOS. TemporaryDirectory is user-only.
        folder = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="cx-", dir="/tmp")))
        sockets, timings = {}, {}
        for i, (project, reference) in enumerate(indexes.items()):
            sockets[project] = folder / f"s{i}"
            timings[project] = start(stack, work, cli, project, sockets[project], model, reference)
            print("READY", project, timings[project], flush=True)
        if args.preflight:
            return
        if not (work / "daemon.json").exists():
            save(work / "daemon.json", timings)
        previous.execute(work, cli, indexes, model, SERIES, SERIES, message, sockets)


if __name__ == "__main__":
    main()
