package dev.cortex.engine;

import static java.util.Comparator.comparing;

import dev.cortex.model.*;

import java.util.*;

/** Forward and reverse BFS over a single snapshot. Candidates never strengthen a path. */
public final class GraphQuery {
    private final Map<String, Node> nodes = new TreeMap<>();
    private final Map<String, List<Edge>> out = new HashMap<>(), in = new HashMap<>();
    private static final Set<String> WALK =
            Set.of("CALLS", "ROUTES_TO", "MAY_DISPATCH_TO", "REFERENCES", "DEPENDS_ON");
    private static final int MAX_EDGES = 2_000;

    private record Step(String id, int depth, boolean candidate) {}

    public record Result(
            Map<String, Node> nodes, List<Edge> edges, Set<String> possible, boolean truncated) {}

    public GraphQuery(Graph graph) {
        for (Node node : graph.nodes()) nodes.put(node.id(), node);
        for (Edge edge : graph.edges()) {
            out.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge);
            if (!edge.to().isEmpty())
                in.computeIfAbsent(edge.to(), k -> new ArrayList<>()).add(edge);
        }
        var order =
                comparing((Edge e) -> e.status().equals("CANDIDATE"))
                        .thenComparing(e -> !e.kind().equals("ROUTES_TO"))
                        .thenComparing(e -> !e.kind().equals("CALLS"))
                        .thenComparing(Edge::from)
                        .thenComparing(Edge::to)
                        .thenComparingInt(Edge::line);
        out.values().forEach(list -> list.sort(order));
        in.values().forEach(list -> list.sort(order));
    }

    public String route(String route) {
        var ids =
                nodes.values().stream()
                        .filter(n -> n.kind().equals("ENDPOINT") && n.name().equals(route.trim()))
                        .map(Node::id)
                        .toList();
        if (ids.isEmpty())
            throw new Problem(
                    "NOT_FOUND", "Use an exact HTTP verb and route template from search_symbols.");
        if (ids.size() > 1)
            throw new Problem(
                    "AMBIGUOUS_ENTRY",
                    "Select a symbolId.",
                    Map.of("candidates", ids.stream().limit(10).toList()));
        return ids.getFirst();
    }

    public Result walk(String id, boolean reverse, int depth, Boolean includeCandidates) {
        if (!nodes.containsKey(id))
            throw new Problem("NOT_FOUND", "No such symbol in this snapshot.");
        if (depth < 0 || depth > 6)
            throw new Problem("INVALID_ARGUMENT", "Depth must be between 0 and 6.");
        var picked = new LinkedHashMap<String, Node>();
        var edges = new LinkedHashSet<Edge>();
        var possible = new LinkedHashSet<String>();
        var known = new HashSet<String>();
        var visited = new HashSet<String>();
        var queue = new ArrayDeque<Step>();
        queue.add(new Step(id, 0, false));
        picked.put(id, nodes.get(id));
        known.add(id);
        int examined = 0;
        while (!queue.isEmpty()) {
            var step = queue.remove();
            if (!visited.add(step.candidate() + "|" + step.id())) continue;
            // Direct test references always travel from a production symbol back to its test.
            var batches =
                    reverse
                            ? List.of(in.getOrDefault(step.id(), List.of()))
                            : List.of(
                                    out.getOrDefault(step.id(), List.of()),
                                    in.getOrDefault(step.id(), List.of()));
            for (int batch = 0; batch < batches.size(); batch++)
                for (Edge e : batches.get(batch)) {
                    if (++examined > MAX_EDGES)
                        return new Result(picked, List.copyOf(edges), possible, true);
                    boolean test = e.kind().equals("TEST_REFERENCES");
                    if (!reverse && batch == 1 && !test) continue;
                    // Constructing the declaring type does not imply calling each of its methods.
                    boolean member = !reverse && step.depth() == 0 && e.kind().equals("DECLARES");
                    if (!test && !member && !WALK.contains(e.kind())) continue;
                    boolean backwards = reverse || batch == 1;
                    String next = backwards ? e.from() : e.to();
                    int distance = step.depth() + (test || e.kind().equals("ROUTES_TO") ? 0 : 1);
                    if (distance > depth) continue;
                    if (next.isEmpty()) {
                        edges.add(e);
                        continue;
                    }
                    if (!nodes.containsKey(next)) continue;
                    if (picked.size() >= 100 && !picked.containsKey(next))
                        return new Result(picked, List.copyOf(edges), possible, true);
                    picked.put(next, nodes.get(next));
                    edges.add(e);
                    boolean weak = e.status().equals("CANDIDATE");
                    boolean tentative = weak || step.candidate();
                    if (!tentative) {
                        known.add(next);
                        possible.remove(next);
                    } else if (!known.contains(next)) possible.add(next);
                    boolean follow =
                            includeCandidates != null
                                    ? includeCandidates
                                    : e.detail().contains("auto=true");
                    if ((weak && !follow)
                            || (test && backwards)
                            || nodes.get(next).kind().equals("TEST")) continue;
                    // Keep external calls as evidence without collecting tests of shared library
                    // methods.
                    if (!reverse && "true".equals(nodes.get(next).attrs().get("external")))
                        continue;
                    Step visit = new Step(next, distance, tentative);
                    if (distance == step.depth()) queue.addFirst(visit);
                    else queue.addLast(visit);
                }
        }
        return new Result(picked, List.copyOf(edges), possible, false);
    }
}
