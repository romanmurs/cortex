package dev.cortex.engine;

import dev.cortex.model.*;

import java.util.*;

/** Reciprocal rank fusion keeps FTS and cosine on comparable scales. */
public final class Retrieval {
    private Retrieval() {}

    public record Match(Node node, double score, List<String> signals) {}

    private record Similar(String id, double cosine) {}

    private static final Set<String> SKIP = Set.of("FIELD", "PARAMETER", "PACKAGE", "MODULE");

    public static String passage(Node n) {
        String words =
                n.name()
                        .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                        .replaceAll("([A-Z])([A-Z][a-z])", "$1 $2")
                        .replaceAll("[^\\p{L}\\p{N}]+", " ")
                        .strip();
        return n.kind().toLowerCase(Locale.ROOT) + " " + words;
    }

    public static Map<String, float[]> encode(Graph graph, Embedder model) {
        if (model == null) return Map.of();
        var documents = new LinkedHashMap<String, List<String>>();
        for (Node n : graph.nodes()) {
            if (!SKIP.contains(n.kind()))
                documents.computeIfAbsent(passage(n), k -> new ArrayList<>()).add(n.id());
        }
        var vectors = new LinkedHashMap<String, float[]>();
        var texts = List.copyOf(documents.keySet());
        for (int i = 0; i < texts.size(); i += 32) {
            var batch = texts.subList(i, Math.min(texts.size(), i + 32));
            var encoded = model.embed(batch, false);
            if (encoded.size() != batch.size())
                throw new IllegalStateException("Embedding batch length mismatch");
            for (int j = 0; j < batch.size(); j++)
                for (String id : documents.get(batch.get(j))) vectors.put(id, encoded.get(j));
        }
        return vectors;
    }

    private static double dot(float[] a, float[] b) {
        if (a.length != b.length)
            throw new Problem(
                    "MODEL_MISMATCH",
                    "Incompatible vector dimensions. Reindex with the current model.");
        double total = 0;
        for (int i = 0; i < a.length; i++) total += a[i] * b[i];
        return total;
    }

    public static List<Match> rank(
            Snapshot snapshot,
            String query,
            List<String> lexical,
            float[] vector,
            String kind,
            String module,
            int limit) {
        var visible =
                snapshot.graph().nodes().stream()
                        .filter(
                                n ->
                                        (kind == null || kind.equalsIgnoreCase(n.kind()))
                                                && (module == null || module.equals(n.module())))
                        .toList();
        var exact = new HashSet<String>();
        var fts = new HashMap<String, Integer>();
        var semantic = new HashMap<String, Integer>();
        var visibleIds = new HashSet<String>();
        for (Node node : visible) visibleIds.add(node.id());
        for (String id : lexical) if (visibleIds.contains(id)) fts.putIfAbsent(id, fts.size() + 1);
        var distances = new ArrayList<Similar>();
        for (var n : visible) {
            if (n.name().equalsIgnoreCase(query) || n.id().equals(query)) exact.add(n.id());
            float[] embedding = snapshot.vectors().get(n.id());
            if (vector != null && embedding != null)
                distances.add(new Similar(n.id(), dot(embedding, vector)));
        }
        distances.sort(
                Comparator.comparingDouble(Similar::cosine).reversed().thenComparing(Similar::id));
        for (Similar s : distances.subList(0, Math.min(distances.size(), Math.max(32, limit * 3))))
            semantic.put(s.id(), semantic.size() + 1);
        List<Match> output = new ArrayList<>();
        for (Node node : visible) {
            var signals = new ArrayList<String>();
            String id = node.id();
            double score = 0;
            if (exact.contains(id)) {
                score += 1;
                signals.add("exact");
            }
            if (fts.containsKey(id)) {
                score += 1.0 / (30 + fts.get(id));
                signals.add("fts");
            }
            if (semantic.containsKey(id)) {
                score += 1.0 / (30 + semantic.get(id));
                signals.add("embedding");
            }
            if (score > 0) output.add(new Match(node, score, signals));
        }
        return output.stream()
                .sorted(
                        Comparator.comparingDouble(Match::score)
                                .reversed()
                                .thenComparing(m -> m.node().id()))
                .limit(limit)
                .toList();
    }
}
