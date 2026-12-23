import json
from pathlib import Path
import tempfile
import unittest

from experiment import HERE, SERIES, LARGE, message
from graph_run import request
from run import prompt
from evaluate import resolver_info


class ProtocolTest(unittest.TestCase):
    def test_baselines_reuse_original_instructions(self):
        for t in SERIES["repeat"][0].values():
            self.assertEqual(prompt(t, "baseline"), message(t, "baseline"))
        for t in SERIES["graph"][0].values():
            self.assertEqual(request(t, "baseline"), message(t, "baseline"))

    def test_no_answer_key_in_agents_question(self):
        for tasks, schedule in SERIES.values():
            self.assertEqual(sorted(tasks), sorted(key for key, _ in schedule))
            for t in tasks.values():
                for mode in ("baseline", "cortex"):
                    text = message(t, mode)
                    self.assertIn(t["prompt"], text)
                    self.assertEqual(mode == "cortex", "resolve_task" in text)
                    for key in ("tests", "production", "methods"):
                        for answer in t.get(key, []):
                            self.assertNotIn(answer, text)

    def test_order_and_snapshot_manifest(self):
        projects = json.loads((HERE / "projects.json").read_text())
        self.assertEqual(set(projects), set(json.loads((HERE / "sources.json").read_text())))
        for tasks, order in SERIES.values():
            if any(t["kind"] == "graph" for t in tasks.values()):
                continue
            for project in {t["project"] for t in tasks.values()}:
                for kind in ("edit", "trace"):
                    sides = [first for key, first in order if tasks[key]["project"] == project
                             and tasks[key]["kind"] == kind]
                    self.assertEqual(["baseline", "cortex"], sorted(sides))
        for t in LARGE.values():
            if t["kind"] == "edit":
                self.assertIn("/src/main/java/", t["file"])

    def test_use_only_verified_matching_response(self):
        with tempfile.TemporaryDirectory() as d:
            folder = Path(d)
            task = dict(production=["A.f"], tests=["ATest.testF"])
            output = {"searchMode":"hybrid", "freshness":"verified", "snapshotId":"ok", "entry":"B.other()",
                      "snippets":[{"name":"A.f(String)"}],
                      "tests":["ATest.testF() @ src/test/java/ATest.java:5 [name match]"]}
            event = {"type":"item.completed", "item":{"type":"mcp_tool_call","server":"cortex",
                     "tool":"resolve_task","status":"completed","result":{"structured_content":output}}}
            (folder / "record.json").write_text('{"mcp":[]}')
            (folder / "events.jsonl").write_text(json.dumps(event))
            got = resolver_info(folder, task, "cortex", "ok")
            self.assertTrue(got["protocol_ok"])
            self.assertFalse(got["entry_hit"])
            self.assertTrue(got["snippet_hit"])
            self.assertTrue(got["test_list_hit"])
            self.assertFalse(got["test_in_shell"])
            command = {"type":"item.completed", "item":{"type":"command_execution",
                       "aggregated_output":"    void testF() {"}}
            (folder / "events.jsonl").write_text(json.dumps(event) + "\n" + json.dumps(command))
            self.assertTrue(resolver_info(folder, task, "cortex", "ok")["test_in_shell"])
            self.assertFalse(resolver_info(folder,task,"cortex","other")["protocol_ok"])
            output["searchMode"] = "lexical"
            (folder / "events.jsonl").write_text(json.dumps(event))
            with self.assertRaises(ValueError):
                resolver_info(folder, task, "cortex", "ok")
            event["item"]["tool"] = "search_symbols"
            (folder / "events.jsonl").write_text(json.dumps(event))
            self.assertFalse(resolver_info(folder,task,"cortex","ok")["protocol_ok"])


if __name__ == "__main__":
    unittest.main()
