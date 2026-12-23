package dev.cortex.engine;

import static org.junit.jupiter.api.Assertions.*;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class GraphTraversalTest {
    private static Node node(String id, String kind) {
        return new Node(id, kind, id, ":", "Orders.java", 1, Map.of());
    }

    private static Edge link(String from, String to, String kind) {
        return new Edge(from, to, kind, "RESOLVED", "Orders.java", 5, "");
    }

    @Test
    void forwardContextDoesNotPickUpUnrelatedTestsThroughExternalCalls() {
        var utility =
                new Node(
                        "external:java.util.Objects#requireNonNull(java.lang.Object)",
                        "METHOD",
                        "Objects.requireNonNull(Object)",
                        ":",
                        "Orders.java",
                        5,
                        Map.of("external", "true"));
        var graph =
                new GraphQuery(
                        new Graph(
                                List.of(
                                        node("cancel", "METHOD"),
                                        utility,
                                        node("cancelTest", "TEST"),
                                        node("loginTest", "TEST")),
                                List.of(
                                        link("cancel", utility.id(), "CALLS"),
                                        link("cancelTest", "cancel", "TEST_REFERENCES"),
                                        link("loginTest", utility.id(), "TEST_REFERENCES")),
                                List.of()));

        assertEquals(
                Set.of("cancel", "cancelTest", utility.id()),
                graph.walk("cancel", false, 3, null).nodes().keySet());
        assertTrue(graph.walk(utility.id(), false, 3, null).nodes().containsKey("loginTest"));
    }

    @Test
    void methodImpactExcludesCallersThatOnlyConstructTheDeclaringType() {
        var graph =
                new GraphQuery(
                        new Graph(
                                List.of(
                                        node("Orders", "TYPE"),
                                        node("cancel", "METHOD"),
                                        node("handler", "METHOD"),
                                        node("create", "METHOD"),
                                        node("createTest", "TEST")),
                                List.of(
                                        new Edge(
                                                "Orders",
                                                "cancel",
                                                "DECLARES",
                                                "DECLARED",
                                                "Orders.java",
                                                4,
                                                "Java declaration"),
                                        link("handler", "cancel", "CALLS"),
                                        link("create", "Orders", "CALLS"),
                                        link("createTest", "Orders", "TEST_REFERENCES")),
                                List.of()));

        assertEquals(
                Set.of("cancel", "handler"), graph.walk("cancel", true, 3, null).nodes().keySet());
        assertTrue(graph.walk("Orders", false, 3, null).nodes().containsKey("cancel"));
        assertTrue(graph.walk("Orders", true, 3, null).nodes().containsKey("create"));
    }
}
