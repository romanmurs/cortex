"""Measure Russian top-five hits on a local Java source tree. No build or network."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BIN = Path(os.environ.get("CORTEX_BIN", ROOT / "launcher/build/install/cortex/bin/cortex")).resolve()
CASES = [
    ("Регистрация нового владельца питомца",
     ["POST /owners/new", "OwnerController.processCreationForm"]),
    ("Поиск владельцев по фамилии",
     ["GET /owners", "OwnerController.processFindForm", "OwnerRepository.findByLastNameStartingWith"]),
    ("Добавление визита к ветеринару",
     ["POST /owners/{ownerId}/pets/{petId}/visits/new", "VisitController.processNewVisitForm",
      "Pet.addVisit", "Owner.addVisit"]),
]


def run(root, home):
    def cli(*args):
        return json.loads(subprocess.check_output(
            [str(BIN), *args, "--root", root, "--home", home, "--format", "json"],
            encoding="utf-8", timeout=180
        ))

    status = cli("index")
    assert status["searchMode"] == "hybrid", status
    print({k: status[k] for k in (
        "sourceCount", "nodeCount", "edgeCount", "vectors", "completeness", "diagnosticCount"
    )})
    for mode in ["lexical", "hybrid"]:
        hits = 0
        for query, accepted in CASES:
            flags = ["--lexical"] if mode == "lexical" else []
            results = cli("search", query, "--limit", "5", *flags)
            assert results["searchMode"] == mode and results["snapshotId"] == status["snapshotId"]
            names = [m["node"]["name"] for m in results["matches"]]
            rank = next((i for i, name in enumerate(names, 1)
                         if name.partition("(")[0] in accepted), None)
            hits += rank is not None
            print(f"{mode} / {query} / {rank or 'miss'}", names)
        print(f"{mode} / top five / {hits} of {len(CASES)}")
    graph = cli("context", "--route", "GET /owners", "--verify-inputs", "--max-bytes", "65536")
    assert graph["freshness"] == "verified"
    print("GET /owners", [n["name"] for n in graph["nodes"] if "Owner" in n["name"]])


if __name__ == "__main__":
    if len(sys.argv) != 2 or not os.environ.get("CORTEX_MODEL"):
        sys.exit("Set CORTEX_MODEL and run python3 benchmarks/petclinic.py <petclinic-root>.")
    with tempfile.TemporaryDirectory() as directory:
        run(str(Path(sys.argv[1]).resolve()), directory)
