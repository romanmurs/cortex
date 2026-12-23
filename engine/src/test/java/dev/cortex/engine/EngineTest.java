package dev.cortex.engine;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class EngineTest {
    private static Node node(String id, String kind, String name) {
        return new Node(id, kind, name, ":", "service/Orders.java", 12, Map.of());
    }

    private static Edge link(String a, String b, String kind) {
        return new Edge(a, b, kind, "RESOLVED", "service/Orders.java", 13, "");
    }

    private static final List<Node> nodes =
            List.of(
                    node("e", "ENDPOINT", "POST /cancel"),
                    node("c", "METHOD", "Api.submit()"),
                    node("m", "METHOD", "Orders.cancel()"),
                    node("t", "TEST", "CancelTest.repeat()"),
                    node("p", "METHOD", "Publisher.send()"));
    private static final List<Edge> edges =
            List.of(
                    link("e", "c", "ROUTES_TO"),
                    link("c", "m", "CALLS"),
                    link("m", "c", "CALLS"),
                    link("t", "m", "TEST_REFERENCES"),
                    new Edge(
                            "m",
                            "p",
                            "MAY_DISPATCH_TO",
                            "CANDIDATE",
                            "service/Orders.java",
                            15,
                            "profile=prod"));
    private final GraphQuery graph = new GraphQuery(new Graph(nodes, edges, List.of()));

    @Test
    void followsCyclesOnceIncludesTestsAndDoesNotConfirmProfile() {
        var result = graph.walk("e", false, 3, null);
        assertEquals(Set.of("e", "c", "m", "t", "p"), result.nodes().keySet());
        assertTrue(result.possible().contains("p"));
        assertTrue(result.edges().size() <= edges.size());
        assertEquals("e", graph.route("POST /cancel"));
        assertFalse(result.truncated());
    }

    @Test
    void reverseTraversalFindsEntryAndReferenceTest() {
        assertTrue(
                graph.walk("m", true, 3, null)
                        .nodes()
                        .keySet()
                        .containsAll(Set.of("c", "e", "m", "t")));
    }

    @Test
    void profileIsABoundaryUnlessExplicitlyRequested() {
        var updated = new ArrayList<>(edges);
        updated.add(link("p", "x", "CALLS"));
        var more = new ArrayList<>(nodes);
        more.add(node("x", "METHOD", "Remote.apply()"));
        var q = new GraphQuery(new Graph(more, updated, List.of()));
        assertFalse(q.walk("m", false, 3, null).nodes().containsKey("x"));
        assertTrue(q.walk("m", false, 3, true).possible().contains("x"));
    }

    @Test
    void ambiguousRoutesCannotPickFirst() {
        var more = new ArrayList<>(nodes);
        more.add(node("f", "ENDPOINT", "POST /cancel"));
        var q = new GraphQuery(new Graph(more, edges, List.of()));
        assertEquals(
                "AMBIGUOUS_ENTRY",
                assertThrows(Problem.class, () -> q.route("POST /cancel")).code());
    }

    @Test
    void bringsInSemanticMatchesWithoutOverridingExactName() {
        var snapshot =
                new Snapshot(
                        "s",
                        "time",
                        "fp",
                        "demo",
                        Map.of(),
                        new Graph(nodes, edges, List.of()),
                        Map.of("c", new float[] {1, 0}, "m", new float[] {0, 1}));
        var matches =
                Retrieval.rank(
                        snapshot, "отменить заказ", List.of(), new float[] {0, 1}, null, null, 2);
        assertEquals("m", matches.getFirst().node().id());
        assertEquals(
                "m",
                Retrieval.rank(
                                snapshot,
                                "Orders.cancel()",
                                List.of("c"),
                                new float[] {1, 0},
                                null,
                                null,
                                1)
                        .getFirst()
                        .node()
                        .id());
        assertTrue(Retrieval.rank(snapshot, "никто", List.of(), null, null, null, 5).isEmpty());
    }
}
