"""Paired, sequential Codex runs. Never execute a candidate patch in this driver."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import threading
import time

from prepare import HERE, digest

SUITES = ["realworld", "petclinic", "rest"]
TASKS = {t["id"]: t for name in SUITES for t in json.loads((HERE / f"{name}.json").read_text())}
# Per project and per kind, one regular-first and one Cortex-first pair.
SCHEDULE = [
    ("rw1", "baseline"), ("pc4", "cortex"), ("rest2", "cortex"), ("rw3", "baseline"),
    ("pc2", "baseline"), ("rest4", "cortex"), ("rw2", "cortex"), ("pc3", "baseline"),
    ("rest1", "baseline"), ("rw4", "cortex"), ("pc1", "cortex"), ("rest3", "baseline")
]
assert sorted(t for t, _ in SCHEDULE) == sorted(TASKS)
LIMIT = 120
MODEL = "gpt-6.2-sol"
COMMON = [
    "codex", "exec", "--ephemeral", "--ignore-user-config", "--no-read-memories",
    "--no-subagents", "--web-search", "disabled", "--skip-git-repo-check",
    "--effort", "low", "--model", MODEL, "--json", "--color", "never"
]

INSTRUCTIONS = """Выполни одну задачу в текущей копии публичного Java-проекта.
Работай только с src/ из текущей папки. Вне неё ничего не читай и не изменяй.
Не обращайся в сеть, не используй историю, другие проекты или агентов. Доступны
только Java-исходники. Не запускай сборку, тесты или проект. Внешняя проверка
выполняется отдельно. Экономно выбирай фрагменты кода. Не выводи отчёт о ходе работы.
"""
MODES = {
    "baseline": "Для навигации используй обычные локальные средства поиска и чтения исходников.",
    "cortex": ("Для навигации начни с поиска search_symbols или get_task_context через MCP cortex "
               "по этому же снимку. Ограничивай выдачу. Дальше используй также обычные "
               "локальные средства поиска и чтения исходников.")
}
RETURN = {
    "trace": ('Ничего не меняй. Проверь оба метода по коду. Итог строго одной строкой JSON '
              '{"production":"Class.method","test":"ClassTest.testMethod"} без пакетов и скобок.'),
    "edit": ('Внеси минимальную правку ровно в один существующий файл src/main/java, '
             'сохрани сигнатуры и остальное поведение. Не добавляй файлов. '
             'Итог строго одной строкой JSON {"production":"Class.method"} с именем изменённого метода.')
}


def prompt(task, mode):
    return "\n\n".join([INSTRUCTIONS, MODES[mode], task["prompt"], RETURN[task["kind"]]])


def save(path, obj):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(obj, indent=2, ensure_ascii=False) + "\n")
    tmp.replace(path)


def frozen_plan():
    data = {"model": MODEL, "effort": "low", "timeout": LIMIT, "schedule": SCHEDULE,
            "tasks": TASKS, "instructions": INSTRUCTIONS, "modes": MODES, "return": RETURN,
            "codex": subprocess.check_output(["codex", "--version"], text=True).strip()}
    return json.loads(json.dumps(data))


def run_one(work, cli, task, mode, first, indexes, message=None, model_dir=None, socket_path=None):
    name = task["id"] + "-" + mode
    out = work / "runs" / name
    if (out / "record.json").exists():
        return
    original = work / "inputs" / task["project"]
    snapshot = indexes[task["project"]]
    if digest(original) != snapshot["source_sha256"]:
        raise RuntimeError("Inputs changed")
    root = out / "repo"
    shutil.copytree(original, root)
    args = COMMON + ["-s", "workspace-write" if task["kind"] in ("edit", "multi") else "read-only"]
    if mode == "cortex":
        values = ["serve", "--stdio", "--root", str(original), "--home", str(work / "cache")]
        if socket_path is not None:
            values = ["connect", "--socket", str(socket_path)]
        elif model_dir is not None:
            values.extend(["--model", str(model_dir)])
        spec = "command=" + json.dumps(str(cli)) + ",args=" + json.dumps(values)
        args += ["-c", "mcp_servers.cortex={" + spec + ",startup_timeout_sec=25}"]
    message = message or prompt(task, mode)
    args.append(message)
    record = dict(id=task["id"], project=task["project"], kind=task["kind"], mode=mode,
                  first=first, model=MODEL, prompt_sha256=hashlib.sha256(message.encode()).hexdigest(),
                  start=datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
                  commands=0, mcp=[], answer="", usage=None, timed_out=False, completed=False,
                  test_seen_s=None, external_calls=0)
    print("START", name, record["start"], flush=True)
    with (out / "events.jsonl").open("wb") as raw, (out / "stderr.log").open("wb") as err:
        started = time.monotonic()
        proc = subprocess.Popen(args, cwd=root, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=err, start_new_session=True)

        def stop():
            if proc.poll() is None:
                record["timed_out"] = True
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass

        timer = threading.Timer(LIMIT, stop)
        timer.start()
        try:
            for line in proc.stdout:
                elapsed = round(time.monotonic() - started, 3)
                raw.write(line)
                raw.flush()
                try:
                    e = json.loads(line)
                except ValueError:
                    continue
                if e["type"] == "turn.completed":
                    record["usage"] = e.get("usage")
                    record["completed"] = True
                    record["turn_seconds"] = elapsed
                if e["type"] != "item.completed":
                    continue
                item = e["item"]
                kind = item["type"]
                if kind == "command_execution":
                    record["commands"] += 1
                elif kind == "mcp_tool_call":
                    if item.get("server") != "cortex":
                        record["external_calls"] += 1
                    data = (item.get("result") or {}).get("structured_content") or {}
                    record["mcp"].append(dict(tool=item.get("tool"), seconds=elapsed,
                        ok=item.get("status") == "completed" and not item.get("error")
                        and data.get("snapshotId") == snapshot["snapshotId"],
                        mode=data.get("searchMode"), error=data.get("error")))
                elif kind == "agent_message" and item.get("phase") != "commentary":
                    record["answer"] = item.get("text", "")
                if record["test_seen_s"] is None and kind in ("command_execution", "mcp_tool_call"):
                    content = item.get("aggregated_output") or json.dumps(item.get("result") or {})
                    if any(target.split(".")[-1] in content for target in task["tests"]):
                        record["test_seen_s"] = elapsed
            record["exit"] = proc.wait()
            record["seconds"] = round(time.monotonic() - started, 3)
        finally:
            timer.cancel()
            stop()
    if digest(original) != snapshot["source_sha256"]:
        raise RuntimeError("Snapshot changed")
    save(out / "record.json", record)
    print("END", name, record["seconds"], record["usage"], len(record["mcp"]), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    parser.add_argument("--through", type=int, default=len(SCHEDULE))
    args = parser.parse_args()
    work = args.work.resolve()
    plan = frozen_plan()
    frozen = work / "plan.json"
    if frozen.exists():
        if json.loads(frozen.read_text()) != plan:
            raise RuntimeError("Plan changed. Use a new directory.")
    else:
        save(frozen, plan)
    indexes = json.loads((work / "indexes.json").read_text())
    for key, first in SCHEDULE[:args.through]:
        for mode in [first, "baseline" if first == "cortex" else "cortex"]:
            run_one(work, args.cli.resolve(), TASKS[key], mode, first, indexes)
            record = json.loads((work / "runs" / f"{key}-{mode}" / "record.json").read_text())
            if not record["completed"] and not record["timed_out"]:
                raise RuntimeError(f"Session failed on {key}-{mode}. Inspect private logs.")
            if record["external_calls"]:
                raise RuntimeError("Unexpected MCP tool")


if __name__ == "__main__":
    main()
