package dev.cortex.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.cortex.model.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class ContextTest {
    @Test
    void boundedGraphOnlyContainsBackedEdges() throws Exception {
        var nodes = new ArrayList<Node>();
        var edges = new ArrayList<Edge>();
        for (int i = 0; i < 60; i++) {
            nodes.add(
                    new Node(
                            "m" + i,
                            "METHOD",
                            "Dispatch.doWork" + i + "()",
                            ":",
                            "Dispatch.java",
                            1,
                            Map.of()));
            if (i > 0)
                edges.add(new Edge("m0", "m" + i, "CALLS", "RESOLVED", "Dispatch.java", i, ""));
        }
        var snap =
                new Snapshot(
                        "v",
                        "now",
                        "f",
                        "",
                        Map.of(),
                        new Graph(nodes, edges, List.of()),
                        Map.of());
        var result =
                new ContextService(snap)
                        .context("m0", null, false, 3, null, 2048, "unchecked", null);
        assertEquals(true, result.get("truncated"));
        var json = new ObjectMapper();
        assertTrue(json.writeValueAsBytes(result).length <= 2048);
        var ids = new HashSet<String>();
        var tree = json.readTree(json.writeValueAsBytes(result));
        for (var n : tree.path("nodes")) ids.add(n.path("id").asText());
        assertTrue(ids.contains("m0") && ids.size() > 1);
        assertFalse(tree.path("relations").isEmpty());
        for (var r : tree.path("relations"))
            assertTrue(
                    ids.contains(r.path("from").asText()) && ids.contains(r.path("to").asText()));
    }
}
