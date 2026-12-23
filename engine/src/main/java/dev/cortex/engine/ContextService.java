package dev.cortex.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.cortex.model.*;

import java.util.*;

/** One snapshot per request. Budget includes metadata, diagnostics, nodes and edge evidence. */
public final class ContextService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Snapshot snapshot;
    private final GraphQuery graph;
    private final Map<String, Object> selection;

    public ContextService(Snapshot snapshot) {
        this(snapshot, Map.of());
    }

    public ContextService(Snapshot snapshot, Map<String, Object> selection) {
        this.selection = Map.copyOf(selection);
        this.snapshot = snapshot;
        this.graph = new GraphQuery(snapshot.graph());
    }

    public static Map<String, Object> metadata(Snapshot s, String freshness) {
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", 1);
        result.put("snapshotId", s.id());
        result.put("indexedAt", s.indexedAt());
        result.put("freshness", freshness);
        result.put("completeness", s.graph().diagnostics().isEmpty() ? "complete" : "partial");
        result.put("diagnosticCount", s.graph().diagnostics().size());
        return result;
    }

    private static int bytes(Object value) {
        try {
            return JSON.writeValueAsBytes(value).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int relevance(String task, Node n) {
        if (task == null || n == null) return 0;
        var name = n.name().toLowerCase(Locale.ROOT);
        int score = 0;
        for (var t : task.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
            if (t.length() > 2 && name.contains(t)) score++;
        return score;
    }

    public Map<String, Object> context(
            String id,
            String route,
            boolean reverse,
            int depth,
            Boolean include,
            int maxBytes,
            String freshness,
            String task) {
        if ((id == null) == (route == null))
            throw new Problem("INVALID_ARGUMENT", "Supply one symbolId or route.");
        if (maxBytes < 1024 || maxBytes > 65536)
            throw new Problem("INVALID_ARGUMENT", "maxBytes must be 1024..65536.");
        String start = id == null ? graph.route(route) : id;
        var walk = graph.walk(start, reverse, depth, include);
        var body = metadata(snapshot, freshness);
        body.putAll(selection);
        body.put("entry", start);
        var nodes = new ArrayList<Node>();
        var possible = new LinkedHashSet<String>();
        var edges = new ArrayList<Edge>();
        var diagnostics = new ArrayList<Diagnostic>();
        body.put("nodes", nodes);
        body.put("relations", edges);
        body.put("possible", possible);
        body.put("diagnostics", diagnostics);
        body.put("truncated", false);
        nodes.add(walk.nodes().get(start));
        if (bytes(body) > maxBytes)
            throw new Problem("BUDGET_TOO_SMALL", "Entry alone exceeds response budget.");
        var ids = new HashSet<String>();
        ids.add(start);
        boolean cut = walk.truncated();
        var pending = new ArrayList<>(walk.edges());
        if (task != null)
            pending.sort(
                    Comparator.comparingInt((Edge e) -> relevance(task, walk.nodes().get(e.to())))
                            .reversed());
        // Admit each edge with its endpoint. Never orphan a descendant when truncating a path.
        int nodeLimit = maxBytes <= 12288 ? 30 : 100;
        boolean progress = true;
        while (progress && !pending.isEmpty()) {
            progress = false;
            for (var it = pending.iterator(); it.hasNext(); ) {
                var e = it.next();
                if (!ids.contains(e.from()) && !ids.contains(e.to())) continue;
                it.remove();
                String key = ids.contains(e.from()) ? e.to() : e.from();
                boolean add = !key.isEmpty() && !ids.contains(key);
                if (add && nodes.size() >= nodeLimit) {
                    cut = true;
                    continue;
                }
                if (add) {
                    nodes.add(walk.nodes().get(key));
                    if (walk.possible().contains(key)) possible.add(key);
                }
                edges.add(e);
                if (bytes(body) > maxBytes) {
                    cut = true;
                    edges.removeLast();
                    if (add) {
                        nodes.removeLast();
                        possible.remove(key);
                    }
                    continue;
                }
                if (add) {
                    ids.add(key);
                    progress = true;
                }
            }
        }
        var paths = new HashSet<String>();
        nodes.forEach(n -> paths.add(n.path()));
        for (var d : snapshot.graph().diagnostics()) {
            if (!paths.contains(d.path())) continue;
            if (diagnostics.size() >= 6) {
                cut = true;
                break;
            }
            diagnostics.add(d);
            if (bytes(body) > maxBytes) {
                diagnostics.removeLast();
                cut = true;
                break;
            }
        }
        if (cut || !pending.isEmpty()) {
            body.put("truncated", true);
            body.put("reason", walk.truncated() ? "traversalLimit" : "outputLimit");
            if (bytes(body) > maxBytes) body.remove("reason");
        }
        return body;
    }
}
