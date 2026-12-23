"""Offline cross-language and graph checks through the installed CLI and MCP."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BIN = Path(os.environ.get("CORTEX_BIN", ROOT / "launcher/build/install/cortex/bin/cortex")).resolve()
PROJECT = Path(os.environ.get("CORTEX_SAMPLE", ROOT / "samples/orders")).resolve()
ROUTE = "POST /orders/{id}/cancel"
QUERIES = [
    ("Как отменить заказ?", "OrderService.cancel(UUID)"),
    ("Посмотреть историю доставки", "Shipping.deliveryHistory(UUID)"),
    ("Поиск счетов по номеру", "InvoiceLookup.findInvoiceByNumber(String)"),
]


def check_mcp(options, snapshot_id, symbol_id, expected_context, expected_impact, resolved):
    """Use a single server session and compare graph and task tools to CLI results."""
    messages = [
        {"id": 1, "method": "initialize", "params": {
            "protocolVersion": "2025-11-25", "capabilities": {},
            "clientInfo": {"name": "cortex-smoke", "version": "1"}
        }},
        {"method": "notifications/initialized"},
        {"id": 2, "method": "tools/list"},
    ]
    calls = [
        ("index_status", {}),
        ("search_symbols", {"query": QUERIES[0][0], "limit": 5}),
        ("get_task_context", {"route": ROUTE, "verifyInputs": True}),
        ("get_impact", {"symbolId": symbol_id}),
        ("resolve_task", {"task": "cancel order", "route": ROUTE, "verifyInputs": True}),
    ]
    for request_id, (name, args) in enumerate(calls, start=3):
        messages.append({"id": request_id, "method": "tools/call", "params": {
            "name": name, "arguments": dict(args, snapshotId=snapshot_id)
        }})
    stdin = "".join(json.dumps(dict(m, jsonrpc="2.0")) + "\n" for m in messages)
    stdout = subprocess.check_output(
        [str(BIN), "serve", "--stdio", *options], input=stdin, encoding="utf-8", timeout=120
    )
    replies = [json.loads(line) for line in stdout.splitlines()]
    assert [r["id"] for r in replies] == list(range(1, 3 + len(calls))), replies
    assert {t["name"] for t in replies[1]["result"]["tools"]} == {op for op, _ in calls}
    data = []
    for reply in replies[2:]:
        result = reply["result"]
        assert not result["isError"], result
        data.append(result["structuredContent"])
        assert data[-1] == json.loads(result["content"][0]["text"])
    assert data[0]["searchMode"] == "hybrid"
    assert symbol_id in {m["node"]["id"] for m in data[1]["matches"]}
    assert data[2] == expected_context
    assert data[3] == expected_impact
    assert data[4] == resolved
    print("MCP passed all five calls. Graph and task results match the CLI.")


def run(home):
    options = ["--root", str(PROJECT), "--home", home]
    if os.environ.get("CORTEX_SAMPLE_MANIFEST"):
        options += ["--manifest", os.environ["CORTEX_SAMPLE_MANIFEST"]]

    def cli(*args):
        return json.loads(subprocess.check_output(
            [str(BIN), *args, *options, "--format", "json"], encoding="utf-8", timeout=120
        ))

    status = cli("index")
    assert status["searchMode"] == "hybrid" and status["vectors"] > 0, status
    print("Index", status["nodeCount"], "symbols,", status["vectors"], "vectors")
    if os.environ.get("CORTEX_SAMPLE_MANIFEST"):
        assert status["completeness"] == "complete", status

    for question, wanted in QUERIES:
        ranked = cli("search", question, "--limit", "5")["matches"]
        names = [x["node"]["name"] for x in ranked]
        assert wanted in names, names
        rank = names.index(wanted)
        print(f"{question}  #{rank + 1}  {wanted}")
        assert "embedding" in ranked[rank]["signals"]
    lexical = cli("search", "cancel", "--lexical")
    assert lexical["searchMode"] == "lexical" and lexical["matches"]
    assert all("embedding" not in hit["signals"] for hit in lexical["matches"])

    context = cli("context", "--route", ROUTE, "--verify-inputs")
    assert context["freshness"] == "verified"
    names = {node["name"]: node["id"] for node in context["nodes"]}
    service = names["OrderService.cancel(UUID)"]
    assert any("repeatedCancellation" in name for name in names), names
    assert any("findById" in name for name in names), names
    dispatch = [e for e in context["relations"] if e["kind"] == "MAY_DISPATCH_TO"]
    assert len(dispatch) == 2 and all(e["status"] == "CANDIDATE" for e in dispatch), dispatch
    assert all(edge["to"] in context["possible"] for edge in dispatch)
    affected = cli("impact", "--symbol", service)
    assert ROUTE in [n["name"] for n in affected["nodes"]]
    print("Verified route, service, repository, direct test, two candidates and reverse path.")
    resolved = cli("resolve", "cancel order", "--route", ROUTE, "--verify-inputs")
    assert resolved["snapshotId"] == status["snapshotId"] and resolved["freshness"] == "verified"
    assert resolved["entry"] and resolved["snippets"], resolved
    check_mcp(options, status["snapshotId"], service, context, affected, resolved)


if __name__ == "__main__":
    if not os.environ.get("CORTEX_MODEL"):
        sys.exit("Set CORTEX_MODEL to the directory containing model.onnx and tokenizer.json.")
    with tempfile.TemporaryDirectory() as directory:
        run(directory)
