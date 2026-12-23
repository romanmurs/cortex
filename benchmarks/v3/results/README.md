# Cortex 0.3 · Paired agent results

**The measured workflow missed its target.** The six new three-file tasks produced no overall savings. All checks passed with or without Cortex. The larger regression suite also failed to show an overall time or total token advantage. These results do not support requiring Cortex at the start of every task. A narrower test-navigation use case merits separate consideration.

Each arrow goes from ordinary tools to ordinary tools plus Cortex. Session time includes starting the client and interacting with the prepared server. All changes below are ratios of sums. See the [design, criteria and reproduction instructions](../README.md).

## Primary result

The six new tasks all involved three existing source files. Both agents passed all six checks. Cortex took 7.1% longer, with 39.1% more total tokens and 20.4% more uncached input plus output. No pair used fewer tokens by either definition. Only the synchronized batch reader task finished faster. The [frozen criteria](../trial.py) required at least 30% total-token savings, lower warm session time and no loss in pass count.

| Task | Time, s | Total tokens | Uncached input + output | Target files found |
| --- | ---: | ---: | ---: | ---: |
| Kafka · Interceptor rollback | 32.881 → 37.912 | 57,738 → 94,555 | 7,946 → 9,946 | 3/3 |
| Batch · Synchronized reading | 42.169 → 35.130 | 87,579 → 93,038 | 8,656 → 9,291 | 3/3 |
| RealWorld · Pagination | 27.955 → 28.928 | 85,021 → 104,528 | 6,855 → 7,719 | 2/3 |
| Batch · Parameter migration | 40.774 → 46.607 | 92,990 → 121,339 | 9,314 → 12,677 | 2/3 |
| Kafka · Charset configuration | 30.447 → 35.201 | 59,244 → 115,049 | 8,668 → 11,116 | 3/3 |
| RealWorld · Tag normalization | 25.858 → 30.598 | 72,120 → 103,845 | 7,203 → 7,806 | 2/3 |

The first response covered 15 of 18 target file occurrences by entry location or excerpt. Both conditions ran 21 shell commands. The Cortex sessions also made six MCP calls. The target file count measures navigation, not whether the agent could complete a change with the supplied context.

For the three projects in this series, indexing took 74.124 s and launching and warming the servers took 10.981 s. Including setup once per project, total elapsed time rose from 200.084 s to 299.481 s (+49.7%). See [all primary runs](multi/runs.csv) and [the summary](multi/summary.json).

## Full comparison

| Series | Checks passed | Warm time, s | Change | Total tokens | Change | Uncached input + output |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [Three-file changes](multi/runs.csv) | 6 → 6 | 200.084 → 214.376 | +7.1% | 454,692 → 632,354 | +39.1% | 48,642 → 58,555 |
| [Earlier small projects](repeat/runs.csv) | 12 → 12 | 171.435 → 195.164 | +13.8% | 585,320 → 855,263 | +46.1% | 59,577 → 73,111 |
| [Kafka and Batch regression](large/runs.csv) | 8 → 8 | 135.695 → 137.885 | +1.6% | 459,465 → 535,771 | +16.6% | 60,189 → 48,537 |
| [Graph questions](graph/runs.csv) | 4 → 4 | 46.016 → 53.278 | +15.8% | 181,505 → 261,637 | +44.1% | 34,156 → 26,477 |
| All 30 pairs | 30 → 30 | 553.230 → 600.703 | +8.6% | 1,680,982 → 2,285,025 | +35.9% | 202,564 → 206,680 |

Cortex was faster in 8 of 30 pairs and used fewer total tokens in 1. That sole token win was 80 tokens in `b2`. Removing cached input from the combined workload leaves a 2.0% increase. These measurements do not directly measure monetary cost. Including 83.223 seconds of indexing and [17.751 seconds of daemon preparation](daemon.json) once per project, total elapsed time was 701.677 s with Cortex (+26.8%).

For comparison with the previous version, the 24 repeated questions alone used 353.146 → 386.327 s (+9.4%) and 1,226,290 → 1,652,671 tokens (+34.8%). Uncached input plus output was 153,922 → 148,125 (−3.8%). The [0.2 study](../../resolve/results/README.md) measured +16.0% time and +33.8% total tokens on the same questions in a separate run. A single pair per task and changes in remote inference latency, caching and model behavior limit cross-run comparisons.

## Retrieval quality

In the **new agent sessions**, the expected test appeared in 7/10 lists. Shell output included an accepted test name on 10/10 control lookups and 6/10 Cortex lookups. The shell metric cannot prove which evidence the agent used. On the eight earlier Kafka and Batch tasks, the agent used 24 → 9 shell commands but still used 16.6% more total tokens. The aggregate uncached input plus output reduction of 19.4% there was concentrated in three of eight pairs.

A separate [fixed-query replay](fixed-queries.csv) reused exactly the same 24 first successful request arguments from the 0.2 trial. Both versions used the same pinned Java sources and local embedding model. This bypasses agent variation and measures the joint change in retrieval and context selection.

| First response | 0.2 | 0.3 measured |
| --- | ---: | ---: |
| Expected test at rank 1 | 3/10 | 8/10 |
| Expected test anywhere in list | 4/10 | 8/10 |
| Expected test excerpt included | 3/10 | 8/10 |
| Target production method excerpt, lookup and edit tasks | 17/20 | 16/20 |
| Compact response bytes across all 24 queries | 87,993 | 59,797 |

The returned payload shrank 32.0%. The whole agent session can still include schema discovery, repeated context and independent source reads. The replay is a regression check on known queries, with no claim about unseen users or repositories.

## Audit and limitations

All 60 Codex threads were unique and completed without retries. Both sides used `gpt-6.2-sol` with low effort and a 120-second limit. Each Cortex session began with exactly one successful `resolve_task` call in verified hybrid mode with the requested flags. No control session used MCP. Multi-file focus was requested explicitly. The automatic picker chose among the other modes on the 24 regression tasks.

These tasks are constructed from five pinned public projects. All indexes used source-only analysis without external classpaths. The daemon verified the original pre-edit snapshot. Candidate file sets and independent JVM probes were checked outside the timer. The tests do not establish full project compilation or correctness in production. Perfect control scores leave no headroom for measuring a quality improvement on this set.

The timed trial used the frozen `0.3.0-alpha.1` build. The follow-up `0.3.0-alpha.2` fixes intent matching for identifiers containing action words, serializes competing index writers and queues excess clients. In a [second fixed-query replay](fixed-queries-alpha2.csv), only `k1` changed focus, from `edit` to `test`. All aggregate test and method hit counts stayed the same. No new timed agent run was performed on the follow-up build.

Machine-readable results include breakdowns for [multi](multi/summary.json), [repeat](repeat/summary.json), [large](large/summary.json) and [graph](graph/summary.json). The JSON field `saved_pct` is positive for lower consumption.
