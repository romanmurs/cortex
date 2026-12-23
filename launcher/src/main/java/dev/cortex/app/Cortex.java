package dev.cortex.app;

import dev.cortex.engine.*;
import dev.cortex.model.*;

import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** Application use cases shared by both transports. Mutations are only wired to the CLI. */
final class Cortex {
    private final Workspace workspace;
    private final Store store;
    private final SourceAnalyzer analyzer;
    private final Embedder model;
    private final String warning;

    Cortex(
            Workspace workspace,
            Store store,
            SourceAnalyzer analyzer,
            Embedder model,
            String warning) {
        this.workspace = workspace;
        this.store = store;
        this.analyzer = analyzer;
        this.model = model;
        this.warning = warning;
    }

    Map<String, Object> index(boolean force) throws IOException {
        if (warning != null)
            throw new Problem(
                    "MODEL_UNAVAILABLE",
                    warning
                            + " Fix the model or use --lexical to explicitly index without"
                            + " embeddings.");
        var input = workspace.capture(true);
        if (input.sources().isEmpty())
            throw new Problem(
                    "NO_SOURCES",
                    "No Java files in src/main/java or src/test/java. Check the root and"
                            + " manifest.");
        String modelId = model == null ? "" : model.id();
        if (!force) {
            var old = store.read();
            if (old.isPresent()
                    && old.get().model().equals(modelId)
                    && old.get().fingerprint().equals(input.fingerprint())
                    && old.get().inputs().equals(input.inputs()))
                return status(old.get(), "verified", "unchanged");
        }
        var graph = analyzer.analyze(input.sources());
        var vectors = Retrieval.encode(graph, model);
        var confirm = workspace.capture(true);
        if (!input.fingerprint().equals(confirm.fingerprint())
                || !input.inputs().equals(confirm.inputs()))
            throw new Problem("INPUT_CHANGED", "Sources changed during analysis. Retry index.");
        var snap =
                new Snapshot(
                        UUID.randomUUID().toString(),
                        Instant.now().toString(),
                        input.fingerprint(),
                        modelId,
                        input.inputs(),
                        graph,
                        vectors);
        store.publish(snap);
        return status(snap, "verified", "published");
    }

    private boolean hybrid(Snapshot s) {
        return model != null && s.model().equals(model.id()) && !s.vectors().isEmpty();
    }

    private void mode(Map<String, Object> out, Snapshot s) {
        out.put("searchMode", hybrid(s) ? "hybrid" : "lexical");
        if (warning != null) out.put("warning", warning);
        else if (model != null && !model.id().equals(s.model()))
            out.put(
                    "warning",
                    "Model differs from the index. Reindex with --model for semantic search.");
        else if (model == null && !s.model().isEmpty())
            out.put("warning", "This snapshot has vectors. Attach its model to use them.");
    }

    private Map<String, Object> status(Snapshot s, String freshness, String state) {
        var result = ContextService.metadata(s, freshness);
        result.put("state", state);
        mode(result, s);
        result.put("modelId", s.model());
        result.put("vectors", s.vectors().size());
        result.put(
                "sourceCount",
                s.inputs().keySet().stream().filter(p -> p.endsWith(".java")).count());
        result.put("nodeCount", s.graph().nodes().size());
        result.put("edgeCount", s.graph().edges().size());
        result.put("diagnostics", s.graph().diagnostics().stream().limit(10).toList());
        result.put("truncated", s.graph().diagnostics().size() > 10);
        return result;
    }

    private Snapshot resolvedSnapshot;
    private TaskResolver resolver;

