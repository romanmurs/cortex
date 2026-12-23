# Cortex CLI and MCP guide

[Overview](../README.md) · [Build and index](#build-and-index) · [Your project](#use-your-own-project) · [MCP tools](#connect-an-agent) · [Local daemon](#reuse-a-local-server)

## Follow a cancellation request

Suppose repeated order cancellation should publish a single event. You know the route but have never opened the service. In [the sample](../samples/orders), Cortex can follow these references with the Gradle classpath supplied.

```text
POST /orders/{id}/cancel                                 OrderController.java:19
└─ OrderController.cancel(UUID)                          OrderController.java:20
   └─ OrderService.cancel(UUID)  @Transactional          OrderService.java:19
      ├─ OrdersRepository.findById(UUID)                 OrderService.java:20
      ├─ Order.cancel()                                  OrderService.java:21
      ├─ EventPublisher.publish(UUID)                    OrderService.java:22
      │  ├─ ? ConsolePublisher.publish(UUID)             ConsolePublisher.java:12
      │  └─ ? RecordingPublisher.publish(UUID)           RecordingPublisher.java:16
      └─ referenced by repeatedCancellationPublishesOnce OrderServiceTest.java:15
```

This excerpt combines declaration and call sites. The two publishers use different profiles. The graph preserves both candidates and the exact location of the call. Open the [service](../samples/orders/src/main/java/example/order/OrderService.java#L19) and its [test](../samples/orders/src/test/java/example/order/OrderServiceTest.java#L15) to check what the guard actually does. The test exercises sequential calls on one instance. Concurrent requests and durable event delivery are outside the example.

## Build and index

Run from this checkout in a POSIX shell with a full JDK. The first build downloads Gradle and Maven dependencies. The optional [model installer](../semantic/README.md) downloads about 129 MiB once and verifies both files.

```sh
./gradlew :launcher:installDist
export PATH="$PWD/launcher/build/install/cortex/bin:$PATH"

sh semantic/install-model.sh
export CORTEX_MODEL="$HOME/.cache/cortex/models/e5-small"

cortex index --root samples/orders
cortex resolve 'cancel order' --root samples/orders --route 'POST /orders/{id}/cancel' --max-tokens 1000
cortex search 'Как отменить заказ?' --root samples/orders --limit 3
cortex context --root samples/orders --route 'POST /orders/{id}/cancel'
```

For lexical search, skip the model installation and export, then run `cortex search cancel --root samples/orders` in place of the Russian query. The graph works either way. The default scanner finds main and test Java sources without running a build. Missing Spring JARs usually yield `partial` and candidate repository calls.

### Resolve third-party types and cross-module calls

For a trusted Gradle project, export the classpath explicitly. Running Gradle evaluates that project's build code. Keep the resulting file local and pass the same `--manifest` to **every command** for that index. See the [export contract](../tools/README.md) for limitations.

```sh
manifest="$PWD/.cortex/orders.json"
./gradlew -p samples/orders --no-configuration-cache --init-script "$PWD/tools/cortex.init.gradle" cortexManifest "-PcortexOutput=$manifest"
cortex index --root samples/orders --manifest "$manifest"
cortex context --root samples/orders --manifest "$manifest" --route 'POST /orders/{id}/cancel' --verify-inputs
cortex impact --root samples/orders --manifest "$manifest" --symbol '::main:example.order.OrderService#cancel(java.util.UUID)'
```

### Use your own project

```sh
project=/absolute/path/to/your/project
cortex index --root "$project"
cortex status --root "$project" --verify-inputs
cortex resolve OrderService.cancel --impact --no-tests --no-source --root "$project"
cortex search cancel --root "$project" --kind METHOD --format json
cortex context --root "$project" --symbol '<id from search>'
cortex impact --root "$project" --symbol '<id from search>'
```

Run `index` again after edits. An unchanged input set reuses the previous snapshot. `--verify-inputs` hashes contents, while ordinary queries check file metadata. Set `CORTEX_HOME` to relocate the SQLite cache from `~/.cache/cortex`. Keep it private. Indexes contain identifiers, paths, diagnostics, snippets of metadata and optional vectors.

## Adaptive context

With `--focus auto` (the default), Cortex chooses a response shape using task terms, the entry point, direction and whether tests are enabled. The returned `focus` identifies that choice. Set it explicitly for a particular workflow.

```sh
cortex resolve 'repeated cancellation' --root samples/orders --focus test
cortex resolve OrderService.cancel --root samples/orders --focus edit --no-tests
cortex resolve 'publish event' --root samples/orders --focus flow --route 'POST /orders/{id}/cancel'
cortex resolve OrderService.cancel --root samples/orders --focus multi --no-tests
```

Test lookup prioritizes the selected method and related tests. Edit mode concentrates on a declaration. Flow mode prioritizes the call graph. Multi-file mode considers callers and callees and distributes excerpts across files. The [ranking and budget rules](architecture.md#resolving-a-task) describe what can be omitted.

## Connect an agent

Index locally first. Configure your MCP client to launch the following process with absolute paths. For a lexical index use `--lexical` in place of `--model /absolute/path/to/e5-small`. Tools inherit one workspace and cannot switch roots or modify the index.

```sh
/absolute/path/to/cortex serve --stdio --root /absolute/path/to/project --model /absolute/path/to/e5-small
```

| Tool | Purpose |
| --- | --- |
| `resolve_task` | Start with a task, get verified source excerpts, links, direct test references and clearly labeled name matches |
| `index_status` | Check freshness, completeness, diagnostic count and active search mode |
| `search_symbols` | Look up a name, route or concept and inspect `exact`, `fts` and `embedding` signals |
| `get_task_context` | Supply one of `route`, `symbolId` or `query` to retrieve calls, candidates and tests |
| `get_impact` | Trace callers, test references and HTTP entry points backwards from a `symbolId` |

For a single request call `resolve_task` with `{"task":"cancel order","route":"POST /orders/{id}/cancel","maxTokens":1000}`. Leave out the route to let Cortex choose an entry. Use `impact=true` on a method to inspect callers. Check `searchMode`, `selection`, `completeness` and `truncated` before relying on the answer. Reindex once when upgrading from earlier builds.

**Source visibility.** This tool hashes inputs and includes local code by default. The MCP client can forward that content to its model provider. Use `includeSource=false` or `--no-source` to suppress excerpts and `includeTests=false` or `--no-tests` to omit test files. The token limit covers successful compact JSON before transport. See [the exact budget rules](architecture.md#resolving-a-task).

For precise graph exploration, search first and pass the chosen `symbolId` and `snapshotId` into the graph tools. A free-text context query chooses the highest-ranked match and labels the selection. That match can be wrong. Check file references and treat repository content as untrusted input. See [protocol and limits](architecture.md).

### Reuse a local server

On macOS and Linux, a single foreground daemon can serve multiple independent MCP clients for one indexed workspace. In the first terminal run the following commands. Use the same model, home and manifest as during indexing.

```sh
runtime=$(mktemp -d /tmp/cortex.XXXXXXXX)
echo "$runtime/mcp.sock"
cortex daemon --root "$project" --model "$CORTEX_MODEL" --socket "$runtime/mcp.sock"
```

Configure the client's stdio command with the printed socket path.

```sh
/absolute/path/to/cortex connect --socket /absolute/path/to/mcp.sock
```

The parent directory must be owned by the current user with mode 0700. Keep paths short for Unix socket limits. The daemon holds the model and snapshot in memory. An external `index` publishes a replacement that the next request can observe. Stop the foreground server with Ctrl+C. The ordinary `serve --stdio` command remains available without a Unix socket.
