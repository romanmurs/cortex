"""Pure functions for scoring and paired summaries."""
import json
from statistics import median


def count(usage):
    inputs = usage["input_tokens"]
    cached = usage["cached_input_tokens"]
    outputs = usage["output_tokens"]
    if not 0 <= cached <= inputs or not 0 <= usage.get("reasoning_output_tokens", 0) <= outputs:
        raise ValueError(f"Invalid usage counters {usage}")
    return dict(total=inputs + outputs, fresh_input=inputs - cached,
                fresh_plus_output=inputs - cached + outputs)


def compare(pairs, field):
    differences = [a[field] - b[field] for a, b in pairs]
    a = sum(x[field] for x, _ in pairs)
    b = sum(x[field] for _, x in pairs)
    return dict(baseline=round(a, 4), cortex=round(b, 4), saved=round(a - b, 4),
                saved_pct=round(100 * (a - b) / a, 3) if a else None,
                wins=sum(d > 0 for d in differences), ties=differences.count(0),
                median_saved=round(median(differences), 4) if pairs else None)


def trace_answer(task, text):
    try:
        answer = json.loads(text)
    except (ValueError, TypeError):
        return False
    return (isinstance(answer, dict) and answer.get("production") in task["production"]
            and answer.get("test") in task["tests"])


def changes(original, result):
    def files(p):
        items = {}
        for file in p.rglob("*"):
            if file.is_symlink():
                raise ValueError("Unexpected symlink")
            if file.is_file():
                items[file.relative_to(p).as_posix()] = file.read_bytes()
        return items
    a, b = files(original), files(result)
    return sorted(k for k in a.keys() | b.keys() if a.get(k) != b.get(k))


def graph_answer(task, text):
    try:
        answer = json.loads(text)
    except (ValueError, TypeError):
        return False
    methods = answer.get("methods") if isinstance(answer, dict) else None
    return (isinstance(methods, list) and all(isinstance(s, str) for s in methods)
            and sorted(methods) == sorted(task["methods"]))
