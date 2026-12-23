# Does one Cortex request help a coding agent?

This follow-up compares two ways of completing the same task with Codex. Both sides can search files and read source. One side starts with a request to `resolve_task` through MCP. The measurements include the cost of making this tool available and using it. See [measurements and limitations](results/README.md).

## Design

| Series | Projects | Tasks | Agent sessions |
| --- | --- | ---: | ---: |
| Repeat | RealWorld, Petclinic, Petclinic REST | 6 method and test lookups, 6 edits | 24 |
| Large | Spring Kafka, Spring Batch | 4 method and test lookups, 4 edits | 16 |
| Graph | RealWorld, Petclinic, Petclinic REST | 2 forward and 2 reverse investigations | 8 |

- The first and third series reuse the [original tasks and baseline instructions](../agent/README.md). Both conditions run again. Compare within each pair. The previous pilot is historical context.
- [Spring Kafka](kafka.json) and [Spring Batch](batch.json) each contribute two lookups and two edits. Examples include tracing the transaction suffix pool and changing the multi-line JSON record boundary policy. The tasks were written from real sources. They are synthetic questions and changes, with one observation per task per condition.
- [prepare.py](prepare.py) exports conventional main and test Java source trees from [pinned revisions](projects.json) and checks [content hashes](sources.json). No third-party build files, history, documentation, tests outside those trees or dependency JARs are available. The Spring projects are analyzed without a classpath. Diagnostics and partial resolution are expected.
- [experiment.py](experiment.py) freezes prompts, schedule, model, effort, versions, timeout and index model IDs before the first session. Each pair runs back to back with alternating first condition balanced by project and category for lookup and edit tasks. The agent gets a fresh copy. The read-only MCP process sees the original pre-edit sources and their verified index. Later edits must be inspected through the agent's own files.
- Each fresh Codex process runs with low effort, no user configuration, web search, memory or subagents. The prompts confine work to the exported public sources and prohibit builds. The shell uses read-only access for lookups and workspace-write for edits. This is a trusted local experiment. The CLI sandbox is not a hermetic environment.
- Cortex receives the model path explicitly. A successful response must carry the correct snapshot ID, verified freshness and hybrid search mode. Missing calls, failed lookups, extra tool calls and deviations from the requested order remain visible in the results. An external MCP call or lexical fallback stops the experiment. A CLI failure or missing session telemetry permits one repeat of the entire pair, retaining the incomplete attempt separately. Incorrect solutions never trigger retries.

## Grading and metrics

[Evaluation](evaluate.py) reads raw JSONL in a private directory. It verifies source fingerprints, prompt hashes, unique threads, reported usage and absence of MCP on the baseline. For method and test questions we require both method names and unchanged files. Graph answers require the entire requested method set without duplicates or changes to files. For edits we compare the file set and run separate Java probes on the reviewed submissions. See [Kafka](kafka.py), [Batch](batch.py) and the [original probes](../agent/score.py). The probes check selected behavior using small fixtures. They do not establish that the full libraries compile or all upstream tests pass.

- `seconds` spans launching the CLI through process exit, including MCP startup, calls and model latency. `turn_seconds` ends on the completion event. Indexing, copying sources, grading and downloading dependencies are outside the timer. Index costs appear separately, once per project. The graph series reuses the same three indexes as the repeated tasks.
- `total = input_tokens + output_tokens` uses Codex's `turn.completed` counters. Cached input is a subset of input and reasoning tokens are included in output. `fresh_plus_output = total − cached_input_tokens` gives a separate view of usage without cached reads. Neither is a bill. These counters cover the whole session across tool rounds. The resolver budget only constrains one compact tool result.
- `saved_pct = 100 × (sum(baseline) − sum(cortex)) / sum(baseline)`. Negative savings mean higher consumption. The HTML report displays changes in usage with the opposite sign. Counts of wins and median paired savings complement totals.
- `entry_hit`, `snippet_hit` and `test_list_hit` inspect the **first successful** reply, matching class and method names without signatures. The first two metrics compare against the requested production method. For graph tasks the input route or caller can be outside the expected set. Only snippet overlap and the final full answer are meaningful there. A snippet can be partial. `clipped` reflects any reported omission, including graph limits and filtered JDK calls. `resolver_seconds` is elapsed session time when the response arrived. It includes agent startup and model deliberation.
- `resolve_first` records the first completed observable command, file change or MCP call. `requested_flags` checks the initial call's test, impact and route options. `protocol_ok` checks for a successful verified resolver call on the Cortex side and no MCP calls on the control side.

## Reproduce

Use Python 3.12+, Git, JDK 21, the [built CLI and local model](../../docs/usage.md#build-and-index) and a signed-in Codex CLI supporting the measured model and flags. Run these commands from the Cortex checkout. The experiment consumes Codex quota. Keep the work directory private and outside the checkout. The source archives do not include upstream code, embeddings, agent logs or credentials.

```sh
work=$(mktemp -d)
cli="$PWD/launcher/build/install/cortex/bin/cortex"
export CORTEX_MODEL="$HOME/.cache/cortex/models/e5-small"
python3 -B -m unittest discover -s benchmarks/agent
python3 -B -m unittest discover -s benchmarks/resolve
python3 -B benchmarks/resolve/prepare.py "$work" "$cli"
python3 -B benchmarks/resolve/experiment.py "$work" "$cli" --series large --series repeat --series graph
python3 -B benchmarks/resolve/evaluate.py "$work"
```

Review every candidate diff before compiling or running any submitted code. Grade inside an isolated sandbox without network access or secrets. Keep Python assertions enabled. Use a separate output directory to preserve the published measurements.

```sh
python3 -B benchmarks/resolve/evaluate.py "$work" --grade "$work/results"
python3 -B benchmarks/resolve/report.py "$work/results" "$work/comparison.html"
```

The exploratory field `test_in_shell` checks whether a command's output shows an accepted test method name followed by an opening parenthesis during a lookup task. It does not identify which source the model used to answer.

To isolate local server time, optionally replay the first successful requests after the agent experiment. The script starts one new JVM per project, records initialization through the tool list and then makes two passes over the same requests. It verifies the full structured payload against the original response on each pass. No agent or remote model participates. The second pass is an indication of repeated lookup time under warm conditions. It cannot predict how much faster an agent would run.

```sh
python3 -B benchmarks/resolve/replay.py "$work" "$cli" "$work/results/replay.csv"
```

After replay, run the report command again to include local timings. The offline HTML report reads the three exported summaries and CSV files at generation time. The experiment and grader also accept a single `--series`. The report requires all three.
