package dev.cortex.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

import dev.cortex.model.*;

import java.util.*;

/** One ranked entry, observed references and bounded excerpts from a verified input capture. */
public final class TaskResolver {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Tokens {
        static final Encoding CODEC =
                Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    }

    private final Snapshot snapshot;
    private final Map<String, Source> files = new HashMap<>();
    private final Map<String, Node> nodes = new HashMap<>();

    public record Snippet(String name, String path, int start, int end, String text) {}

    private record Choice(Node node, String origin) {}

    public TaskResolver(Snapshot snapshot, List<Source> sources) {
        this.snapshot = snapshot;
        sources.forEach(s -> files.put(s.path(), s));
        snapshot.graph().nodes().forEach(n -> nodes.put(n.id(), n));
    }

    private boolean test(Node n) {
        Source src = files.get(n.path());
        return n.kind().equals("TEST")
                || "test".equals(n.attrs().get("sourceSet"))
                || (src != null && src.sourceSet().equals("test"));
    }

    private Snapshot mainOnly;

    /** Apply exclusions before ranking and traversal limits. */
    public Snapshot visible(boolean includeTests) {
        if (includeTests) return snapshot;
        if (mainOnly != null) return mainOnly;
        var excluded = new HashSet<String>();
        var graph = snapshot.graph();
        graph.nodes().stream().filter(this::test).forEach(n -> excluded.add(n.id()));
        var visible =
                new Graph(
                        graph.nodes().stream().filter(n -> !excluded.contains(n.id())).toList(),
                        graph.edges().stream()
                                .filter(
                                        e ->
                                                !excluded.contains(e.from())
                                                        && !excluded.contains(e.to()))
                                .toList(),
                        graph.diagnostics());
        mainOnly =
                new Snapshot(
                        snapshot.id(),
                        snapshot.indexedAt(),
                        snapshot.fingerprint(),
                        snapshot.model(),
                        snapshot.inputs(),
                        visible,
                        snapshot.vectors());
        return mainOnly;
    }

    private boolean production(Node n) {
        return !test(n)
                && !"true".equals(n.attrs().get("external"))
                && !Set.of("FIELD", "PARAMETER", "PACKAGE", "MODULE").contains(n.kind());
    }

    private static String base(Node n) {
        int pos = n.name().indexOf('(');
        return pos == -1 ? n.name() : n.name().substring(0, pos);
    }

    private final Map<Boolean, GraphQuery> graphs = new HashMap<>();

    private static String focus(Map<String, Object> args, boolean reverse, boolean tests) {
        String value = (String) args.getOrDefault("focus", "auto");
        if (!value.equals("auto")) return value;
        String task = ((String) args.get("task")).toLowerCase(Locale.ROOT);
        if (reverse) return "flow";
        if (task.matches(
                "(?s).*(multi[- ]?file|all implementations|implementors|across"
                        + " (files|modules)|нескольк.*файл|все реализации).*")) return "multi";
        if (tests
                && task.matches(
                        "(?s).*\\b(tests?|тест\\p{L}*|assertions?|coverage|покрыти\\p{L}*)\\b.*"))
            return "test";
        if (args.containsKey("route")
                || task.matches(
                        "(?s).*\\b(callers?|call chain|trace|impact|цепочк\\p{L}*|граф"
                            + " вызов\\p{L}*)\\b.*"))
            return "flow";
        if (!tests
                || task.matches("(?s).*\\b(fix|change|refactor|исправ\\p{L}*|измен\\p{L}*)\\b.*"))
            return "edit";
        return "test";
    }

    private static boolean declaration(Node n) {
        return n.attrs().containsKey("endLine");
    }

    /** Prefer separate files for cross-cutting changes, without claiming ranked hits are calls. */
    private static List<Node> separateFiles(Collection<Node> candidates, Node primary) {
        var paths = new HashSet<String>();
        if (primary != null) paths.add(primary.path());
        return candidates.stream()
                .filter(TaskResolver::declaration)
                .filter(n -> paths.add(n.path()))
                .limit(5)
                .toList();
    }

