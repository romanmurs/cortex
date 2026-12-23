# Agent pilot · Cortex 0.1.0-alpha.1

**Both conditions passed all 12 tasks. Starting with Cortex took 37.903 seconds longer and used 264,112 additional tokens.** These figures apply to short, independent sessions on these snapshots with a mandatory first lookup. Read the [protocol](../README.md) before generalizing.

- Codex CLI 0.180.0-alpha.5, `gpt-6.2-sol`, low reasoning effort, 120 seconds per session
- One paired trial per task, 24 independent primary sessions, alternating which condition went first within project and task category
- Source-only Java snapshots, no framework build, hybrid index with multilingual E5 on the CPU
- [Primary measurements](runs.csv) · [Aggregates and index metadata](summary.json) · [Graph follow-up](graph/runs.csv)

## Primary series

In this document positive change means more consumption with Cortex. The raw `saved_pct` field in JSON uses the opposite sign.

| Metric across 12 tasks | Usual tools | With Cortex | Change |
| --- | ---: | ---: | ---: |
| Correct | 12 | 12 | 0 |
| Process wall time | 172.807 s | 210.710 s | +21.9% |
| Time through last model turn | 149.135 s | 188.106 s | +26.1% |
| Full input | 636,290 | 899,402 | +41.4% |
| Cached part of input | 566,637 | 795,396 | +40.4% |
| Uncached part of input | 69,653 | 104,006 | +49.3% |
| Output | 2,865 | 3,865 | +34.9% |
| Total input plus output | 639,155 | 903,267 | +41.3% |
| Uncached input plus output | 72,518 | 107,871 | +48.8% |
| Shell command executions | 34 | 25 | −26.5% |
| MCP calls | 0 | 23 | +23 calls |

The median paired wall-time difference was +2.24 s. The closest pair differed by 1 ms, which is within ordinary timing noise. In all 12 observed pairs the total token count was higher with Cortex. Both baseline-first and Cortex-first groups showed the same aggregate direction. The comparison does not imply a corresponding percentage change in billing.

| Category | Pairs | Time without / with | Tokens without / with |
| --- | ---: | ---: | ---: |
| Find a method and a test | 6 | 69.671 / 88.415 s | 251,707 / 408,837 |
| Modify one production file | 6 | 103.136 / 122.295 s | 387,448 / 494,430 |

For the six trace tasks the expected test name first appeared in tool output at a median of 6.30 s without Cortex and 7.97 s with Cortex. A string appearance can be a grep hit. The benchmark cannot measure when the agent understood the test.

## Inputs and setup

| Project | Java files | Nodes | Edges | Vectors | Full index | Time change | Token change |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [RealWorld](https://github.com/gothinkster/spring-boot-realworld-example-app/tree/ee17e31aafe733d98c4853c8b9a74d7f2f6c924a) | 116 | 809 | 3,576 | 535 | 4.757 s | +32.7% | +53.3% |
| [Spring Petclinic](https://github.com/spring-projects/spring-petclinic/tree/3be767b4d6ebde5e331302c546d31a3e6884737c) | 50 | 453 | 2,140 | 368 | 3.980 s | +8.5% | +23.1% |
| [Petclinic REST](https://github.com/spring-petclinic/spring-petclinic-rest/tree/476026ae8bc519b197bc70d55f936b3c6449972d) | 110 | 919 | 5,094 | 750 | 5.140 s | +24.4% | +47.6% |

Building all three indexes once took 13.877 s. Including that setup gives 224.587 s with Cortex, up 30.0% relative to the baseline. Each measured session included process startup and teardown. No model download time was included.

## What the agent did

All 12 Cortex sessions used `search_symbols`. Eleven also called `index_status`. The response text for the status calls alone totaled 20,457 of 43,079 UTF-8 bytes (47.5% of MCP text). This is a byte share of MCP responses, not a share of the model's total token usage. The 25 remaining shell commands show that reading and verifying code still mattered.

The primary series had no calls to `get_task_context` or `get_impact`. The separate follow-up below tests that workflow explicitly. Candidate improvements worth comparing on fresh tasks include a shorter default status, combining status and symbol hits into one response, and an agent policy that uses ordinary search directly when it already knows a precise symbol.

## Exploratory graph series

This series was added after observing tool selection in the primary pilot. The four questions required exact sets of methods. The first two were forward traces from declared routes. The others involved reverse lookups. Each treatment made the requested graph call successfully. The same three indexes were reused.

| Case | Expected scope | Seconds without / with | Tokens without / with |
| --- | --- | ---: | ---: |
| G1 | Petclinic edit form, persistence and duplicate handling | 13.698 / 13.401 | 55,080 / 59,343 |
| G2 | RealWorld comments and subscription lookup | 13.778 / 15.343 | 55,767 / 76,786 |
| G3 | Petclinic REST save callers and repository | 10.826 / 18.747 | 41,604 / 95,597 |
| G4 | RealWorld direct callers of the subscription query | 11.129 / 19.863 | 41,663 / 94,296 |
| **Total** | **4 / 4 correct in each condition** | **49.431 / 67.354** | **194,114 / 326,022** |

The graph workflow took 36.3% longer and used 68.0% more total tokens. Uncached input plus output was 15,297 vs 26,625 (+74.1%). The small time advantage in G1 was 0.297 s in one trial. It is insufficient to establish a repeatable speedup. Graph tasks and the primary sample use different instructions. Compare conditions within each series.

For a more demanding next test, preregister changes across several modules with overloaded methods, potential bean implementations and more than one plausible path. Compare ordinary tools, optional Cortex, and a compact graph response. Repeat each task with reversed order and separately time a long-lived MCP client.
