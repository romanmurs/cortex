"""Check first successful resolve_task results using one local MCP process per project."""
import argparse
import csv
import json
import os
from pathlib import Path
import subprocess
from time import perf_counter


def captured(work):
    indexes = json.loads((work / "indexes.json").read_text())
    grouped = {project: [] for project in indexes}
    for path in sorted((work / "runs").glob("*-cortex/record.json")):
        row = json.loads(path.read_text())
        if not row["completed"]:
            raise ValueError(f"{path.parent.name} is incomplete")
        for raw in (path.parent / "events.jsonl").read_text().splitlines():
            event = json.loads(raw)
            item = event.get("item") or {}
            if (event["type"] != "item.completed" or item.get("type") != "mcp_tool_call"
                    or item.get("tool") != "resolve_task" or item.get("server") != "cortex"):
                continue
            data = (item.get("result") or {}).get("structured_content") or {}
            project = row["project"]
            if data.get("snapshotId") == indexes[project]["snapshotId"]:
                grouped[project].append((row["start"], row["id"], item["arguments"], data))
                break
    return {project: sorted(calls) for project, calls in grouped.items() if calls}


def replay(command, calls):
    """Time through the final line, then compare structured results outside the timer."""
    start = perf_counter()
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          text=True, encoding="utf-8") as proc:
        def rpc(number, method, params):
            msg = dict(jsonrpc="2.0", method=method, params=params)
            if number is not None:
                msg["id"] = number
            proc.stdin.write(json.dumps(msg) + "\n")
            proc.stdin.flush()
            if number is not None:
                response = json.loads(proc.stdout.readline())
                if response.get("id") != number or "result" not in response:
                    raise RuntimeError(f"MCP failure in {method}")
                return response["result"]

        try:
            rpc(1, "initialize", dict(protocolVersion="2025-11-25", capabilities={},
                                      clientInfo=dict(name="cortex-replay", version="1")))
            rpc(None, "notifications/initialized", {})
            rpc(2, "tools/list", {})
            setup = perf_counter() - start
            output = []
            for index, (_, key, args, expected) in enumerate(calls + calls):
                t = perf_counter()
                response = rpc(index + 3, "tools/call", dict(name="resolve_task", arguments=args))
                latency = perf_counter() - t
                same = not response["isError"] and response["structuredContent"] == expected
                output.append(dict(id=key, iteration=1 + index // len(calls),
                                   initialization_ms=round(setup * 1000, 2) if index == 0 else "",
                                   call_ms=round(latency * 1000, 2), same_payload=same))
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        if proc.returncode:
            raise RuntimeError(f"Server exited with {proc.returncode}")
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cli", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    work = args.work.resolve()
    model = Path(os.environ["CORTEX_MODEL"]).resolve(strict=True)
    rows = []
    for project, calls in captured(work).items():
        command = [str(args.cli.resolve()), "serve", "--stdio", "--root",
                   str(work / "inputs" / project), "--home", str(work / "cache"),
                   "--model", str(model)]
        rows.extend(dict(project=project, **row) for row in replay(command, calls))
        print(project, len(calls), flush=True)
    if not rows:
        raise ValueError("No matching events")
    with args.output.open("w", encoding="utf-8", newline="") as out:
        writer = csv.DictWriter(out, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    if not all(row["same_payload"] for row in rows):
        raise ValueError("Captured and replayed responses differ")


if __name__ == "__main__":
    main()
