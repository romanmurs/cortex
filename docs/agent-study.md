# What did the first lookup save?

In a [Spring Batch task](../benchmarks/v3/mb.json), Codex had to add `ItemReader.readBatch(int maxItems)` and update two synchronized decorators. A competing read had to wait for the entire batch, even when the delegate handled the loop. Cortex identified all three files in its first response. The agent finished seven seconds sooner and used 5,459 extra tokens. This was the only time saving across six new multi-file changes.

Cortex is a local Java source index that coding agents can query through the Model Context Protocol (MCP). Across three iterations, we tested a specific decision. Should an agent start every task with a Cortex lookup?

## From symbol search to one request

The [first pilot](../benchmarks/agent/README.md) covered RealWorld and two versions of Spring Petclinic. Six tasks asked for a production method and its existing regression test. Six required a single-file edit. Each task ran twice in fresh Codex sessions. Both sessions could search and read files. One also had to start its investigation with Cortex.

With Cortex 0.1, the agent issued 12 symbol searches and 11 index status checks. It saved nine shell commands, yet total token usage grew 41.3%. Version 0.2 combined freshness checks, code excerpts, related methods and tests in one `resolve_task` response. On the same tasks, the number of MCP calls fell from 23 to 12. The combined response text still weighed about 43 KB.

We reran both conditions for each version. The table shows totals for the **same 12 tasks**. Each arrow runs from ordinary tools to ordinary tools plus Cortex. Both conditions passed every check.

| Version and raw data | Shell commands | Session time (s) | Input + output tokens |
| --- | ---: | ---: | ---: |
| [0.1](../benchmarks/agent/results/runs.csv) | 34 → 25 | 172.807 → 210.710 | 639,155 → 903,267 |
| [0.2](../benchmarks/resolve/results/repeat/runs.csv) | 35 → 21 | 179.209 → 204.638 | 641,867 → 877,916 |
| [0.3](../benchmarks/v3/results/repeat/runs.csv) | 30 → 20 | 171.435 → 195.164 | 585,320 → 855,263 |

Adding Spring Kafka, Spring Batch and four graph investigations brought the [0.2 workload](../benchmarks/resolve/results/README.md) to 24 pairs. Overall, Cortex sessions took 16.0% longer and used 33.8% more tokens.

## A harder test for 0.3

Version 0.3 kept a local server warm and tailored excerpts to the task. We [set a threshold](../benchmarks/v3/trial.py) before running six new three-file edits. Across the six, we wanted at least 30% fewer total tokens, lower aggregate warm session time and no loss in passes.

The [paired runs](../benchmarks/v3/results/multi/runs.csv) met only the quality requirement. Both sides passed all six checks. Time rose from 200.084 to 214.376 seconds and tokens rose from 454,692 to 632,354 **(+39.1%)**. Counting indexing and server startup once per project brought Cortex time to [299.481 seconds](../benchmarks/v3/results/README.md).

![Time dropped only for synchronized reads. All six changes used more tokens.](assets/multi-file.svg)

First responses covered 15 of 18 target files across tasks through locations or excerpts. Both sides still executed 21 shell commands. For [Kafka charset configuration](../benchmarks/v3/mk.json), Cortex located the serializer, deserializer and combined Serde immediately. Session usage grew from 59,244 to 115,049 tokens. File coverage alone tells us little about how much subsequent work a lookup replaces. These results argue against making the first lookup mandatory.

One narrower result deserves another experiment. In a [replay of 24 fixed queries](../benchmarks/v3/results/fixed-queries.csv) without an agent, the expected test ranked first on eight of ten lookups, up from three in 0.2. Production method excerpt coverage slipped from 17/20 to 16/20. A useful next trial would offer Cortex selectively when the agent needs a regression test and measure which searches it skips.

## Reproduce and interpret the results

From the repository root, rebuild the interactive report (in Russian) offline with Python 3.12+.

```sh
python3 -B benchmarks/v3/report.py benchmarks/v3/results comparison.html
```

To check retrieval without an agent account, [replay the 24 published requests](../benchmarks/v3/README.md#controlled-query-replay) against a local index.

The [full protocol](../benchmarks/v3/README.md) covers pinned sources, prompts, scheduling and grading. Timings use [`0.3.0-alpha.1`](https://github.com/romanmurs/cortex/tree/e3c2d3bde29dd5427c7dbe72fa94c00ae15a510a) for the latest trial and span client launch through exit. Totals include cached input. Excluding cached reads still left a 20.4% increase on the six new tasks. Neither measure estimates a bill.

Each condition ran once per task with `gpt-6.2-sol` at low effort. Caching and model latency can vary. The tasks were written for the study. Source snapshots lacked dependency classpaths, and [isolated Java probes](../benchmarks/v3/mb.py) checked selected behaviors outside the timer. Full project builds remain unverified. Perfect control scores also left no room to measure a quality gain.
