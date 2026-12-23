import json
from pathlib import Path
import tempfile
import unittest

from trial import CRITERIA, SERIES, MULTI, ORDER, previous, message
from grade import passes_gate, resolver_info
from fixed_queries import TASKS, replay_inputs


class TrialTest(unittest.TestCase):
    def test_public_replay_pairs_each_request_with_only_the_02_baseline(self):
        reference, grouped = replay_inputs()
        hashes = json.loads((previous.HERE / "sources.json").read_text())
        self.assertEqual(hashes, {p: ix["source_sha256"] for p, ix in reference.items()})
        self.assertEqual(set(hashes), set(grouped))
        cases = []
        for project, batch in grouped.items():
            for key, args, metrics in batch:
                self.assertEqual(TASKS[key]["project"], project)
                self.assertTrue(args["task"])
                self.assertLessEqual(set(args), {"task", "route", "impact", "includeTests", "maxTokens"})
                self.assertEqual(set(metrics), {"bytes", "method_excerpt", "test_first", "test_list", "test_excerpt"})
                cases.append((key, metrics))
        self.assertCountEqual([key for key, _ in cases], list(TASKS))
        self.assertEqual(87993, sum(m["bytes"] for _, m in cases))
        self.assertEqual(3, sum(m["test_first"] or 0 for _, m in cases))

    def test_schedule_and_message_reuse(self):
        for suite, (tasks, order) in SERIES.items():
            self.assertEqual(sorted(tasks), sorted(key for key, _ in order))
            for task in tasks.values():
                for mode in ("cortex", "baseline"):
                    text = message(task, mode)
                    if suite != "multi":
                        self.assertEqual(previous.message(task, mode), text)
                        continue
                    self.assertIn(task["prompt"], text)
                    self.assertEqual(mode == "cortex", "focus=multi" in text)
                    self.assertEqual(3, len(set(task["files"])))
                    for name in task["files"]:
                        self.assertNotIn(name, text)
                        self.assertIn("src/main/java/", name)
                        self.assertFalse(Path(name).is_absolute())
                        self.assertNotIn("..", Path(name).parts)
        for project in {task["project"] for task in MULTI.values()}:
            first = sorted(m for k, m in ORDER if MULTI[k]["project"] == project)
            self.assertEqual(first, ["baseline", "cortex"])

    def test_gate_requires_all_three_conditions(self):
        def check(total, seconds, passed):
            return passes_gate({"total": {"baseline": 100, "cortex": total},
                                "seconds": {"baseline": 100, "cortex": seconds},
                                "passed": [6, passed]}, CRITERIA)
        self.assertTrue(passes_gate({"total": {"baseline": 90, "cortex": 63},
                                     "seconds": {"baseline": 2, "cortex": 1},
                                     "passed": [6, 6]}, CRITERIA))
        self.assertTrue(check(70, 99, 6))
        self.assertFalse(check(71, 80, 6))
        self.assertFalse(check(40, 100, 6))
        self.assertFalse(check(10, 10, 5))

    def test_unique_target_files_in_first_response(self):
        with tempfile.TemporaryDirectory() as name:
            folder = Path(name)
            task = dict(kind="multi", files=["one", "two", "three"])
            data = dict(snapshotId="ok", freshness="verified", searchMode="hybrid",
                        focus="multi", entry="A.go()", location="one:1",
                        snippets=[dict(name="A.go()", path="one"), dict(name="B.go()", path="two")],
                        alternatives=["C @ three:2"])
            item = dict(type="mcp_tool_call", tool="resolve_task", server="cortex",
                        status="completed", result=dict(structured_content=data))
            (folder / "record.json").write_text('{"mcp":[]}')
            (folder / "events.jsonl").write_text(json.dumps(dict(type="item.completed", item=item)))
            row = resolver_info(folder, task, "cortex", "ok", adaptive=True)
            self.assertEqual((row["target_files_hit"], row["target_files_total"]), (2, 3))
            self.assertEqual(row["focus"], "multi")


if __name__ == "__main__":
    unittest.main()
