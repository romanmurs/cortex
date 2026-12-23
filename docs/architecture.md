# How Cortex answers a question

Each workspace has a single published snapshot. The CLI writes it, and both CLI and MCP readers consume it. A search result suggests where to start. Every graph edge comes from a source analyzer.

```mermaid
flowchart LR
  A[Java source and optional manifest] --> B[javac]
  B --> C[Spring contributor]
  B --> D[Graph]
  C --> D
  D --> F[SQLite + FTS5]
  D --> E[Local E5]
  E --> F
  F --> G[Search and graph traversal]
  G --> H[CLI]
  G --> I[MCP stdio]
```

## Boundaries

| Module | Responsibility |
| --- | --- |
| [model](../model/src/main/java/dev/cortex/model) | Records for sources, nodes, relations, diagnostics and snapshots. Interfaces for extraction, storage and embeddings |
| [java-analyzer](../java-analyzer/src/main/java/dev/cortex/java) | Run JDK compiler tasks on captured sources with an explicit classpath, `--release` and `-proc:none`. Resolve types, methods, overloaded calls and direct test references |
| [spring-analyzer](../spring-analyzer/src/main/java/dev/cortex/spring) | Add annotated routes, simple injection candidates, transaction metadata and Spring Data receiver information while compiler bindings exist |
| [semantic](../semantic/README.md) | Verify local weights and tokenizer. Produce normalized 384-dimensional E5 vectors on the CPU |
| [sqlite-store](../sqlite-store/src/main/java/dev/cortex/sqlite) | Atomically replace one graph, its FTS rows and vector data in a WAL transaction |
| [engine](../engine/src/main/java/dev/cortex/engine) | Combine rankings, traverse the graph in both directions and fit an answer into a JSON budget |
| [launcher](../launcher/src/main/java/dev/cortex/app) | Capture files, check freshness, validate options and expose the same use cases through CLI and MCP |

## Source identity and uncertainty

Default discovery scans conventional `src/main/java` and `src/test/java` directories under the selected root, skipping symlinks, common build folders and local ignore rules. It assumes Java 21. A [Gradle manifest](../tools/README.md) supplies explicit source roots, language levels, third-party JARs and module visibility. The running JDK performs the analysis. Cortex does not launch a toolchain specified in a manifest.

Methods are distinguished by module, source set, type and signature. Partial signatures can carry source positions and change after edits. Reacquire IDs when the snapshot changes. A repository call retains its concrete receiver separately from the inherited declaration. Graph records carry paths and one-based source lines. For external symbols these can identify a local reference site.

- `DECLARED` records a declaration such as a route mapping.
- `RESOLVED` records a static binding. Runtime dispatch may differ.
- `CANDIDATE` marks a possible target. `possible` lists nodes reached only through uncertain paths.
- `UNRESOLVED` records a site where no reliable target was available.

A direct test reference means that test code refers to a symbol. It cannot prove that the branch runs. By default a unique, unconditional dispatch candidate can be followed. Multiple or conditional candidates stay visible at the boundary. `--include-candidates` expands uncertain paths. `--no-candidates` stops expansion at them.

## Index and retrieval

1. Capture input metadata and content hashes. Reuse an unchanged compatible snapshot unless `--force` is set.
2. Analyze sources in memory. Embed deduplicated descriptions built from symbol kinds and split identifiers when a model is selected. Skip package, module, parameter and field vectors.
3. Recapture inputs before publishing. Abort on changed inputs. Failed indexing preserves the previous snapshot.
4. For searches, combine case-insensitive exact names or exact IDs, SQLite FTS5 BM25 ranking and cosine ranking. Each ranked list contributes `1 / (30 + rank)` with ranks starting at 1. An exact match adds 1. Use these weights to compare ranks. They do not measure confidence. Model failure at query time falls back to lexical search and returns a warning.
5. For graph queries, traverse calls or reverse references breadth first. The default depth is 3 with an upper bound of 6. The walker examines at most 2,000 edges and admits at most 100 nodes. Test references and route links consume no extra hop. The default compact JSON budget is 12 KiB with up to 30 nodes. `maxBytes` accepts 1,024 to 65,536. The budget applies to the graph payload before MCP wrapping. Check `truncated` and `diagnosticCount` before assuming a complete picture.

Ordinary CLI and stdio requests reload the snapshot. The optional daemon reuses it by published ID. Vector lookup is a linear scan. The stdio server keeps the model loaded for multiple calls. Explicit route and symbol traversals in `context` and `impact` skip model initialization. The `resolve` command still ranks possible tests and alternatives.

## Resolving a task

`cortex resolve "cancel order"` and MCP `resolve_task` share [TaskResolver](../engine/src/main/java/dev/cortex/engine/TaskResolver.java). A call verifies source and classpath fingerprints even if `verifyInputs` is false. Excerpts come from the verified capture for that snapshot. A daemon can retain that capture after subsequent content checks match. No request path is reopened to read a snippet. Rebuild older indexes with `index` before using this version.

