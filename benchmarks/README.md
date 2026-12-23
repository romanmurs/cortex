# Retrieval checks

These checks measure whether a developer can locate code. They cannot establish how quickly an agent will implement a change. Both scripts need Python 3, a built CLI and `CORTEX_MODEL` configured as in the [quick start](../docs/usage.md#build-and-index). Each run creates a temporary index.

The [0.3 experiment](v3/README.md) evaluates coordinated changes across three files and repeats all 24 earlier tasks. For previous Codex sessions, see the [resolve_task study on five projects](resolve/README.md). For the first Cortex version see the [paired experiment](agent/README.md) and its [measurements](agent/results/README.md).

## Orders fixture

```sh
python3 benchmarks/smoke.py
```

This tests the three questions about cancellation, delivery history and invoice lookup in [smoke.py](smoke.py). It requires the expected method among the first five results with an embedding signal. It also checks the lexical fallback, the forward route, the service, the repository call, the direct test, two dispatch candidates and the reverse path. A single MCP session calls all five tools and compares the graph and resolve responses with the CLI.

To exercise resolved Spring types, export a [manifest](../tools/README.md) for `samples/orders` and set `CORTEX_SAMPLE_MANIFEST` to its absolute path. With the classpath, the fixture produced 45 nodes, 63 edges and 37 vectors. Both modes placed all three expected methods first on the development Mac. The examples and fixture were designed together.

## Spring Petclinic

A small external check uses the Java sources of [Spring Petclinic at 3be767b](https://github.com/spring-projects/spring-petclinic/tree/3be767b4d6ebde5e331302c546d31a3e6884737c). The following commands export source files into a temporary directory. They do not execute any Petclinic build scripts.

```sh
tmp=$(mktemp -d)
rev=3be767b4d6ebde5e331302c546d31a3e6884737c
git init -q "$tmp/upstream"
git -C "$tmp/upstream" fetch --quiet --depth=1 https://github.com/spring-projects/spring-petclinic.git "$rev"
mkdir "$tmp/src-only"
git -C "$tmp/upstream" archive FETCH_HEAD 'src/main/java/*.java' 'src/test/java/*.java' | tar -xf - -C "$tmp/src-only"
python3 benchmarks/petclinic.py "$tmp/src-only"
```

[The evaluator](petclinic.py) compares literal and hybrid searches against the same snapshot. A hit means that one of the specified routes or methods appeared in the first five results. A name match on an unrelated test does not count.

| Question | Lexical | Hybrid | First accepted result |
| --- | --- | --- | --- |
| Регистрация нового владельца питомца | Miss | Miss | None. The top result creates a pet for an existing owner |
| Поиск владельцев по фамилии | Miss | 4 | `GET /owners` |
| Добавление визита к ветеринару | Miss | 1 | `Pet.addVisit(Visit)` |

Observed on Apple Silicon with JDK 21.0.10, the pinned E5 model and no external classpath. The 50 Java files yielded 453 nodes, 2,140 edges, 368 vectors and 149 diagnostics. Completeness was `partial`. In the first run, indexing took about 4 seconds and a new process per hybrid search took about 2 seconds, including JVM and model startup. These individual observations do not establish latency percentiles.

The queries use Russian words against English code. This deliberately tests cross-language retrieval and strongly favors a multilingual model. A method can be useful without identifying the HTTP entry point. With only HTTP endpoints accepted, hybrid search found one of three. Three questions are insufficient for a general accuracy claim. The planned broader evaluation needs independent tasks, agent runs and test outcomes.