    // A daemon shares its embedder and graph across clients, never the MCP session state.
    synchronized Map<String, Object> request(String tool, Map<String, Object> args)
            throws IOException {
        Tools.validate(tool, args);
        Snapshot s =
                store.read()
                        .orElseThrow(
                                () ->
                                        new Problem(
                                                "NO_INDEX",
                                                "Run cortex index for this workspace first."));
        if (args.containsKey("snapshotId") && !s.id().equals(args.get("snapshotId")))
            throw new Problem("SNAPSHOT_CHANGED", "Repeat your lookup against the new snapshot.");
        boolean resolve = tool.equals("resolve_task");
        boolean verify = Boolean.TRUE.equals(args.get("verifyInputs")) || resolve;
        var actual = workspace.capture(verify);
        boolean stale =
                !actual.inputs().equals(s.inputs())
                        || (verify && !actual.fingerprint().equals(s.fingerprint()));
        String freshness = stale ? "stale" : verify ? "verified" : "unchecked";
        if (tool.equals("index_status")) return status(s, freshness, stale ? "stale" : "ready");
        if (stale)
            throw new Problem(
                    "STALE_INDEX",
                    "Inputs or manifest changed. Re-run cortex index with the same options.");
        if (resolve) {
            var info = new LinkedHashMap<String, Object>();
            mode(info, s);
            String task = ((String) args.get("task")).strip();
            // Reuse only after the full capture above has verified the same content.
            if (resolvedSnapshot != s) {
                resolver = new TaskResolver(s, actual.sources());
                resolvedSnapshot = s;
            }
            var scope = resolver.visible(!Boolean.FALSE.equals(args.get("includeTests")));
            var matches = find(scope, task, null, null, 40, info, scope != s);
            return resolver.resolve(args, matches, info, freshness);
        }
        if (tool.equals("search_symbols")) {
            var out = ContextService.metadata(s, freshness);
            mode(out, s);
            out.put(
                    "matches",
                    find(
                            s,
                            (String) args.get("query"),
                            (String) args.get("kind"),
                            (String) args.get("module"),
                            (int) args.getOrDefault("limit", 10),
                            out));
            return out;
        }
        String id = (String) args.get("symbolId");
        String query = (String) args.get("query");
        var selection = new LinkedHashMap<String, Object>();
        if (query != null) {
            mode(selection, s);
            var list = find(s, query.trim(), null, null, 10, selection);
            var exact =
                    list.stream()
                            .filter(m -> m.signals().contains("exact"))
                            .map(m -> m.node().id())
                            .toList();
            if (exact.size() > 1)
                throw new Problem(
                        "AMBIGUOUS_ENTRY", "Select a symbolId.", Map.of("candidates", exact));
            if (list.isEmpty())
                throw new Problem(
                        "NOT_FOUND",
                        "No matches. Use search_symbols or attach an indexed local model.");
            id = list.getFirst().node().id();
            selection.put("selection", exact.isEmpty() ? "ranked" : "exact");
            selection.put("matchSignals", list.getFirst().signals());
        }
        return new ContextService(s, selection)
                .context(
                        id,
                        (String) args.get("route"),
                        tool.equals("get_impact"),
                        (int) args.getOrDefault("depth", 3),
                        (Boolean) args.get("includeCandidates"),
                        (int) args.getOrDefault("maxBytes", 12288),
                        freshness,
                        (String) args.get("task"));
    }

    private List<Retrieval.Match> find(
            Snapshot s,
            String query,
            String kind,
            String module,
            int limit,
            Map<String, Object> info) {
        return find(s, query, kind, module, limit, info, false);
    }

    private List<Retrieval.Match> find(
            Snapshot s,
            String query,
            String kind,
            String module,
            int limit,
            Map<String, Object> info,
            boolean filtered) {
        List<String> lexical;
        int fetch =
                filtered
                        ? Integer.MAX_VALUE
                        : kind == null && module == null
                                ? Math.max(100, limit * 5)
                                : s.graph().nodes().size();
        try {
            lexical = store.search(s.id(), query, fetch);
        } catch (IllegalStateException e) {
            if ("SNAPSHOT_CHANGED".equals(e.getMessage()))
                throw new Problem("SNAPSHOT_CHANGED", "Index was replaced during search.");
            throw e;
        }
        float[] vector = null;
        if (hybrid(s)) {
            try {
                vector = model.embed(List.of(query), true).getFirst();
            } catch (RuntimeException | LinkageError failure) {
                info.put("searchMode", "lexical");
                info.put(
                        "warning",
                        "Local inference failed. Results use exact and full-text matches only.");
            }
        }
        return Retrieval.rank(s, query, lexical, vector, kind, module, limit);
    }
}
