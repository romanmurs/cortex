"""Separate, exploratory graph suite. Keep its results separate from the primary pilot."""
import argparse
import json
from pathlib import Path
import subprocess

from prepare import HERE
from run import INSTRUCTIONS, LIMIT, MODEL, MODES, run_one, save

GRAPH = json.loads((HERE / "graph.json").read_text())
IN_GRAPH = {
    "get_task_context": ("Для навигации начни с вызова get_task_context через MCP cortex "
                         "с известным HTTP-маршрутом. Затем можешь читать и искать локальные исходники."),
    "get_impact": ("Для навигации используй search_symbols и затем get_impact через MCP cortex "
                   "для заданного метода. Затем можешь читать и искать локальные исходники.")
}
END = ('Ничего не меняй. Ответ строго одной строкой JSON {"methods":["Class.method","Other.method"]}. '
       'Укажи все требуемые методы без пакетов и скобок, в произвольном порядке, без лишних методов.')


def request(t, mode):
    hint = MODES["baseline"] if mode == "baseline" else IN_GRAPH[t["tool"]]
    return "\n\n".join([INSTRUCTIONS, hint, t["prompt"], END])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    args = parser.parse_args()
    work = args.work.resolve()
    indexes = json.loads((work / "indexes.json").read_text())
    plan = dict(tasks=GRAPH, model=MODEL, effort="low", timeout=LIMIT,
                codex=subprocess.check_output(["codex", "--version"], text=True).strip(),
                messages={t["id"]: [request(t, m) for m in ("baseline", "cortex")] for t in GRAPH})
    frozen = work / "graph-plan.json"
    if frozen.exists():
        if json.loads(frozen.read_text()) != plan:
            raise RuntimeError("Graph plan changed")
    else:
        save(frozen, plan)
    for task in GRAPH:
        first = task["first"]
        for mode in [first, "baseline" if first == "cortex" else "cortex"]:
            run_one(work, args.cli.resolve(), task, mode, first, indexes, request(task, mode))


if __name__ == "__main__":
    main()