    private static String ref(Node n) {
        return n.name() + " @ " + n.path() + ":" + n.line();
    }

    private static Node unique(List<Node> exact) {
        if (exact.size() > 1)
            throw new Problem(
                    "AMBIGUOUS_ENTRY",
                    "Select a symbolId.",
                    Map.of("candidates", exact.stream().map(Node::id).sorted().limit(10).toList()));
        return exact.getFirst();
    }

    private Choice choose(
            Map<String, Object> args,
            List<Retrieval.Match> hits,
            GraphQuery graph,
            boolean withTests) {
        if (args.containsKey("route"))
            return new Choice(nodes.get(graph.route((String) args.get("route"))), "route");
        if (args.containsKey("symbolId")) {
            Node n = nodes.get(args.get("symbolId"));
            if (n == null || (!withTests && test(n)))
                throw new Problem("NOT_FOUND", "Symbol absent or excluded.");
            return new Choice(n, "symbolId");
        }
        String text = ((String) args.get("task")).strip();
        var exact =
                nodes.values().stream()
                        .filter(
                                n ->
                                        (withTests || !test(n))
                                                && (n.id().equals(text)
                                                        || n.name().equals(text)
                                                        || base(n).equals(text)))
                        .toList();
        if (!exact.isEmpty()) return new Choice(unique(exact), "exact");
        var local = hits.stream().map(Retrieval.Match::node).filter(this::production).toList();
        // Prefer implementation sites to generic types. A ranked choice is only a hypothesis.
        var candidates =
                local.stream()
                        .limit(8)
                        .filter(
                                n ->
                                        n.kind().equals("METHOD")
                                                || n.kind().equals("ENDPOINT")
                                                || n.kind().equals("CONSTRUCTOR"))
                        .toList();
        if (!candidates.isEmpty()) return new Choice(candidates.getFirst(), "ranked");
        if (!local.isEmpty()) return new Choice(local.getFirst(), "ranked");
        if (withTests) for (var m : hits) if (test(m.node())) return new Choice(m.node(), "ranked");
        throw new Problem(
                "NOT_FOUND", "No usable local match. Try an identifier or an HTTP route.");
    }

