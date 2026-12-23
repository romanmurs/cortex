"""Generate an offline comparison of the four Cortex 0.3 paired benchmark series."""
import argparse
import csv
from importlib.util import module_from_spec, spec_from_file_location
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
RESOLVE = HERE.parent / "resolve"

# Reuse the paired CSV loader and its project, mode, token and revision checks.
spec = spec_from_file_location("resolve_report", RESOLVE / "report.py")
previous = module_from_spec(spec)
spec.loader.exec_module(previous)
TASK_FILES = {
    "multi": tuple(HERE / f"{stem}.json" for stem in ("mk", "mb", "mr")),
    **previous.TASK_FILES,
}


def load(folder, files, projects, daemons):
    series = previous.load_series(folder, files, projects)
    for project, ix in series["indexes"].items():
        ix["daemon"] = previous.number(daemons[project]["seconds"])

    pairs = {pair["task"]["id"]: pair for pair in series["pairs"]}
    with (folder / "runs.csv").open("r", encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            pair = pairs[row["id"]]
            session = pair[row["mode"]]
            session["focus"] = row["focus"]
            if row["mode"] != "cortex":
                continue
            hits = int(row["target_files_hit"] or 0)
            total = int(row["target_files_total"] or 0)
            expected = len(pair["task"]["files"]) if row["kind"] == "multi" else 0
            if total != expected or not 0 <= hits <= total:
                raise ValueError(f"Invalid file coverage for {row['id']}")
            session.update(files_hit=hits, files_total=total)
    return series


def render(folder, target):
    projects = previous.read_json(RESOLVE / "projects.json")
    daemons = previous.read_json(folder / "daemon.json")
    data = {key: load(folder / key, files, projects, daemons)
            for key, files in TASK_FILES.items()}
    encoded = json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    template = (HERE / "comparison.html").read_text(encoding="utf-8")
    page = template.replace("/*DATA*/null", encoded.replace("<", "\\u003c"))
    target.write_text(page, encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results_dir", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    render(args.results_dir, args.destination)
