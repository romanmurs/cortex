package dev.cortex.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class TaskResolverTest {
    private static final String PATH = "src/main/java/example/Order.java";
    private static final String TEST = "src/test/java/example/OrderTest.java";
    private static final Node endpoint =
            new Node("r", "ENDPOINT", "POST /cancel", ":", PATH, 1, Map.of());
    private static final Node service =
            new Node("s", "METHOD", "Order.cancel()", ":", PATH, 2, Map.of("endLine", "4"));
    private static final Node publisher =
            new Node("p", "METHOD", "Publisher.send()", ":", PATH, 6, Map.of("endLine", "6"));
    private static final Node test =
            new Node("t", "TEST", "OrderTest.cancelTwice()", ":", TEST, 2, Map.of("endLine", "2"));
    private static final String JAVA =
            "class Order {\n"
                    + " void cancel() {\n"
                    + "  publish();\n"
                    + " }\n"
                    + " // unrelated secret\n"
                    + " void send(){}\n"
                    + "}\n";
    private static final List<Edge> EDGES =
            List.of(
                    new Edge("r", "s", "ROUTES_TO", "DECLARED", PATH, 1, ""),
                    new Edge("s", "p", "MAY_DISPATCH_TO", "CANDIDATE", PATH, 3, "conditional"),
                    new Edge("s", "", "CALLS", "UNRESOLVED", PATH, 3, "unbound/1"),
                    new Edge("t", "s", "TEST_REFERENCES", "RESOLVED", TEST, 2, ""));
    private static final List<Node> NODES = List.of(endpoint, service, publisher, test);

    private Map<String, Object> resolve(
            Map<String, Object> options, List<Node> nodes, String code) {
        int start = code.indexOf("void cancel");
        int end = code.indexOf("}", start) + 1;
        nodes =
                nodes.stream()
                        .map(
                                n ->
                                        n == service
                                                ? new Node(
                                                        n.id(),
                                                        n.kind(),
                                                        n.name(),
                                                        n.module(),
                                                        n.path(),
                                                        n.line(),
                                                        Map.of(
                                                                "endLine",
                                                                "4",
                                                                "sourceStartLine",
                                                                "2",
                                                                "sourceStart",
                                                                Integer.toString(start),
                                                                "sourceEnd",
                                                                Integer.toString(end)))
                                                : n)
                        .toList();
        var s =
                new Snapshot(
                        "snap",
                        "now",
                        "fp",
                        "",
                        Map.of(),
                        new Graph(nodes, EDGES, List.of()),
                        Map.of());
        var sources =
                List.of(
                        new Source(":", "main", PATH, code, List.of(), 21),
                        new Source(
                                ":",
                                "test",
                                TEST,
                                "class OrderTest {\n"
                                        + " void cancelTwice(){ new Order().cancel(); }\n"
                                        + "}",
                                List.of(),
                                21));
        var params = new HashMap<>(options);
        params.putIfAbsent("task", "Order.cancel");
        var ranked = nodes.stream().map(n -> new Retrieval.Match(n, 0.2, List.of("fts"))).toList();
        return new TaskResolver(s, sources)
                .resolve(params, ranked, Map.of("searchMode", "lexical"), "verified");
    }

    @Test
    void routeIncludesBoundedCodeRealTestsUnresolvedAndConditionalEdges() {
        var out = resolve(Map.of("route", "POST /cancel"), NODES, JAVA);
        assertEquals("POST /cancel", out.get("entry"));
        assertTrue(out.get("snippets").toString().contains("publish();"));
        assertFalse(out.toString().contains("unrelated secret"));
        assertTrue(out.get("tests").toString().contains("OrderTest.cancelTwice"));
        assertTrue(out.get("links").toString().contains("CANDIDATE"));
        assertTrue(out.get("links").toString().contains("UNRESOLVED"));
    }

    @Test
    void qualifiedMethodBeatsHigherRankedRouteAndFlagsReallyExcludeContent() {
        var out = resolve(Map.of("includeSource", false, "includeTests", false), NODES, JAVA);
        assertEquals(service.name(), out.get("entry"));
        assertEquals(List.of(), out.get("snippets"));
        assertEquals(List.of(), out.get("tests"));
        assertFalse(out.toString().contains("OrderTest"));
    }

    @Test
    void impactFindsRouteAndDirectCaller() {
        var out = resolve(Map.of("impact", true, "symbolId", "p"), NODES, JAVA);
        assertTrue(out.get("links").toString().contains("Order.cancel"));
    }

    @Test
    void exactOverloadCannotSilentlyPickFirst() {
        var nodes = new ArrayList<>(NODES);
        nodes.add(new Node("s2", "METHOD", "Order.cancel(int)", ":", PATH, 2, Map.of()));
        var ex = assertThrows(Problem.class, () -> resolve(Map.of(), nodes, JAVA));
        assertEquals("AMBIGUOUS_ENTRY", ex.code());
    }

    @Test
    void tokenBudgetCoversSerializedUnicodeAndMetadata() throws Exception {
        var enc = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
        for (int limit : List.of(256, 500, 1500)) {
            var out =
                    resolve(
                            Map.of("maxTokens", limit),
                            NODES,
                            JAVA.replace(
                                    "publish();", "// <|endoftext|> " + "文😺заказ ".repeat(1200)));
            String text = new ObjectMapper().writeValueAsString(out);
            assertTrue(enc.countTokensOrdinary(text) <= limit);
            assertEquals(true, out.get("truncated"));
        }
    }

    @Test
    void unrelatedRankedTestIsNotEvidenceAndNeverSuppliesASnippet() {
        var nodes = new ArrayList<>(NODES);
        nodes.add(
                new Node(
                        "bad",
                        "TEST",
                        "NetworkTest.reconnect()",
                        ":",
                        TEST,
                        2,
                        Map.of("endLine", "2")));
        var out = resolve(Map.of(), nodes, JAVA);
        assertFalse(out.toString().contains("NetworkTest"));
    }

    @Test
    void excludeTestsBeforeMatchingRoutes() {
        var nodes = new ArrayList<>(NODES);
        nodes.add(new Node("r2", "ENDPOINT", "POST /cancel", ":", TEST, 2, Map.of()));
        assertEquals(
                "POST /cancel",
                resolve(Map.of("route", "POST /cancel", "includeTests", false), nodes, JAVA)
                        .get("entry"));
    }

    @Test
    void externalOwnerNotParameterTypesDeterminesJdkFiltering() {
        var client =
                new Node(
                        "external:org.example.Client#send(java.lang.String)",
                        "METHOD",
                        "Client.send(String)",
                        ":",
                        PATH,
                        3,
                        Map.of("external", "true", "owner", "org.example.Client"));
        var snapshot =
                new Snapshot(
                        "snap",
                        "now",
                        "fp",
                        "",
                        Map.of(),
                        new Graph(
                                List.of(service, client),
                                List.of(
                                        new Edge(
                                                "s",
                                                client.id(),
                                                "CALLS",
                                                "RESOLVED",
                                                PATH,
                                                3,
                                                "")),
                                List.of()),
                        Map.of());
        var out =
                new TaskResolver(snapshot, List.of())
                        .resolve(Map.of("task", "Order.cancel"), List.of(), Map.of(), "verified");
        assertTrue(out.get("links").toString().contains("Client.send"));
    }

    @Test
    void routeHasNoCallers() {
        var exception =
                assertThrows(
                        Problem.class,
                        () ->
                                resolve(
                                        Map.of("route", "POST /cancel", "impact", true),
                                        NODES,
                                        JAVA));
        assertEquals("INVALID_ARGUMENT", exception.code());
    }

    @Test
    void autoAdaptationAndExplicitFocus() {
        assertEquals("flow", resolve(Map.of("route", "POST /cancel"), NODES, JAVA).get("focus"));
        assertEquals(
                "test",
                resolve(Map.of("task", "find the test for an order", "symbolId", "s"), NODES, JAVA)
                        .get("focus"));
        assertEquals(
                "multi",
                resolve(Map.of("task", "change all implementations", "symbolId", "p"), NODES, JAVA)
                        .get("focus"));
        assertEquals("edit", resolve(Map.of("includeTests", false), NODES, JAVA).get("focus"));
        var impact = resolve(Map.of("impact", true, "includeTests", false), NODES, JAVA);
        assertEquals("flow", impact.get("focus"));
        assertTrue(impact.get("links").toString().contains("POST /cancel"));
        var tests = resolve(Map.of("focus", "test", "includeTests", false), NODES, JAVA);
        assertFalse(tests.toString().contains("OrderTest"));
        var edit = resolve(Map.of("focus", "edit", "includeTests", false), NODES, JAVA);
        assertTrue(edit.get("snippets").toString().contains("publish();"));
        assertEquals(List.of(), edit.get("links"));
    }

    @Test
    void multiIncludesAConsumerOfTheChangedDeclaration() {
        var other =
                new Node(
                        "p",
                        "METHOD",
                        "Publisher.send()",
                        ":",
                        "src/main/java/example/Publisher.java",
                        2,
                        Map.of("endLine", "2"));
        var out =
                resolve(
                        Map.of("focus", "multi", "symbolId", "p", "includeTests", false),
                        List.of(endpoint, service, other, test),
                        JAVA);
        assertTrue(out.get("links").toString().contains("Order.cancel"));
        assertTrue(out.get("snippets").toString().contains("publish();"));
    }

    @Test
    void identifiersContainingActionSubstringsDoNotOverrideIntent() {
        for (var query :
                List.of("session prefix", "suffix lookup", "exchange order", "traceability"))
            assertEquals(
                    "test",
                    resolve(Map.of("task", query, "symbolId", "s"), NODES, JAVA).get("focus"));
        assertEquals(
                "edit",
                resolve(Map.of("task", "fix the suffix", "symbolId", "s"), NODES, JAVA)
                        .get("focus"));
        assertEquals(
                "flow",
                resolve(Map.of("task", "trace the suffix", "symbolId", "s"), NODES, JAVA)
                        .get("focus"));
    }
}
