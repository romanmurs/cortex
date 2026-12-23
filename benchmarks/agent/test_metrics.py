import tempfile
import unittest
from pathlib import Path

from metrics import changes, compare, count, trace_answer, graph_answer
from run import SCHEDULE, TASKS, prompt


class Checks(unittest.TestCase):
    def test_usage_does_not_double_count_cache_or_reasoning(self):
        actual = count(dict(input_tokens=42, cached_input_tokens=37, output_tokens=7,
                            reasoning_output_tokens=3))
        self.assertEqual((49, 5, 12), (actual["total"], actual["fresh_input"], actual["fresh_plus_output"]))
        with self.assertRaises(ValueError):
            count(dict(input_tokens=3, cached_input_tokens=4, output_tokens=1))
        with self.assertRaises(KeyError):
            count(dict(input_tokens=4, output_tokens=1))

    def test_totals_and_paired_differences(self):
        pairs = [(dict(total=40), dict(total=20)), (dict(total=60), dict(total=90))]
        score = compare(pairs, "total")
        self.assertEqual(-10.0, score["saved_pct"])
        self.assertEqual(1, score["wins"])
        self.assertEqual(-5, score["median_saved"])
        self.assertIsNone(compare([(dict(total=0), dict(total=2))], "total")["saved_pct"])

    def test_exact_answer_needs_both_symbols(self):
        task = TASKS["rw1"]
        self.assertTrue(trace_answer(task, '{"production":"ArticleFavoriteApi.unfavoriteArticle",'
                                     '"test":"ArticleFavoriteApiTest.should_unfavorite_an_article_success"}'))
        self.assertFalse(trace_answer(task, '{"production":"ArticleFavoriteApi.unfavoriteArticle"}'))
        self.assertFalse(trace_answer(task, 'unfavoriteArticle'))

    def test_graph_requires_complete_set(self):
        task = {"methods": ["One.a", "Two.b"]}
        self.assertTrue(graph_answer(task, '{"methods":["Two.b","One.a"]}'))
        self.assertFalse(graph_answer(task, '{"methods":["Two.b"]}'))
        self.assertFalse(graph_answer(task, '{"methods":["Two.b","One.a","One.a"]}'))

    def test_change_boundary(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = Path(tmp) / "base"
            b = Path(tmp) / "new"
            a.mkdir()
            b.mkdir()
            (a / "A.java").write_text("class A {}")
            (b / "A.java").write_text("class B {}")
            (b / "B.java").write_text("class B {}")
            self.assertEqual(["A.java", "B.java"], changes(a, b))
            (b / "link").symlink_to(a)
            with self.assertRaises(ValueError):
                changes(a, b)

    def test_counterbalance_and_no_oracle_in_user_prompt(self):
        for project in {t["project"] for t in TASKS.values()}:
            for kind in ("trace", "edit"):
                orders = [first for key, first in SCHEDULE if TASKS[key]["project"] == project
                          and TASKS[key]["kind"] == kind]
                self.assertEqual(["baseline", "cortex"], sorted(orders))
        for task in TASKS.values():
            for mode in ("baseline", "cortex"):
                text = prompt(task, mode)
                for answer in task["production"] + task["tests"]:
                    self.assertNotIn(answer, text)
                self.assertIn(task["prompt"], text)


if __name__ == "__main__":
    unittest.main()