    private static int size(Map<String, Object> body) {
        try {
            return Tokens.CODEC.countTokensOrdinary(JSON.writeValueAsString(body));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class Budget {
        final Map<String, Object> body;
        final int limit;
        boolean cut;

        Budget(Map<String, Object> body, int limit) {
            this.body = body;
            this.limit = limit;
            if (size(body) > limit)
                throw new Problem("BUDGET_TOO_SMALL", "Increase maxTokens for this entry.");
        }

        <T> boolean add(List<T> list, T value) {
            list.add(value);
            if (size(body) <= limit) return true;
            list.removeLast();
            cut = true;
            return false;
        }
    }

    // Only read AST-backed, local method ranges. Never open a path from the request or graph.
    private void excerpt(Node n, int lineCap, int charCap, Budget budget, List<Snippet> snippets) {
        var src = files.get(n.path());
        var attrs = n.attrs();
        if (src == null
                || !attrs.containsKey("sourceStart")
                || !attrs.containsKey("sourceEnd")
                || !attrs.containsKey("sourceStartLine")) return;
        int offset = Integer.parseInt(attrs.get("sourceStart"));
        int end = Integer.parseInt(attrs.get("sourceEnd"));
        int startLine = Integer.parseInt(attrs.get("sourceStartLine"));
        if (offset < 0 || end <= offset || end > src.content().length() || startLine < 1) return;
        var sourceLines = src.content().substring(offset, end).lines().iterator();
        var text = new StringBuilder();
        var lengths = new ArrayList<Integer>();
        while (sourceLines.hasNext() && lengths.size() < lineCap) {
            String line = sourceLines.next();
            if (text.length() + line.length() + 1 > charCap) {
                budget.cut = true;
                break;
            }
            if (!lengths.isEmpty()) text.append('\n');
            text.append(line);
            lengths.add(text.length());
        }
        if (sourceLines.hasNext()) budget.cut = true;
        for (int len = lengths.size(); len > 0; len /= 2) {
            var snippet =
                    new Snippet(
                            n.name(),
                            n.path(),
                            startLine,
                            startLine + len - 1,
                            text.substring(0, lengths.get(len - 1)));
            if (budget.add(snippets, snippet)) break;
        }
    }

    public Map<String, Object> resolve(
            Map<String, Object> args,
            List<Retrieval.Match> hits,
            Map<String, Object> mode,
            String freshness) {
        int max = (int) args.getOrDefault("maxTokens", 1500);
        if (max < 256 || max > 8192)
            throw new Problem("INVALID_ARGUMENT", "maxTokens must be 256..8192.");
        boolean reverse = Boolean.TRUE.equals(args.get("impact"));
        boolean withTests = !Boolean.FALSE.equals(args.get("includeTests"));
        boolean withSource = !Boolean.FALSE.equals(args.get("includeSource"));
        String focus = focus(args, reverse, withTests);
        boolean multi = focus.equals("multi");
        boolean flow = focus.equals("flow");
        boolean testing = focus.equals("test");
        var graph = graphs.computeIfAbsent(withTests, b -> new GraphQuery(visible(b).graph()));
        var choice = choose(args, hits, graph, withTests);
        var entry = choice.node();
        if (reverse && entry.kind().equals("ENDPOINT"))
            throw new Problem("INVALID_ARGUMENT", "Choose a handler method to find its callers.");
        var walk = graph.walk(entry.id(), reverse, flow ? 3 : 2, null);
        var walks = new ArrayList<GraphQuery.Result>();
        walks.add(walk);
        if (multi && !reverse && !entry.kind().equals("ENDPOINT")) {
            walks.add(graph.walk(entry.id(), true, 1, null));
        }
        var result = ContextService.metadata(snapshot, freshness);
        result.remove("indexedAt");
        result.putAll(mode);
        result.put("selection", choice.origin());
        result.put("tokenizer", "o200k_base");
        result.put("entry", entry.name());
        result.put("location", entry.path() + ":" + entry.line());
        result.put("focus", focus);
        result.put("direction", reverse ? "callers" : walks.size() > 1 ? "both" : "calls");
        var links = new ArrayList<String>();
        var tests = new ArrayList<String>();
        var snippets = new ArrayList<Snippet>();
        var alternatives = new ArrayList<String>();
        result.put("links", links);
        result.put("tests", tests);
        result.put("snippets", snippets);
        result.put("alternatives", alternatives);
        result.put("truncated", false);
        var budget = new Budget(result, max);
        budget.cut = walks.stream().anyMatch(GraphQuery.Result::truncated);
        var bodies = new LinkedHashSet<Node>();
        bodies.add(entry);
        var relatedTests = new LinkedHashMap<Node, String>();
        var evidence = new LinkedHashSet<String>();
        for (var part : walks)
            for (Edge edge : part.edges()) {
                var from = nodes.get(edge.from());
                var target = nodes.get(edge.to());
                if (from == null) continue;
                if (test(from) || (target != null && test(target))) {
                    if (withTests
                            && edge.kind().equals("TEST_REFERENCES")
                            && from.kind().equals("TEST"))
                        relatedTests.putIfAbsent(
                                from,
                                "reference to "
                                        + (target == null ? "?" : target.name())
                                        + " "
                                        + edge.status());
                    continue;
                }
                String label = target == null ? "? " + edge.detail() : target.name();
                String flag = part.possible().contains(from.id()) ? "possible path " : "";
                String row =
                        flag
                                + from.name()
                                + " "
                                + edge.kind()
                                + " "
                                + label
                                + " ["
                                + edge.status()
                                + "] "
                                + edge.path()
                                + ":"
                                + edge.line();
                // Hide routine JDK calls from the first positions, but preserve repository and
                // unresolved evidence.
                if (target != null
                        && "true".equals(target.attrs().get("external"))
                        && target.attrs().getOrDefault("owner", "").startsWith("java.")) {
                    budget.cut = true;
                    continue;
                }
                evidence.add(row);
                if (target != null && production(target)) bodies.add(target);
                if (production(from)) bodies.add(from);
            }
        List<Node> ranked = hits.stream().map(Retrieval.Match::node).toList();
        var rankedTests =
                withTests
                        ? TestRanker.rank(
                                (String) args.get("task"),
                                entry,
                                bodies,
                                relatedTests,
                                ranked,
                                nodes.values(),
                                files)
                        : new LinkedHashMap<Node, String>();
        var testNodes = rankedTests.keySet().stream().limit(testing ? 4 : 2).toList();
        var primary = bodies.stream().filter(TaskResolver::declaration).findFirst().orElse(null);
        var alternativesPool =
                ranked.stream()
                        .filter(n -> production(n) && !bodies.contains(n))
                        .filter(
                                n ->
                                        n.kind().equals("METHOD")
                                                || n.kind().equals("ENDPOINT")
                                                || n.kind().equals("CONSTRUCTOR"))
                        .distinct()
                        .toList();
        var other =
                multi
                        ? separateFiles(alternativesPool, primary)
                        : alternativesPool.stream().limit(2).toList();
        int maxEdges = flow ? Math.min(16, max / 90) : multi ? 5 : testing ? 1 : withSource ? 0 : 3;
        if (evidence.size() > maxEdges
                || rankedTests.size() > testNodes.size()
                || relatedTests.size() > rankedTests.size()) budget.cut = true;
        var rows = evidence.stream().limit(maxEdges).toList();

        // Flow queries keep edge labels first. Test lookups spend the budget on paired
        // declarations.
        if (flow) for (String row : rows) if (!budget.add(links, row)) break;
        if (!testNodes.isEmpty()) {
            Node n = testNodes.getFirst();
            budget.add(tests, ref(n) + " [" + rankedTests.get(n) + "]");
        }
        if (withSource && primary != null)
            excerpt(
                    primary,
                    flow ? 18 : multi ? 24 : 56,
                    Math.min(4800, max * (flow || multi ? 1 : 2)),
                    budget,
                    snippets);
        if (testing && withSource && !testNodes.isEmpty())
            excerpt(testNodes.getFirst(), 44, Math.min(3200, max * 2), budget, snippets);
        if (multi || choice.origin().equals("ranked")) {
            for (var n : other) if (!budget.add(alternatives, ref(n))) break;
        }
        if (!flow) for (String row : rows) if (!budget.add(links, row)) break;
        for (int i = 1; i < testNodes.size(); i++) {
            var n = testNodes.get(i);
            budget.add(tests, ref(n) + " [" + rankedTests.get(n) + "]");
        }
        if (withSource) {
            var more = new LinkedHashSet<Node>();
            if (!testing && !testNodes.isEmpty()) more.add(testNodes.getFirst());
            if (multi) {
                // Diversify across ranked declarations and verified one-hop consumers.
                var pool = new LinkedHashSet<Node>();
                if (!other.isEmpty()) pool.add(other.getFirst());
                pool.addAll(bodies);
                pool.addAll(other);
                more.addAll(separateFiles(pool, primary));
            } else if (!flow && choice.origin().equals("ranked") && !other.isEmpty()) {
                more.add(other.getFirst());
            }
            if (flow && primary == null) more.addAll(bodies);
            if (multi && snippets.isEmpty()) more.addAll(bodies);
            more.remove(primary);
            for (var n : more) {
                if (!declaration(n)) continue;
                if (snippets.size() >= (multi ? 5 : 3)) {
                    budget.cut = true;
                    break;
                }
                excerpt(n, multi ? 22 : 24, Math.min(2000, max), budget, snippets);
            }
        }
        if (budget.cut) result.put("truncated", true);
        if (size(result) > max)
            throw new Problem("BUDGET_TOO_SMALL", "Increase maxTokens for this entry.");
        return result;
    }
}
