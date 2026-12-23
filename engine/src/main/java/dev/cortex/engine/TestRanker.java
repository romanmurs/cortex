package dev.cortex.engine;

import dev.cortex.model.Node;
import dev.cortex.model.Source;

import java.util.*;
import java.util.regex.Pattern;

/** Rank observed test references and same-module naming hints. Keywords only order candidates. */
final class TestRanker {
    private static final Pattern SUFFIX = Pattern.compile("(?:IntegrationTests?|Tests?|IT)$");
    private static final Pattern BOUNDARY =
            Pattern.compile(
                    "[^\\p{L}\\p{N}]+|(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");

    private record Owner(String module, String name) {}

    private record Candidate(Node test, String reason, int tier, int relevance, int rank) {}

    private TestRanker() {}

    static LinkedHashMap<Node, String> rank(
            String task,
            Node entry,
            Set<Node> bodies,
            Map<Node, String> references,
            List<Node> ranked,
            Collection<Node> all,
            Map<String, Source> files) {
        Node focus = entry;
        if (entry.kind().equals("ENDPOINT")) {
            String handler = entry.attrs().get("handler");
            focus = bodies.stream().filter(n -> n.id().equals(handler)).findFirst().orElse(entry);
        }
        Owner main = owner(focus);
        var owners = new HashSet<Owner>();
        owners.add(main);
        for (Node body : bodies) {
            if (!body.kind().equals("ENDPOINT")) owners.add(owner(body));
        }
        var positions = new HashMap<String, Integer>();
        for (int i = 0; i < ranked.size(); i++) positions.putIfAbsent(ranked.get(i).id(), i);
        var keywords = words(task);
        keywords.removeAll(words(main.name()));
        var method = words(methodName(focus));
        var candidates = new ArrayList<Candidate>();
        for (Node test : all) {
            if (!test.kind().equals("TEST")) continue;
            String reference = references.get(test);
            Owner subject = owner(test);
            if (reference == null && !owners.contains(subject)) continue;

            var name = words(methodName(test));
            int inName = overlap(name, keywords);
            int inBody = overlap(sourceWords(test, files), keywords);
            int inMethod = overlap(name, method);
            // A keyword in a test name is stronger than an incidental mention in its body.
            int relevance = 3 * inName + inBody + inMethod;
            boolean direct =
                    reference != null && reference.startsWith("reference to " + focus.name() + " ");
            int tier;
            if (direct) tier = 4;
            else if (main.equals(subject) && relevance > 0) tier = 3;
            else if (relevance > 0) tier = 2;
            else if (reference != null || main.equals(subject)) tier = 1;
            else tier = 0;
            candidates.add(
                    new Candidate(
                            test,
                            reference == null ? "name match" : reference,
                            tier,
                            relevance,
                            positions.getOrDefault(test.id(), Integer.MAX_VALUE)));
        }
        candidates.sort(
                Comparator.comparingInt(Candidate::tier)
                        .reversed()
                        .thenComparing(Comparator.comparingInt(Candidate::relevance).reversed())
                        .thenComparingInt(Candidate::rank)
                        .thenComparing(c -> c.test().id()));
        var result = new LinkedHashMap<Node, String>();
        candidates.stream().limit(4).forEach(c -> result.put(c.test(), c.reason()));
        return result;
    }

    private static Owner owner(Node n) {
        String name = n.name();
        int dot = name.indexOf('.');
        if (dot >= 0) name = name.substring(0, dot);
        if (n.kind().equals("TEST")) name = SUFFIX.matcher(name).replaceFirst("");
        return new Owner(n.module(), name);
    }

    private static String methodName(Node n) {
        String name = n.name();
        int end = name.indexOf('(');
        if (end >= 0) name = name.substring(0, end);
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static Set<String> words(String text) {
        var result = new HashSet<String>();
        for (String part : BOUNDARY.split(text)) {
            if (part.length() > 1) result.add(part.toLowerCase(Locale.ROOT));
        }
        return result;
    }

    private static int overlap(Set<String> tokens, Set<String> keywords) {
        int score = 0;
        for (String word : keywords) if (tokens.contains(word)) score++;
        return score;
    }

    private static Set<String> sourceWords(Node test, Map<String, Source> files) {
        Source source = files.get(test.path());
        if (source == null) return Set.of();
        String start = test.attrs().get("sourceStart");
        String end = test.attrs().get("sourceEnd");
        if (start == null || end == null) return Set.of();
        int from = Integer.parseInt(start);
        int to = Integer.parseInt(end);
        if (from < 0 || to <= from || to > source.content().length()) return Set.of();
        return words(source.content().substring(from, Math.min(to, from + 8192)));
    }
}
