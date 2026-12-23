# Cortex 0.3 paired study

**Decision question** — does the combination of a persistent local server, test ranking and adaptive context save enough time and tokens to justify asking an agent to start with Cortex? See the [outcome](results/README.md).

The timed trial used [`0.3.0-alpha.1`](https://github.com/romanmurs/cortex/tree/e3c2d3bde29dd5427c7dbe72fa94c00ae15a510a). To rerun that version, build the CLI from that commit and use the benchmark scripts on `main`. The subsequent `0.3.0-alpha.2` build matches whole intent words to avoid interpreting `suffix` as `fix`, prevents overlapping CLI index publication and queues connections when 16 sessions are active. All reported agent timings belong to the frozen build.

## Primary criterion

Before launching any sessions, [trial.py](trial.py) records three simultaneous requirements in `experiment.json`. Across all six new tasks, the Cortex side must use at most 70% of the control's total tokens, finish in less aggregate session time and pass at least as many checks. The time criterion assumes an existing index and a running daemon. The report also shows first-use costs. This threshold is a product decision, not a significance test. The other 24 tasks are separate regression checks.

| Series | Pairs | What a correct result requires |
| --- | ---: | --- |
| New multi-file tasks | 6 | Exactly the three expected production files modified and independent behavioral checks passed |
| Repeat | 12 | Identify a method and a test or make a localized edit |
| Large | 8 | Repeat the Spring Batch and Kafka lookup and edit tasks |
| Graph | 4 | Identify the full requested method set without editing |

The [0.2 protocol](../resolve/README.md) defines the older tasks, usage counters and isolated probes. All 24 control tasks are rerun in both conditions with their original instructions. There is one observation per task per condition. This compares the complete workflow. It cannot isolate how much each individual feature contributes.

## New changes

| ID | Project | Behavior under test |
| --- | --- | --- |
| [mk1](mk.json) | Spring Kafka | Reverse cleanup and rollback of nested interceptor setup, including suppressed failures |
| [mk2](mk.json) | Spring Kafka | Key and value charset selection across serializer, parser and combined Serde |
| [mb1](mb.json) | Spring Batch | Rename a typed job parameter in individual, immutable and builder APIs without corrupting snapshots |
| [mb2](mb.json) | Spring Batch | Bounded batch reads, delegation and exclusion against competing reads or state updates |
| [mr1](mr.json) | Spring RealWorld | Consistent page limits, overflow handling and cursor lookahead |
| [mr2](mr.json) | Spring RealWorld | Locale-independent tag normalization, deduplication and stable article tag order |

Each task describes the behavior and API in Russian without giving the three target paths. The original snapshots fail the new probes. The evaluator checks the actual changed paths, independently of the agent's final file list. The [Kafka](mk.py), [Batch](mb.py) and [RealWorld](mr.py) probes compile reviewed Java in a temporary directory, disable annotation processing and use small dependency substitutes. RealWorld includes a small stand-in for generated Lombok accessors. Timed concurrency checks in Batch exercise specific interleavings. These checks do not prove concurrency correctness or replace full project builds.

## Execution

Export standard main and test Java source trees at [fixed revisions](../resolve/projects.json). The [preparation script](../resolve/prepare.py) validates their [hashes](../resolve/sources.json), builds one hybrid index per project and records setup times. The source-only indexes have partial type information. There are no upstream builds, project histories or task files in the agent's working directories.

Run the paired schedule in the order multi, repeat, large, graph. Control runs first on three new tasks, Cortex first on the other three. All sessions run sequentially. Every session has its own Java source copy and Codex process. There is no session memory, web search, additional agent or build step in the prompt. Agents can use local search and source reads in both conditions. They have write access to their workspaces for edits. This is a trusted local benchmark with the CLI sandbox, not full filesystem isolation.

The Cortex side starts with a `resolve_task` call. New tasks request `focus=multi` and `includeTests=false`. Automatic focus selection is available to the 24 earlier tasks. A separate daemon for each workspace retains the model and snapshot. Each daemon is warmed using one generic `service` request independent of the test cases. The elapsed time to start, bind, connect, warm and verify readiness is recorded in `daemon.json`. No target response cache is primed.

The MCP server reads the original frozen sources. Input verification therefore refers to the pre-edit snapshot. A session must inspect its local edited files separately. The benchmark excludes reindexing after edits. For development on a single live working copy the server can reject stale inputs and accept a freshly published index on the next call.

The [session driver](../agent/run.py) captures process start to exit, tool calls and raw `turn.completed` usage including cache reads. Indexing and warmup are recorded separately. Grading occurs outside the timed interval. Each pair allows at most one full retry for missing session telemetry or process failure. The runner stops on an unexpected MCP server or lexical fallback. Incorrect solutions never trigger retries. Absence of a successful tool call remains visible in results.

## Metrics

- Total tokens are input plus output. Cached input is a subset of input. Reasoning tokens are already part of output. Uncached input plus output is reported separately. Neither counter is a dollar cost.
- Positive `saved_pct` in the summary JSON indicates a reduction. The report shows the change in usage, with the opposite sign. Totals include unsuccessful solutions. A filter for both-correct pairs is available.
- `target_files_hit` counts distinct target paths in the first successful return's entry location or source excerpts. It excludes paths seen only in links and alternative suggestions. Some requested methods do not yet exist in the original code, so method hits are unsuitable for these tasks.
- `resolver_seconds` is elapsed session time at the tool response. It includes preceding model and CLI work. It should not be read as isolated server latency.
- `protocol_ok` checks successful verified hybrid lookup in the Cortex condition and no MCP use in the control. `resolve_first` records the order of the first observed command, file edit or MCP call. `requested_flags` also checks the chosen focus for multi-file tasks.

## Reproduction

Follow the [quick start](../../docs/usage.md#build-and-index) using JDK 21, the local E5 model, Python 3.12+, Git and a signed-in Codex CLI supporting the recorded flags and model. This experiment needs Unix domain sockets, enough memory for five Java processes and quota for 60 agent sessions. Run these commands from the Cortex checkout. Keep private logs and source trees outside version control.

```sh
work=$(mktemp -d)
cli="$PWD/launcher/build/install/cortex/bin/cortex"
export CORTEX_MODEL="$HOME/.cache/cortex/models/e5-small"
python3 -B -m unittest discover -s benchmarks/v3
python3 -B benchmarks/resolve/prepare.py "$work" "$cli"
python3 -B benchmarks/v3/trial.py "$work" "$cli" --preflight
python3 -B benchmarks/v3/trial.py "$work" "$cli"
python3 -B benchmarks/v3/grade.py "$work"
```

The optional preflight starts and stops the daemons without running an agent. Inspect the diffs from the final command. Run the grading step only on reviewed changes in a sandbox without secrets or network access. Leave Python assertions enabled. Use a fresh results directory.

```sh
python3 -B benchmarks/v3/grade.py "$work" --grade "$work/results"
python3 -B benchmarks/v3/report.py "$work/results" "$work/comparison.html"
```

[grade.py](grade.py) audits unique sessions, source and prompt hashes, file changes and raw usage events. The generated HTML reads the four series and daemon timings at generation time. It can be opened locally without a server.

## Controlled query replay

Replay [24 fixed requests](queries.json) against five pinned Java projects without private logs, an agent or a Codex account. Use JDK 21, Git, Python 3.12+ and a POSIX shell. From the repository root, run the following commands. The first run downloads build dependencies, the [E5 model](../../semantic/README.md) and project sources.

```sh
./gradlew :launcher:installDist
sh semantic/install-model.sh
export CORTEX_MODEL="$HOME/.cache/cortex/models/e5-small"
cli="$PWD/launcher/build/install/cortex/bin/cortex"
work=$(mktemp -d)
python3 -B benchmarks/resolve/prepare.py "$work" "$cli"
python3 -B benchmarks/v3/fixed_queries.py "$work" "$cli" "$work/replay.csv"
diff -u benchmarks/v3/results/fixed-queries-alpha2.csv "$work/replay.csv"
```

[The replay script](fixed_queries.py) reads the recorded `v2_*` columns from the [original CSV](results/fixed-queries.csv) and computes `v3_*` from live MCP responses. Preparation checks source hashes. The replay compares source fingerprints and model IDs with the 0.2 records and requires verified hybrid responses. Leave Python assertions enabled. To repeat the local queries, reuse the prepared directory and run the last two commands again.

Each request is the first successful tool call from the corresponding 0.2 session. With a private 0.2 trial directory, this alternate invocation also recomputes the baseline metrics from the captured responses.

```sh
python3 -B benchmarks/v3/fixed_queries.py "$previous_work" "$work" "$cli" "$work/replay.csv"
```

These known regression cases measure exact test names, method excerpts and compact UTF-8 bytes. Agent time and token usage require the separate paired trial above.
