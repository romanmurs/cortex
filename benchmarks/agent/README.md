# Paired coding-agent benchmark

Compare a Codex session with ordinary repository tools to one that starts with Cortex over MCP. This is a measurement of a specific workflow. In particular, it does not measure how often a model would voluntarily choose Cortex.

**Primary pilot.** Twelve author-written tasks in Russian on three pinned public Spring codebases. Six require both a production method and its existing regression test. Six require a one-file change judged with independent behavioral checks. The exact questions, accepted answers and edit targets are in [RealWorld](realworld.json), [Petclinic](petclinic.json) and [Petclinic REST](rest.json).

**Exploratory follow-up.** Four [additional questions](graph.json) require a full set of methods from an HTTP route or an impact analysis. This series was defined after the primary pilot had started because the agent favored symbol search. It has a separate plan, score table and interpretation. Do not mix it into the original sample.

[Measured pilot results](results/README.md) · [Primary CSV](results/runs.csv) · [Graph CSV](results/graph/runs.csv)

## Protocol

1. [prepare.py](prepare.py) exports only Java files from `src/main/java` and `src/test/java` at the [pinned revisions](projects.json). It verifies the [source manifest](sources.json). No third-party builds run. Record one full hybrid index per repository, including model initialization. All three are partial because no dependency classpaths were supplied.
2. [run.py](run.py) freezes the primary task set, prompts, order, model and time limit before launching trials. Task files, answer keys, previous output, Git metadata and future revisions are absent from the agent's working copy. A fresh copy of the input is made for **every** session. The MCP server reads the original frozen snapshot so its index remains valid during a one-file edit. It cannot see unindexed changes. Source copying and scoring are outside the timer.
3. All sessions run sequentially. Two runs of each task are adjacent, using the same model, effort, isolated session options, language and time limit. In every project and task category, baseline runs first once and Cortex runs first once. Codex is told to use only the current source tree. There is no web search, memory, subagent or test execution by the evaluated agent. The shell sandbox is read-only for investigations and workspace-write for edits. This is a trusted local experiment, not a hermetic filesystem jail.
4. The baseline uses normal search and file reads. The treatment adds one MCP server, requires a Cortex lookup and keeps local tools available. Each trial starts a fresh CLI process, which includes the MCP startup overhead in the treatment. A separate [graph driver](graph_run.py) requires `get_task_context` for a known route or `get_impact` for reverse references.
5. [score.py](score.py) checks one completion per session, distinct thread IDs, matching usage events, consistent snapshots and actual file changes. The `protocol_ok` field tracks successful snapshot-matched tool use in addition to the task result. A recorded failure stays in the dataset. Missing telemetry stops the comparison. Fix infrastructure issues in a fresh experiment rather than selecting faster retries.

## Grading

- A trace passes when both exact `Class.method` strings are present in the two required JSON fields, and the source tree is unchanged. The graph series requires an exact unordered list without duplicate or extra methods.
- An edit passes if the only file changed is the intended production file and its behavioral probe passes. Edit answers are logged for audit. They do not determine the verdict.
- [RealWorld](realworld.py) checks slug normalization under multiple locales and pagination limits. [Petclinic](petclinic.py) checks the formatter and Unicode validation. [Petclinic REST](rest.py) checks pet lookup and null-safe sorting. The probes compile selected code using `javac -proc:none` with small stand-ins. They cover specified examples and boundary cases. They cannot certify framework wiring, persistence, full project compilation or all regressions.
- A preflight check confirmed that each original implementation fails its corresponding behavioral probe and that a separate reference implementation passes.

## Read the numbers

`seconds` measures monotonic elapsed time from process launch through CLI exit. `turn_seconds` ends at the completed turn event. `test_seen_s` records the first completed shell or MCP output containing the expected test method name. That may be a search result. It cannot demonstrate that the test was opened or understood.

`total = input_tokens + output_tokens` uses provider-reported counters. Cached input is a subset of input. Reasoning tokens are already part of output. `fresh_plus_output = input_tokens − cached_input_tokens + output_tokens` is a second view, not a monetary cost. The model may process repeated instructions and context across several tool rounds. The totals cover the complete agent session. They do not measure only the tokens occupied by source code or MCP payloads. `mcp_text_bytes` measures the UTF-8 length of MCP text content only.

For any metric, `saved_pct = 100 × (sum(baseline) − sum(cortex)) / sum(baseline)`. Negative savings mean more usage. The HTML report displays the change in usage, with the opposite sign. Report warm session totals and add the three measured index builds once for a first-use scenario. Measurements exclude model download, CLI installation, experiment preparation and external grading.

## Reproduce

Requires Python 3.12+, Git, JDK 21, the Cortex CLI with a local model, and a signed-in Codex CLI supporting the flags and model recorded in [run.py](run.py). Run from the Cortex checkout after the [quick start](../../docs/usage.md#build-and-index). Runs use your account quota. The commands below start 24 model sessions for the main pilot and optionally 8 for the follow-up. The local work directory contains raw agent output and copies of upstream code. Keep it outside version control and outside the input trees.

```sh
bench=benchmarks/agent
work=$(mktemp -d)
cli="$PWD/launcher/build/install/cortex/bin/cortex"
export CORTEX_MODEL="$HOME/.cache/cortex/models/e5-small"
python3 -m unittest discover -s "$bench" -p 'test_*.py'
python3 "$bench/prepare.py" "$work" "$cli"
python3 "$bench/run.py" "$work" "$cli"
python3 "$bench/score.py" "$work"
```

The last command shows diffs. Review them before executing candidate code. Run the grading step in a separate sandbox without network access or private files. A temporary directory alone does not provide isolation.

```sh
python3 "$bench/score.py" "$work" --grade "$work/results"
python3 "$bench/graph_run.py" "$work" "$cli"
python3 "$bench/score.py" "$work" --grade "$work/results/graph" --graph
python3 "$bench/report.py" "$work/results" "$work/report.html"
```

The published CSVs contain aggregated counters per session, the final identifier answer, output tree hashes, the tool names and grading outcome. Private CLI event logs, credentials, upstream source trees and generated edits are excluded. The graph commands can be omitted to generate a report for the primary series alone.

## Limits

There is one observation per task and condition. The questions were written from the pinned snapshots rather than sampled from issue trackers. Two projects share a domain. Source files are small enough for ordinary text search. Hosted model latency, caching, network conditions, MCP startup and response size can all affect the result. A single paired pilot does not identify their individual causal effects or predict performance on large monorepos, long-lived agents or new models.