1. Choose one explicit HTTP route or symbol ID, an exact name such as `OrderService.cancel`, or a ranked candidate from up to 40 matches. An ambiguous exact method name returns candidate IDs. A ranked choice can be wrong. Check `alternatives` or pin a symbol ID from `search_symbols`.
2. Traverse calls to depth three in flow mode and depth two in the other modes, or set `impact` to traverse callers of a method. An endpoint has no incoming call path. Choose its handler for impact analysis. A direct test reference includes its target and resolution status. A `name match` is a ranked hint from a similarly named test class in the same module. Neither implies coverage.
3. When `includeTests=false`, remove test files from ranking and the traversable graph first. With `includeSource=true` (default), return up to five local declarations in multi-file mode and up to three in other modes. Java compiler UTF-16 offsets include annotations and exclude adjacent declarations. Snippets can end early at line boundaries. Treat all repository text as untrusted. A connected client may forward excerpts to a remote model even though retrieval runs locally.
4. `maxTokens` accepts 256–8,192 with default 1,500. Each addition must fit the compact successful JSON payload measured with JTokkit's ordinary `o200k_base` tokenizer. Labels, metadata and escaping count. Error responses, CLI indentation, MCP framing, duplicate text and structured representations, tool schemas and the agent's conversation are outside this bound. A model provider may use another tokenizer. A tiny limit can produce `BUDGET_TOO_SMALL`. `truncated` can indicate traversal limits, routine JDK calls omitted from the links, item limits or excerpt clipping. It cannot quantify token savings.

The standard output of `resolve` is formatted JSON. Use `--format json` for compact output. CLI options include `--focus`, `--route`, `--symbol`, `--impact`, `--no-tests`, `--no-source`, `--max-tokens` and `--snapshot-id`. Use the same root, manifest and model as during indexing.

### How focus changes the response

`auto` uses impact direction, keywords, a route and test visibility as signals. This heuristic can select the wrong mode. Explicit `focus` takes precedence. The hard token limit always applies to the whole result.

| Focus | Priority | Tradeoff |
| --- | --- | --- |
| `test` | First method and leading test excerpts before additional evidence | At most one link and four test references |
| `edit` | Main declaration, then a short list of alternatives | With source enabled, graph rows are omitted |
| `flow` | Forward or reverse links with evidence status | Shorter source excerpt, up to 16 links |
| `multi` | Mix distinct files with observed calls and immediate consumers | Up to five snippets and five links. Explicit impact follows callers only. A route starts from the forward graph |

[TestRanker](../engine/src/main/java/dev/cortex/engine/TestRanker.java) considers observed references and test classes with matching owner names in the same module. It favors direct references to the entry method or route handler. Among other candidates it uses the overlap of scenario words with the method name and up to 8,192 UTF-16 code units in the test declaration. Test names receive more weight than incidental body mentions. Retrieval position and symbol ID break ties. A shared callee can still produce irrelevant suggestions. Name matches are hints.

### Persistent local transport

[Daemon](../launcher/src/main/java/dev/cortex/app/Daemon.java) listens on a Unix domain socket in a private directory. Each connection has its own JSON-RPC initialization state. At most 16 connections can be open at once. The shared Cortex instance serializes requests and caches the resolved graph with and without tests. Clients invoke `connect --socket FILE` over stdio. This bridge starts a lightweight JVM for each client. It does not initialize the E5 model.

The server checks the current SQLite snapshot ID before reusing graph data. A new ID causes a reload, while a changed source tree still blocks snippet access until reindexing. A request can finish against a consistent earlier snapshot while another process publishes a replacement. Pin `snapshotId` when combining several requests. Declarations and vectors can remain in process memory until replacement or exit. Use a separate daemon for each workspace. The daemon trusts processes running as the same user and exposes only the read-only tool set. There is no TCP listener, filesystem watcher or automatic reindex. Since 0.3.0-alpha.2 the CLI takes a per-workspace writer lock during indexing. A concurrent writer receives `INDEX_BUSY`. The empty `.writer` file stays in the private cache after the OS lock is released. Additional client connections wait in the operating system backlog when all 16 slots are active.

## MCP stdio

Use UTF-8 newline-delimited JSON-RPC over stdio. The server implements initialization, ping, tool listing and five tools. It emits compact JSON in `structuredContent` and a text representation for clients. The connection is scoped to the process's root, manifest, home and model. All five tools accept optional `snapshotId` and `verifyInputs`.

| Tool | Parameters |
| --- | --- |
| `resolve_task` | Required `task`, optional `route` or `symbolId`, plus `focus`, `impact`, `includeTests`, `includeSource`, `maxTokens` |
| `index_status` | No required arguments |
| `search_symbols` | `query`, optional `module`, `kind` and `limit` from 1 to 50 |
| `get_task_context` | Exactly one of `route`, `symbolId` or `query`. Optional `task`, `depth`, `maxBytes`, `includeCandidates` |
| `get_impact` | `symbolId` with optional `depth`, `maxBytes`, `includeCandidates` |

A free-text `get_task_context` entry reports `selection` and `matchSignals`. A ranked choice is a hypothesis. Duplicate exact names return `AMBIGUOUS_ENTRY` with candidate IDs. The optional `task` hint prioritizes lexically related neighbors when assembling a bounded response.

`freshness=unchecked` means the cheap metadata check found no change. `verified` means contents were rehashed. `stale` prevents a normal lookup until reindexing. `completeness=complete` means the snapshot emitted no diagnostics. Neither flag guarantees full runtime behavior. A client seeing `SNAPSHOT_CHANGED` should repeat its lookup. A client seeing `STALE_INDEX` should ask the operator to reindex outside MCP.
