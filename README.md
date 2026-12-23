![Cortex — local code intelligence for Java and Spring. Trace an HTTP endpoint to its controller, service and test.](docs/assets/cortex.svg)

[![Java checks](https://github.com/romanmurs/cortex/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/romanmurs/cortex/actions/workflows/ci.yml) &nbsp; **0.3.0-alpha.2** &nbsp; · &nbsp; JDK 21 or 25 &nbsp; · &nbsp; [CLI & MCP](docs/usage.md) &nbsp; · &nbsp; [Architecture](docs/architecture.md) &nbsp; · &nbsp; [Agent study](docs/agent-study.md) &nbsp; · &nbsp; [По-русски](docs/architecture.ru.md)

**Which test should I read before changing a Spring endpoint?** Give Cortex a route or method and it follows Java references to the code and tests behind it. Each result includes file and line numbers. Run it locally from the terminal or let a coding agent query the same index through a read-only MCP server.

## Try it

Use a full JDK and a POSIX shell. The first run downloads Gradle and build dependencies. The demo needs no LLM, API key, embedding model or running Spring application.

```sh
git clone https://github.com/romanmurs/cortex.git
cd cortex
./tools/demo.sh
```

The [demo](tools/demo.sh) builds a temporary index of the Orders sample and asks about repeated cancellations. Follow the links to inspect the answer.

| Step | Evidence in the sample |
| --- | --- |
| `POST /orders/{id}/cancel` | [OrderController.java · 19](samples/orders/src/main/java/example/order/OrderController.java#L19-L22) delegates to `orders.cancel(id)`. |
| `OrderService.cancel(UUID)` | [OrderService.java · 19](samples/orders/src/main/java/example/order/OrderService.java#L19-L24) publishes only when [the order changes state](samples/orders/src/main/java/example/order/Order.java#L21-L27). |
| `repeatedCancellationPublishesOnce()` | [OrderServiceTest.java · 15](samples/orders/src/test/java/example/order/OrderServiceTest.java#L15-L24) calls the service twice and checks for one event. |

The test exercises two sequential calls on the same instance. Concurrent requests and durable event delivery remain open questions.

## Does it make an agent faster?

**No speedup in our trial.** We ran 30 paired tasks on five Java projects, including Spring Kafka, Spring Batch and two Petclinic variants. Both conditions had ordinary shell tools. One also had to start with a Cortex lookup against a warm index.

| Across 30 pairs | Ordinary tools | With Cortex | Change |
| --- | ---: | ---: | ---: |
| Tasks passing targeted checks | 30/30 | 30/30 | Same |
| Session time | 553.2 s | 600.7 s | +8.6% |
| Input + output tokens | 1,680,982 | 2,285,025 | +35.9% |
| Uncached input + output | 202,564 | 206,680 | +2.0% |

On the [six changes spanning three files each](benchmarks/v3/results/multi/runs.csv), Cortex pointed to 15 of 18 target files in the first response. The agent still ran just as many shell commands. In a separate [fixed-query replay](benchmarks/v3/results/fixed-queries.csv), the expected test ranked first in **8 of 10** lookups in 0.3, up from **3 of 10** in 0.2.

We tested [0.3.0-alpha.1](https://github.com/romanmurs/cortex/tree/e3c2d3bde29dd5427c7dbe72fa94c00ae15a510a) once per condition per task. The checks covered specific behaviors, with no full upstream builds. The [alpha.2 replay](benchmarks/v3/results/fixed-queries-alpha2.csv) retained the same test ranking score. Agent timings apply to alpha.1 only.

**[Read the case study](docs/agent-study.md)** · [All results](benchmarks/v3/results/README.md) · [Replay 24 queries without an agent](benchmarks/v3/README.md#controlled-query-replay)

## Use it on your code

After the demo, run these commands from the Cortex checkout. Replace the project path with your own.

```sh
export PATH="$PWD/launcher/build/install/cortex/bin:$PATH"
project=/absolute/path/to/your/project
cortex index --root "$project" --lexical
cortex resolve 'cancel order' --root "$project" --lexical --focus test --max-tokens 1000
```

- **Trace a route or work backwards.** [Spring mappings](spring-analyzer/src/main/java/dev/cortex/spring/Routes.java) and `javac` bindings connect handlers, method calls and tests. [Impact analysis](docs/usage.md#use-your-own-project) walks back to callers and HTTP entry points.
- **Give an agent a bounded answer.** [`resolve_task`](docs/usage.md#connect-an-agent) selects excerpts, graph links and tests under a token limit. Source excerpts are on by default. An MCP client may send them to its model provider. Set `includeSource=false` to suppress them.
- **Search across languages.** SQLite FTS5 works on its own. The optional [local E5 model](semantic/README.md) lets a Russian query find English identifiers. The compiler supplies the call graph in both modes.

### Where the graph can be wrong

Source-only analysis can be partial. For Java 17 or 21 projects, a [trusted Gradle classpath](tools/README.md) improves type resolution. Cortex marks uncertain dispatch targets as candidates. It cannot infer active Spring profiles, functional WebFlux routes or code generated by annotation processors. Rebuild the index after edits.

[How the engine works](docs/architecture.md) · [Build and test](CONTRIBUTING.md) · [Report a missing link](https://github.com/romanmurs/cortex/issues/new?template=analysis.yml)

**License** · A project license has yet to be selected. The optional model has [separate terms](semantic/README.md#model-credit).
