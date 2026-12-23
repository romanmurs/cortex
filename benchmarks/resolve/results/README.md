# Cortex 0.2.0-alpha.2 · Agent results

Across these 24 paired tasks both conditions passed every check. Starting with `resolve_task` took **16.0% more time** with an existing index and used **33.8% more total tokens**. Cortex was faster on six tasks. Only one task used fewer total tokens. This sample provides no overall time or token saving for short sessions.

Each arrow goes from ordinary tools to ordinary tools plus Cortex. Changes are relative to the ordinary-tools total for that series. The [method and commands](../README.md) describe exactly what is timed, counted and graded.

| Series | Passed | Session time, s | Change | Input + output tokens | Change | Uncached input + output |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [Repeated tasks](repeat/runs.csv) | 12 → 12 | 179.209 → 204.638 | +14.2% | 641,867 → 877,916 | +36.8% | 60,812 → 88,657 |
| [Spring Kafka and Spring Batch](large/runs.csv) | 8 → 8 | 131.430 → 161.470 | +22.9% | 428,149 → 556,770 | +30.0% | 70,166 → 81,151 |
| [Graph investigations](graph/runs.csv) | 4 → 4 | 53.924 → 56.682 | +5.1% | 211,191 → 279,946 | +32.6% | 16,085 → 18,621 |
| Combined workload | 24 → 24 | 364.563 → 422.790 | +16.0% | 1,281,207 → 1,714,632 | +33.8% | 147,063 → 188,429 |

With cached input removed, usage grew 28.1% overall. The combined workload gives equal weight to each session when summing usage. The 24 tasks are heterogeneous and the percentages are ratios of sums. Indexing the original projects took 14.565 s and the two libraries took 65.841 s. Counting these five builds once, the combined Cortex time was 503.196 s (+38.0%). Setup excludes downloads and source preparation.

All 48 sessions had distinct thread IDs, complete usage counters and verified source hashes. Each of the 24 Cortex sessions started with exactly one successful `resolve_task` call, used the requested options and returned a verified hybrid result. Control sessions made no MCP calls. No pair required a retry in this run.

## What changed in the repeated tasks

The [earlier pilot](../../agent/results/README.md) measured 21.9% more time and 41.3% more total tokens for a search-first agent. The new comparison measured 14.2% more time and 36.8% more tokens for a resolver-first agent. Both runs passed every repeated task. Host latency, prompt changes, caching and model variance prevent assigning the difference between pilots to a single feature.

The old 12 Cortex sessions made 23 MCP calls, including 11 status checks. The new 12 made 12 calls with no separate status checks. Yet the total text returned through MCP was similar, 43,079 bytes previously and 43,737 now. The second version also includes excerpts. Byte counts cover the text representation only.

## Spring Kafka and Spring Batch

| Four tasks per project | Java files | Nodes | Edges | Index, s | Agent time, s | Total tokens |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Spring Kafka | 642 | 12,525 | 72,725 | 27.141 | 67.935 → 79.075 | 225,810 → 272,556 |
| Spring Batch | 1,748 | 18,991 | 75,421 | 38.700 | 63.495 → 82.395 | 202,339 → 284,214 |

The four lookups in these two projects used **24.0% fewer uncached input plus output tokens** (45,836 → 34,831). Including cached reads, total tokens increased 26.7% and elapsed time increased 30.6%. For the four edits, uncached input plus output rose from 24,330 to 46,320 (+90.4%). Task mix matters even within these two projects. This breakdown is exploratory.

## Where the first response helped

| First successful response | Repeated tasks | Larger projects |
| --- | ---: | ---: |
| Target method chosen as entry | 10/12 | 3/8 |
| Target method present in excerpts | 11/12 | 6/8 |
| Requested test in the test list, lookup tasks only | 2/6 | 2/4 |

- In `pc1` both `VetController.showVetList` and the redirect test were in the returned excerpts. Codex answered correctly without a shell command. Time was 11.533 → 11.193 s. Total token use still rose slightly.
- In `k1` the resolver selected `DefaultTransactionIdSuffixStrategy.acquireSuffix` but returned four tests of code using a shared exception constructor. The requested test was absent. In `k3` the first choice was a different timeout method and an additional excerpt contained the target.
- Across the 20 lookup and edit pairs, shell commands fell from 55 to 33. Adding 20 MCP calls brings the latter count to 53. Codex also reported 57 → 78 completed `tool_call` events named `exec`. This is a separate counter that can wrap operations. Adding these events to shell or MCP counts would double count work.
- The accepted test name occurred in a shell result in 10/10 baseline and 9/10 Cortex lookups. A useful next test would prioritize test references to the entry itself over references to shared callees, score the requested scenario and measure whether the first reply contains source for both methods. Evaluate that change on held-out tasks.

## Graph timings and local replay

The single task with both lower time and lower total usage was `g2` in RealWorld. Tracing comments and author subscriptions from an HTTP route took 19.521 → 12.412 s (−36.4%), used 86,872 → 57,722 tokens (−33.6%) and reduced the number of shell commands from five to one. Uncached input plus output was 3,171 → 3,070. The other three graph tasks were slower and used more total tokens. Four tasks are insufficient to establish a general advantage.

A separate [local MCP replay](replay.csv) compared each first successful response twice with the recorded result. All 48 structured payloads matched exactly. With one new process per project, median initialization through the tool list was 1.752 s across five launches. The second pass used an already running process and the same queries. It measures local processing including snapshot checks. It excludes remote agent requests.

| Project | Requests per pass | Initialization, ms | First call, ms | Median second pass, ms |
| --- | ---: | ---: | ---: | ---: |
| RealWorld | 6 | 1,623 | 504 | 35 |
| Petclinic | 5 | 1,742 | 445 | 29 |
| Petclinic REST | 5 | 1,770 | 519 | 40 |
| Spring Kafka | 4 | 1,761 | 1,082 | 335 |
| Spring Batch | 4 | 1,752 | 1,345 | 468 |

The replay motivates a follow-up with a persistent MCP connection. Agent startup and MCP initialization can overlap, so subtracting the measured setup times from the agent experiment would misrepresent that workflow.

## Scope and reproducibility

One fresh Codex CLI 0.180.0-alpha.5 session per condition used `gpt-6.2-sol` with low effort and a 120-second limit. Each session worked on the conventional Java source trees at one of [five revisions](../projects.json). All five indexes were partial without third-party classpaths. The tasks were written from the snapshots. A successful edit passed a file-set check and targeted JVM probes. All four new edit probes also failed on their respective unmodified upstream methods. Full upstream builds, real issue resolution and production reliability were outside the experiment.

An initial attempt on an earlier build was discarded in full. All seven observed resolver calls used lexical fallback because the MCP process lacked an explicit model path. The attempt stopped at a 120-second timeout in session 13. The replacement series used a fresh build, fresh indexes and all new sessions, with the local E5 directory passed explicitly and hybrid mode checked against each successful response. None of the previous sessions contribute to these times or token totals.

Machine-readable breakdowns are available for the [repeat](repeat/summary.json), [large](large/summary.json) and [graph](graph/summary.json) series. The JSON reports savings, so negative values mean higher consumption.
